package me.trae.foundation.database.redis.storage;

import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.exception.VersionConflictException;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.storage.Namespace;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.VersionedEntity;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.redis.codec.EntityCodec;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.script.RedisScript;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@AllArgsConstructor
public final class RedisEntityStorage<EntityType extends Entity> implements Storage<UUID, EntityType> {

    private static final RedisScript PRESENT = new RedisScript("""
            local fields = redis.call('HLEN', KEYS[1])
            if fields == 0 then return 0 end
            if fields > 1 then return 1 end
            if redis.call('HEXISTS', KEYS[1], 'version') == 1 then return 0 end
            return 1
            """);

    private static final RedisScript SNAPSHOTS = new RedisScript("""
            local result = {}
            for i, key in ipairs(KEYS) do
                local row = redis.call('HMGET', key, unpack(ARGV))
                local present = false
                for j = 1, #ARGV - 1 do
                    if row[j] and ARGV[j] ~= 'version' then
                        present = true
                        break
                    end
                end
                if not present then
                    local fields = redis.call('HLEN', key)
                    present = fields > 0 and (fields > 1 or not row[#ARGV])
                end
                result[i] = present and row or {}
            end
            return result
            """);

    private static final RedisScript CLAIM_LOAD = new RedisScript("""
            if redis.call('EXISTS', KEYS[1], KEYS[2]) ~= 0 then return 0 end
            if not redis.call('SET', KEYS[3], ARGV[1], 'NX', 'PX', 10000) then return -1 end
            return 1
            """);

    private static final RedisScript INSTALL_LOAD = new RedisScript("""
            if redis.call('GET', KEYS[3]) ~= ARGV[1] then return 0 end
            redis.call('DEL', KEYS[3])
            if redis.call('EXISTS', KEYS[1], KEYS[2]) ~= 0 then return 0 end
            redis.call('HSET', KEYS[1], 'version', ARGV[3], unpack(ARGV, 4))
            local ttl = tonumber(ARGV[2])
            if ttl > 0 then redis.call('PEXPIRE', KEYS[1], ttl) end
            return 1
            """);

    private static final RedisScript RELEASE_TOKEN = new RedisScript("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """);

    private static final RedisScript INVALIDATE = new RedisScript("""
            redis.call('SET', KEYS[2], ARGV[1], 'PX', 10000)
            return redis.call('DEL', KEYS[1])
            """);

    private static final RedisScript REPLICATE = new RedisScript("""
            if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            if ARGV[3] ~= '' then
                redis.call('HSET', KEYS[1], 'version', ARGV[3], unpack(ARGV, 5))
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            redis.call('DEL', KEYS[2])
            redis.call('PUBLISH', KEYS[3], ARGV[4])
            return 1
            """);

    private static final String VERSION = "version";

    private static final HexFormat HEX_FORMAT = HexFormat.of();

    private static final int[] UUID_GROUP_SIZE_ARRAY = {4, 2, 2, 2, 6};

    private static final int SNAPSHOT_BATCH_LIMIT = 128;

    @Getter
    private final Namespace<UUID, EntityType> namespace;

    private final RedisDriver driver;
    private final EntityCodec<EntityType> codec;

    @Override
    public Optional<EntityType> get(final UUID key) {
        final Map<String, String> fieldMap = this.driver.getCommands().hgetall(this.path(key));

        return missing(fieldMap) ? Optional.empty() : Optional.of(this.codec.decode(key, fieldMap));
    }

    @Override
    public Optional<EntityType> loadMissing(final UUID key, final Supplier<Optional<EntityType>> loader) {
        return this.recover(key, 0L, loader).map(VersionedEntity::getEntity);
    }

