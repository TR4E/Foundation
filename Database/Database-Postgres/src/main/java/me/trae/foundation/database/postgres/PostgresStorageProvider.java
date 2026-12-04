package me.trae.foundation.database.postgres;

import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tier.Tier;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class PostgresStorageProvider implements StorageProvider {

    private final Map<String, PostgresSchema<?, ?>> schemas = new ConcurrentHashMap<>();

    private volatile PostgresDriver postgresDriver;

    private TenantScope tenantScope;
    private String tenant;

    @Override
    public Tier getTier() {
        return Tier.POSTGRES;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <Key, Value> Storage<Key, Value> create(final String namespace) {
        final PostgresDriver postgresDriver = this.postgresDriver;
        if (postgresDriver == null) {
            throw new IllegalStateException("PostgresStorageProvider is not initialized");
        }

        final PostgresSchema<?, ?> schema = this.schemas.get(namespace);
        if (schema == null) {
            throw new IllegalStateException("No Postgres schema registered for %s".formatted(namespace));
        }

        return new PostgresStorage<>(postgresDriver, (PostgresSchema<Key, Value>) schema, this.tenantScope, this.tenant, namespace);
    }

    public synchronized void initialize(final PostgresDriver postgresDriver, final TenantScope tenantScope, final String tenant) {
        if (this.postgresDriver != null) {
            throw new IllegalStateException("PostgresStorageProvider is already initialized");
        }

        this.tenantScope = tenantScope;
        this.tenant = tenant;
        this.postgresDriver = postgresDriver;
    }

    public <Key, Value> void register(final String namespace, final PostgresSchema<Key, Value> schema) {
        if (this.schemas.putIfAbsent(namespace, schema) == null) {
            return;
        }

        throw new IllegalStateException("Postgres schema already registered for %s".formatted(namespace));
    }
}