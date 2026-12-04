package me.trae.foundation.database.engine.registry;

import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;

import java.util.EnumMap;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

public final class StorageRegistry {

    private final Map<Tier, StorageProvider> providerMap;

    public StorageRegistry(final ClassLoader classLoader) {
        final Map<Tier, StorageProvider> providers = new EnumMap<>(Tier.class);

        for (final StorageProvider provider : ServiceLoader.load(StorageProvider.class, classLoader)) {
            if (providers.putIfAbsent(provider.getTier(), provider) != null) {
                throw new IllegalStateException("Multiple storage providers found for %s".formatted(provider.getTier()));
            }
        }

        this.providerMap = Map.copyOf(providers);
    }

    public Set<Tier> getAvailableTiers() {
        return this.providerMap.keySet();
    }

    public boolean isAvailable(final Tier tier) {
        return this.providerMap.containsKey(tier);
    }

    public StorageProvider getProvider(final Tier tier) {
        final StorageProvider provider = this.providerMap.get(tier);
        if (provider == null) {
            throw new IllegalStateException("Storage provider %s is not installed".formatted(tier));
        }

        return provider;
    }

    public <Key, Value> Storage<Key, Value> create(final Tier tier, final String namespace, final TenantScope tenantScope) {
        return this.getProvider(tier).create(namespace, tenantScope);
    }
}