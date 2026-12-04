package me.trae.foundation.database.redis.storage;

import io.lettuce.core.KeyValue;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.redis.codec.RedisCodec;
import me.trae.foundation.database.redis.driver.RedisDriver;

import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@AllArgsConstructor
public final class RedisStorage<Key, Value> implements Storage<Key, Value> {

    private static final Base64.Encoder BASE64_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final RedisDriver redisDriver;

    @Getter
    private final String namespace;

    @Override
    public void save(final Key key, final Value value) {
        this.redisDriver.getCommands().hset(this.namespace, this.encodeKey(key), RedisCodec.encode(value));
    }

    @Override
    public void saveAll(final Map<Key, Value> map) {
        if (map.isEmpty()) {
            return;
        }

        final Map<String, byte[]> fieldMap = new HashMap<>(map.size());

        map.forEach((key, value) -> fieldMap.put(this.encodeKey(key), RedisCodec.encode(value)));

        this.redisDriver.getCommands().hset(this.namespace, fieldMap);
    }

    @Override
    public void delete(final Key key) {
        this.redisDriver.getCommands().hdel(this.namespace, this.encodeKey(key));
    }

    @Override
    public void deleteAll(final Collection<Key> keys) {
        if (keys.isEmpty()) {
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

        return Optional.of(RedisCodec.decode(bytes));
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

            entryMap.put(fieldMap.get(keyValue.getKey()), RedisCodec.decode(keyValue.getValue()));
        }

        return entryMap;
    }

    @Override
    public boolean contains(final Key key) {
        return this.redisDriver.getCommands().hexists(this.namespace, this.encodeKey(key));
    }

    @Override
    public long size() {
        return this.redisDriver.getCommands().hlen(this.namespace);
    }

    private String encodeKey(final Key key) {
        return BASE64_ENCODER.encodeToString(RedisCodec.encode(key));
    }
}