    public Optional<EntityType> loadCommitted(final UUID key, final Supplier<Optional<VersionedEntity<EntityType>>> loader) {
        final String path = this.path(key);
        final String loadKey = loadKey(path);
        final String token = UUID.randomUUID().toString();
        final String[] keyArray = {path, deletionKey(path), loadKey};

        if (CLAIM_LOAD.<Long>execute(this.driver, ScriptOutputType.INTEGER, keyArray, token) != 1L) {
            return this.committed(key).or(loader).map(VersionedEntity::getEntity);
        }

        try {
            final Optional<VersionedEntity<EntityType>> snapshot = loader.get();
            if (snapshot.isEmpty()) {
                release(this.driver, loadKey, token);
                return this.committed(key).map(VersionedEntity::getEntity);
            }

            final VersionedEntity<EntityType> value = snapshot.get();
            final String[] argumentArray = this.arguments(token, value, null);

            if (INSTALL_LOAD.<Long>execute(this.driver, ScriptOutputType.INTEGER, keyArray, argumentArray) != 1L) {
                return this.committed(key).or(loader).map(VersionedEntity::getEntity);
            }

            return Optional.of(value.getEntity());
        } catch (final RuntimeException exception) {
            try {
                release(this.driver, loadKey, token);
            } catch (final RuntimeException releaseException) {
                exception.addSuppressed(releaseException);
            }

            throw exception;
        }
    }

    public Optional<VersionedEntity<EntityType>> committed(final UUID key) {
        final Map<String, String> fieldMap = this.driver.getCommands().hgetall(this.path(key));
        if (fieldMap.isEmpty()) {
            return Optional.empty();
        }

        return Optional.of(new VersionedEntity<>(this.codec.decode(key, fieldMap), version(fieldMap)));
    }

    public void replicate(final UUID key, final Supplier<Optional<VersionedEntity<EntityType>>> loader) {
        final String path = this.path(key);
        final String loadKey = loadKey(path);
        final String token = UUID.randomUUID().toString();

        INVALIDATE.execute(this.driver, ScriptOutputType.INTEGER, new String[]{path, loadKey}, token);

        final VersionedEntity<EntityType> snapshot = loader.get().orElse(null);
        final String event = "%s\n%s\n%s\n".formatted(snapshot == null ? 0L : snapshot.getVersion(), this.driver.getInstanceId(), snapshot == null ? WriteKind.DELETE : WriteKind.UPDATE);

        REPLICATE.execute(this.driver, ScriptOutputType.INTEGER, new String[]{path, loadKey, channel(path)}, this.arguments(token, snapshot, event));
    }

    public Optional<VersionedEntity<EntityType>> recover(final UUID key, final long version, final Supplier<Optional<EntityType>> loader) {
        final String path = this.path(key);
        final String loadKey = loadKey(path);
        final String token = UUID.randomUUID().toString();
        final String[] keys = {path, deletionKey(path), loadKey};

        final long claimed = CLAIM_LOAD.execute(this.driver, ScriptOutputType.INTEGER, keys, token);
        if (claimed < 0L) {
            final Optional<VersionedEntity<EntityType>> current = this.snapshot(key);
            if (current.isEmpty()) {
                throw new VersionConflictException("Reload of %s is already in progress".formatted(key));
            }

            return current;
        }

        if (claimed == 0L) {
            return this.snapshot(key);
        }

        final Optional<EntityType> entity = loader.get();
        if (entity.isEmpty()) {
            release(this.driver, loadKey, token);
            return this.snapshot(key);
        }

        final EntityType value = entity.get();
        final Map<String, String> fieldMap = this.codec.encode(value);
        final List<String> argumentList = new ArrayList<>(3 + fieldMap.size() * 2);
        argumentList.add(token);
        argumentList.add(Long.toString(this.namespace.getTtl().toMillis()));
        argumentList.add(Long.toString(version));
        fieldMap.forEach((column, field) -> {
            argumentList.add(column);
            argumentList.add(field);
        });

        final long installed = INSTALL_LOAD.execute(this.driver, ScriptOutputType.INTEGER, keys, argumentList.toArray(String[]::new));
        if (installed != 1L) {
            return this.snapshot(key);
        }

        return Optional.of(new VersionedEntity<>(value, version));
    }

