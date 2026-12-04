package me.trae.foundation.database.local.storage;

import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;

public final class LocalStorageProvider implements StorageProvider {

    @Override
    public IndexStorage createIndex(final String namespace, final TenantScope tenantScope) {
        return new LocalIndexStorage();
    }

    @Override
    public Tier getTier() {
        return Tier.LOCAL;
    }

    @Override
    public <Key, Value> Storage<Key, Value> create(final String namespace, final TenantScope tenantScope) {
        return new LocalStorage<>(namespace);
    }
}