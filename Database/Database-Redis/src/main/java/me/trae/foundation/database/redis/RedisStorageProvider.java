package me.trae.foundation.database.redis;

import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tier.Tier;

public final class RedisStorageProvider implements StorageProvider {

    private volatile RedisDriver redisDriver;

    public void initialize(final RedisDriver redisDriver) {
        this.redisDriver = redisDriver;
    }

    @Override
    public Tier getTier() {
        return Tier.REDIS;
    }

    @Override
    public <Key, Value> Storage<Key, Value> create(final String namespace) {
        final RedisDriver redisDriver = this.redisDriver;
        if (redisDriver == null) {
            throw new IllegalStateException("RedisStorageProvider is not initialized");
        }

        return new RedisStorage<>(redisDriver, namespace);
    }
}