    public static String deletionKey(final String path) {
        return path.concat(":deleted");
    }

    public static String loadKey(final String path) {
        return path.concat(":load");
    }

    public static void finishDelete(final RedisDriver driver, final String path, final String token) {
        release(driver, deletionKey(path), token);
    }

    private String[] arguments(final String token, final VersionedEntity<EntityType> snapshot, final String event) {
        final Map<String, String> fieldMap = snapshot == null ? Map.of() : this.codec.encode(snapshot.getEntity());
        final List<String> argumentList = new ArrayList<>(4 + fieldMap.size() * 2);
        argumentList.add(token);
        argumentList.add(Long.toString(this.namespace.getTtl().toMillis()));
        argumentList.add(snapshot == null ? "" : Long.toString(snapshot.getVersion()));

        if (event != null) {
            argumentList.add(event);
        }

        fieldMap.forEach((column, value) -> {
            argumentList.add(column);
            argumentList.add(value);
        });

        return argumentList.toArray(String[]::new);
    }

    private static void release(final RedisDriver driver, final String key, final String token) {
        RELEASE_TOKEN.execute(driver, ScriptOutputType.INTEGER, new String[]{key}, token);
    }

    @Override
    public void put(final UUID key, final EntityType value) {
        final RedisCommands<String, String> commands = this.driver.getCommands();

        final String path = this.path(key);

        final Map<String, String> fieldMap = this.codec.encode(value);

        final List<String> missing = this.codec.getColumns().stream().filter(column -> !fieldMap.containsKey(column)).collect(Collectors.toCollection(ArrayList::new));

        if (!missing.isEmpty()) {
            commands.hdel(path, missing.toArray(String[]::new));
        }

        if (!fieldMap.isEmpty()) {
            commands.hset(path, fieldMap);
        }

        if (!this.namespace.getTtl().isZero()) {
            commands.pexpire(path, this.namespace.getTtl().toMillis());
        }
    }

    @Override
    public void remove(final UUID key) {
        this.driver.getCommands().del(this.path(key));
    }

    @Override
    public boolean contains(final UUID key) {
        final Long present = PRESENT.execute(this.driver, ScriptOutputType.INTEGER, new String[]{this.path(key)});

        return present != null && present > 0;
    }

    @Override
    public Collection<EntityType> values() {
        throw new UnsupportedOperationException("Redis cannot enumerate %s".formatted(this.namespace.getName()));
    }

    @Override
    public void refresh(final UUID key) {
        this.driver.getCommands().pexpire(this.path(key), this.namespace.getTtl().toMillis());
    }

    @Override
    public void refreshAll(final Collection<UUID> keys) {
        this.driver.expire(this.paths(keys), this.namespace.getTtl());
    }

    public Optional<VersionedEntity<EntityType>> snapshot(final UUID key) {
        final Map<String, String> fieldMap = this.driver.getCommands().hgetall(this.path(key));

        if (missing(fieldMap)) {
            return Optional.empty();
        }

        return Optional.of(new VersionedEntity<>(this.codec.decode(key, fieldMap), version(fieldMap)));
    }

    public Map<UUID, VersionedEntity<EntityType>> snapshots(final Collection<UUID> keys) {
        final List<UUID> keyList = Arrays.asList(keys.toArray(UUID[]::new));
        final LinkedHashMap<UUID, VersionedEntity<EntityType>> snapshotMap = LinkedHashMap.newLinkedHashMap(keyList.size());
        if (keyList.isEmpty()) {
            return snapshotMap;
        }

        if (keyList.size() <= SNAPSHOT_BATCH_LIMIT && this.codec.getProperties().size() <= SNAPSHOT_BATCH_LIMIT) {
            this.readSnapshots(keyList, snapshotMap);
        } else {
            this.driver.hashes(keyList, this.batchPath(), (key, fieldMap) -> this.snapshot(snapshotMap, key, fieldMap));
        }

        return snapshotMap;
    }

