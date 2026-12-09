package me.trae.foundation.database.redis.storage;

import io.lettuce.core.KeyValue;
import io.lettuce.core.ScriptOutputType;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.redis.codec.RedisCodec;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

@AllArgsConstructor
public final class RedisStorage<Key, Value> implements ExpiringStorage<Key, Value> {

    private static final RedisScript SAVE_IF_ABSENT_OR_EQUAL = new RedisScript(
            """
                    local previous = redis.call('HGET', KEYS[1], ARGV[1])
                    
                    if not previous then
                        redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
                        return 1
                    end
                    
                    if previous == ARGV[2] then
                        return 1
                    end
                    
                    return 0
                    """
    );

    private static final RedisScript DELETE_IF_EQUAL = new RedisScript(
            """
                    if redis.call('HGET', KEYS[1], ARGV[1]) == ARGV[2] then
                        return redis.call('HDEL', KEYS[1], ARGV[1])
                    end
                    
                    return 0
                    """
    );

    private static final String SERVER_TIME = "local time = redis.call('TIME')\nlocal now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)\n";

    private static final RedisScript GET_AND_REFRESH = new RedisScript(SERVER_TIME + """
            local value = redis.call('HGET', KEYS[1], ARGV[1])
            if not value then
                return false
            end
            local deadline = redis.call('ZSCORE', KEYS[2], ARGV[1])
            if deadline and tonumber(deadline) <= now then
                return false
            end
            redis.call('ZADD', KEYS[2], now + tonumber(ARGV[2]), ARGV[1])
            return value
            """);

    private static final RedisScript SAVE_WITH_EXPIRY = new RedisScript(SERVER_TIME + """
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            redis.call('ZADD', KEYS[2], now + tonumber(ARGV[3]), ARGV[1])
            return 1
            """);

    private static final RedisScript DELETE_WITH_EXPIRY = new RedisScript("""
            redis.call('HDEL', KEYS[1], ARGV[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            return 1
            """);

    private static final RedisScript FIND_EXPIRED = new RedisScript(SERVER_TIME + "return redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', now, 'LIMIT', 0, tonumber(ARGV[1]))");

    private static final RedisScript IS_EXPIRED = new RedisScript(SERVER_TIME + """
            local deadline = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if deadline and tonumber(deadline) <= now then
                return 1
            end
            return 0
            """);

    private static final RedisScript SCAN_UNEXPIRED = new RedisScript(SERVER_TIME + """
            local page = redis.call('HSCAN', KEYS[1], ARGV[1], 'COUNT', 128)
            local result = {page[1]}
            local expiring = redis.call('EXISTS', KEYS[2]) == 1
            for i = 1, #page[2], 2 do
                local deadline = expiring and redis.call('ZSCORE', KEYS[2], page[2][i])
                if not deadline or tonumber(deadline) > now then
                    result[#result + 1] = page[2][i + 1]
                end
            end
            return result
            """);

    private static final RedisScript GET_ALL_UNEXPIRED = new RedisScript(SERVER_TIME + """
            local result = {}
            for start = 1, #ARGV, 4096 do
                local values = redis.call('HMGET', KEYS[1], unpack(ARGV, start, math.min(start + 4095, #ARGV)))
                for i = 1, #values do
                    local deadline = values[i] and redis.call('ZSCORE', KEYS[2], ARGV[start + i - 1])
                    result[#result + 1] = values[i] and (not deadline or tonumber(deadline) > now) and values[i] or false
                end
            end
            return result
            """);

    private static final RedisScript SAVE = new RedisScript("return redis.call('HSET', KEYS[1], unpack(ARGV))");
    private static final RedisScript DELETE = new RedisScript("return redis.call('HDEL', KEYS[1], unpack(ARGV))");

    private static final Base64.Encoder BASE64_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final RedisDriver redisDriver;

    @Getter
    private final String namespace;

    private final Function<Value, byte[]> encoder;
    private final Function<byte[], Value> decoder;

    public RedisStorage(final RedisDriver redisDriver, final String namespace) {
        this(redisDriver, namespace, RedisCodec::encode, RedisCodec::decode);
    }

