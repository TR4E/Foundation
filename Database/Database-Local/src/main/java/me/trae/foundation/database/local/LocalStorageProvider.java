package me.trae.foundation.database.local;

import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tier.Tier;

public final class LocalStorageProvider implements StorageProvider {

    @Override
    public Tier getTier() {
        return Tier.LOCAL;
    }

    @Override
    public <Key, Value> Storage<Key, Value> create(final String namespace) {
        return new LocalStorage<>(namespace);
    }
}