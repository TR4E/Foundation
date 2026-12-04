package me.trae.foundation.database.redis.storage;

import io.lettuce.core.ScriptOutputType;
import lombok.AllArgsConstructor;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.redis.codec.RedisCodec;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@AllArgsConstructor
public final class RedisIndexStorage implements IndexStorage {

    private static final RedisScript ADD = new RedisScript("return redis.call('SADD', KEYS[1], ARGV[1])");
    private static final RedisScript REMOVE = new RedisScript("return redis.call('SREM', KEYS[1], ARGV[1])");

    private final RedisDriver redisDriver;
    private final String namespace;

    @Override
    public void add(final Object key, final UUID id) {
        if (this.redisDriver.getLockContext() == null) {
            this.redisDriver.getCommands().sadd(this.key(key), id.toString().getBytes(StandardCharsets.US_ASCII));
            return;
        }

        ADD.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.key(key)}, id.toString().getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void remove(final Object key, final UUID id) {
        if (this.redisDriver.getLockContext() == null) {
            this.redisDriver.getCommands().srem(this.key(key), id.toString().getBytes(StandardCharsets.US_ASCII));
            return;
        }

        REMOVE.executeGuarded(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.key(key)}, id.toString().getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public Set<UUID> get(final Object key) {
        final Set<UUID> ids = new HashSet<>();

        for (final byte[] bytes : this.redisDriver.getCommands().smembers(this.key(key))) {
            ids.add(UUID.fromString(new String(bytes, StandardCharsets.US_ASCII)));
        }

        return ids;
    }

    private String key(final Object key) {
        return "%s:%s".formatted(this.namespace, Base64.getUrlEncoder().withoutPadding().encodeToString(RedisCodec.encode(key)));
    }
}
