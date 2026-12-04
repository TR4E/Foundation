package me.trae.foundation.database.api.storage;

import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;

import java.util.Map;
import java.util.UUID;

public interface StorageProvider {

    Tier getTier();

    <Key, Value> Storage<Key, Value> create(final String namespace, final TenantScope tenantScope);

    default IndexStorage createIndex(final String namespace, final TenantScope tenantScope) {
        throw new UnsupportedOperationException("Index storage is unavailable");
    }

    default <E extends Entity> Storage<UUID, E> createEntityStorage(final Class<E> entityType, final String namespace, final Map<String, Property<E, ?>> properties, final TenantScope tenantScope) {
        return this.create(namespace, tenantScope);
    }
}