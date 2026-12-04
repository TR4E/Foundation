package me.trae.foundation.database.postgres.storage;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.schema.PostgresSchema;

import java.util.Map;
import java.util.UUID;

public final class PostgresStorageProvider implements StorageProvider {

    private static final String SCHEMA_NAME = "public";

    private volatile PostgresDriver postgresDriver;

    private Database database;

    @Override
    public Tier getTier() {
        return Tier.POSTGRES;
    }

    @Override
    public <Key, Value> Storage<Key, Value> create(final String namespace, final TenantScope tenantScope) {
        throw new UnsupportedOperationException("Postgres requires entity metadata");
    }

    @Override
    public <E extends Entity> Storage<UUID, E> createEntityStorage(final Class<E> entityType, final String namespace, final Map<String, Property<E, ?>> properties, final TenantScope tenantScope) {
        final PostgresDriver postgresDriver = this.postgresDriver;
        if (postgresDriver == null) {
            throw new IllegalStateException("PostgresStorageProvider is not initialized");
        }

        if (tenantScope == null) {
            throw new IllegalArgumentException("Invalid tenant scope");
        }

        final String tenant = this.database.getTenant();

        if (tenantScope == TenantScope.ISOLATED && (tenant == null || tenant.isBlank())) {
            throw new IllegalArgumentException("Invalid Postgres tenant");
        }

        final PostgresSchema<E> schema = new PostgresSchema<>(entityType, SCHEMA_NAME, namespace, tenantScope, properties);

        schema.initialize(postgresDriver);

        return new PostgresStorage<>(postgresDriver, schema, tenant);
    }

    public synchronized void initialize(final Database database, final PostgresDriver postgresDriver) {
        if (this.postgresDriver != null) {
            throw new IllegalStateException("PostgresStorageProvider is already initialized");
        }

        this.database = database;

        this.postgresDriver = postgresDriver;
    }
}