    @Override
    public void save(final Key key, final Value value) {
        if (this.redisDriver.getLockContext() == null) {
            this.redisDriver.getCommands().hset(this.namespace, this.encodeKey(key), this.encoder.apply(value));
            return;
        }

        SAVE.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.namespace}, this.encodeKey(key).getBytes(StandardCharsets.US_ASCII), this.encoder.apply(value));
    }

    @Override
    public boolean saveIfAbsentOrEqual(final Key key, final Value value) {
        final Long result = SAVE_IF_ABSENT_OR_EQUAL.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.namespace}, this.encodeKey(key).getBytes(StandardCharsets.US_ASCII), this.encoder.apply(value));

        return result == 1L;
    }

    @Override
    public void saveAll(final Map<Key, Value> map) {
        if (map.isEmpty()) {
            return;
        }

        if (this.redisDriver.getLockContext() != null) {
            map.forEach(this::save);
            return;
        }

        final Map<String, byte[]> fieldMap = new HashMap<>(map.size());

        map.forEach((key, value) -> fieldMap.put(this.encodeKey(key), this.encoder.apply(value)));

        this.redisDriver.getCommands().hset(this.namespace, fieldMap);
    }

    @Override
    public void delete(final Key key) {
        if (this.redisDriver.getLockContext() == null) {
            this.redisDriver.getCommands().hdel(this.namespace, this.encodeKey(key));
            return;
        }

        DELETE.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.namespace}, this.encodeKey(key).getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public boolean deleteIfEqual(final Key key, final Value value) {
        final Long result = DELETE_IF_EQUAL.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.namespace}, this.encodeKey(key).getBytes(StandardCharsets.US_ASCII), this.encoder.apply(value));

        return result == 1L;
    }

    @Override
    public void deleteAll(final Collection<Key> keys) {
        if (keys.isEmpty()) {
            return;
        }

        if (this.redisDriver.getLockContext() != null) {
            keys.forEach(this::delete);
            return;
        }

        this.redisDriver.getCommands().hdel(this.namespace, keys.stream().map(this::encodeKey).toArray(String[]::new));
    }

    @Override
    public Optional<Value> get(final Key key) {
        final byte[] bytes = this.redisDriver.getCommands().hget(this.namespace, this.encodeKey(key));
        if (bytes == null) {
            return Optional.empty();
        }

        return Optional.of(this.decoder.apply(bytes));
    }

    @Override
    public Map<Key, Value> getAll(final Collection<Key> keys) {
        if (keys.isEmpty()) {
            return Collections.emptyMap();
        }

        final Map<String, Key> fieldMap = new HashMap<>(keys.size());

        for (final Key key : keys) {
            fieldMap.put(this.encodeKey(key), key);
        }

        final List<KeyValue<String, byte[]>> keyValueList = this.redisDriver.getCommands().hmget(this.namespace, fieldMap.keySet().toArray(String[]::new));

        final Map<Key, Value> entryMap = new HashMap<>(keyValueList.size());

        for (final KeyValue<String, byte[]> keyValue : keyValueList) {
            if (!keyValue.hasValue()) {
                continue;
            }

            entryMap.put(fieldMap.get(keyValue.getKey()), this.decoder.apply(keyValue.getValue()));
        }

        return entryMap;
    }

    @Override
    public Map<Key, Value> getAllUnexpired(final Collection<Key> keys) {
        if (keys.isEmpty()) {
            return Collections.emptyMap();
        }

        final List<Key> keyList = List.copyOf(keys);
        final byte[][] fields = keyList.stream().map(key -> this.encodeKey(key).getBytes(StandardCharsets.US_ASCII)).toArray(byte[][]::new);
        final List<byte[]> values = GET_ALL_UNEXPIRED.execute(this.redisDriver, ScriptOutputType.MULTI, this.expirationKeys(), fields);
        final Map<Key, Value> result = new HashMap<>();

        for (int index = 0; index < values.size(); index++) {
            final byte[] value = values.get(index);

            if (value != null) {
                result.put(keyList.get(index), this.decoder.apply(value));
            }
        }

        return result;
    }

    @Override
    public Stream<Value> stream() {
        final String[] keys = this.expirationKeys();
        final byte[] start = {'0'};
        final List<byte[]> first = SCAN_UNEXPIRED.execute(this.redisDriver, ScriptOutputType.MULTI, keys, start);

        return Stream.iterate(first, page -> page != null, page -> page.getFirst().length == 1 && page.getFirst()[0] == '0' ? null : SCAN_UNEXPIRED.execute(this.redisDriver, ScriptOutputType.MULTI, keys, page.getFirst())).flatMap(page -> page.subList(1, page.size()).stream().map(this.decoder));
    }

    @Override
    public boolean contains(final Key key) {
        return this.redisDriver.getCommands().hexists(this.namespace, this.encodeKey(key));
    }

    @Override
    public long size() {
        return this.redisDriver.getCommands().hlen(this.namespace);
    }

    @Override
    public Optional<Value> getAndRefresh(final Key key, final long ttlMillis) {
        final byte[] bytes = GET_AND_REFRESH.executeGuarded(this.redisDriver, ScriptOutputType.VALUE, this.expirationKeys(), this.encodeKey(key).getBytes(StandardCharsets.US_ASCII), Long.toString(ttlMillis).getBytes(StandardCharsets.US_ASCII));

        return bytes == null ? Optional.empty() : Optional.of(this.decoder.apply(bytes));
    }

    @Override
    public void saveWithExpiry(final Key key, final Value value, final long ttlMillis) {
        SAVE_WITH_EXPIRY.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, this.expirationKeys(), this.encodeKey(key).getBytes(StandardCharsets.US_ASCII), this.encoder.apply(value), Long.toString(ttlMillis).getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void deleteWithExpiry(final Key key) {
        DELETE_WITH_EXPIRY.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, this.expirationKeys(), this.encodeKey(key).getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public List<Key> findExpired(final int limit) {
        final List<byte[]> fields = FIND_EXPIRED.execute(this.redisDriver, ScriptOutputType.MULTI, new String[]{this.expirationNamespace()}, Integer.toString(limit).getBytes(StandardCharsets.US_ASCII));

        return fields.stream().map(field -> RedisCodec.<Key>decode(Base64.getUrlDecoder().decode(field))).toList();
    }

    @Override
    public boolean isExpired(final Key key) {
        final Long result = IS_EXPIRED.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.expirationNamespace()}, this.encodeKey(key).getBytes(StandardCharsets.US_ASCII));

        return result == 1L;
    }

    private String encodeKey(final Key key) {
        return BASE64_ENCODER.encodeToString(RedisCodec.encode(key));
    }

    private String[] expirationKeys() {
        return new String[]{this.namespace, this.expirationNamespace()};
    }

    private String expirationNamespace() {
        return this.namespace + ":cache:expiry";
    }
}