    private void readSnapshots(final List<UUID> keyList, final Map<UUID, VersionedEntity<EntityType>> snapshotMap) {
        final String[] keyArray = keyList.stream().map(this.batchPath()).toArray(String[]::new);
        final String[] columnArray = Stream.concat(this.codec.getProperties().stream().map(Property::getColumn), Stream.of(VERSION)).toArray(String[]::new);
        final List<List<String>> rowList = SNAPSHOTS.execute(this.driver, ScriptOutputType.MULTI, keyArray, columnArray);
        final Iterator<UUID> iterator = keyList.iterator();

        for (final List<String> row : rowList) {
            final UUID key = iterator.next();
            if (row.isEmpty()) {
                continue;
            }

            final String version = row.getLast();
            snapshotMap.put(key, new VersionedEntity<>(this.codec.decodeSnapshot(key, row), version == null ? 0L : Long.parseLong(version)));
        }
    }

    public Map<UUID, Long> versions(final Collection<UUID> keys) {
        final List<UUID> keyList = Arrays.asList(keys.toArray(UUID[]::new));
        final LinkedHashMap<UUID, Long> versionMap = LinkedHashMap.newLinkedHashMap(keyList.size());
        this.driver.fields(keyList, VERSION, this.batchPath(), (key, version) -> versionMap.put(key, version == null ? 0L : Long.parseLong(version)));

        return versionMap;
    }

    public String path(final UUID key) {
        return this.namespace.getName() + ":" + this.namespace.getKeyEncoder().apply(key);
    }

    public String channel(final UUID key) {
        return channel(this.path(key));
    }

    public static String channel(final String path) {
        return path + ":events";
    }

    public long version(final UUID key) {
        final String version = this.driver.getCommands().hget(this.path(key), VERSION);

        return version == null ? 0L : Long.parseLong(version);
    }

    private Function<UUID, String> batchPath() {
        if (this.namespace.getKeyEncoder() != Namespace.UUID_KEY_ENCODER) {
            return this::path;
        }

        final StringBuilder stringBuilder = new StringBuilder(this.namespace.getName()).append(':');
        final int prefixLength = stringBuilder.length();
        final ByteBuffer byteBuffer = ByteBuffer.allocate(2 * Long.BYTES);

        return key -> {
            stringBuilder.setLength(prefixLength);
            byteBuffer.clear();
            byteBuffer.putLong(key.getMostSignificantBits());
            byteBuffer.putLong(key.getLeastSignificantBits());
            byteBuffer.flip();

            for (final int groupSize : UUID_GROUP_SIZE_ARRAY) {
                final int limit = byteBuffer.position() + groupSize;

                while (byteBuffer.position() < limit) {
                    HEX_FORMAT.toHexDigits(stringBuilder, byteBuffer.get());
                }

                if (byteBuffer.hasRemaining()) {
                    stringBuilder.append('-');
                }
            }

            return stringBuilder.toString();
        };
    }

    private List<String> paths(final Collection<UUID> keys) {
        final List<String> paths = new ArrayList<>(keys.size());

        for (final UUID key : keys) {
            paths.add(this.path(key));
        }

        return paths;
    }

    private void snapshot(final LinkedHashMap<UUID, VersionedEntity<EntityType>> snapshotMap, final UUID key, final Map<String, String> fieldMap) {
        if (missing(fieldMap)) {
            return;
        }

        snapshotMap.put(key, new VersionedEntity<>(this.codec.decode(key, fieldMap), version(fieldMap)));
    }

    private static boolean missing(final Map<String, String> fieldMap) {
        if (fieldMap.isEmpty()) {
            return true;
        }

        return fieldMap.size() == 1 && fieldMap.containsKey(VERSION);
    }

    private static long version(final Map<String, String> fieldMap) {
        final String version = fieldMap.get(VERSION);

        return version == null ? 0L : Long.parseLong(version);
    }
}
