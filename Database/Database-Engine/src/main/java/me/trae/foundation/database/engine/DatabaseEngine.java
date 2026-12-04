package me.trae.foundation.database.engine;

import lombok.Getter;
import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.holder.Holder;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.registry.StorageRegistry;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class DatabaseEngine implements Database {

    private final ConcurrentHashMap<Class<? extends Entity>, Holder<?>> holderMap = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Class<? extends Entity>> namespaceMap = new ConcurrentHashMap<>();

    private final StorageRegistry storageRegistry;

    @Getter
    private final String tenant;

    public DatabaseEngine(final ClassLoader classLoader, final String tenant) {
        this.storageRegistry = new StorageRegistry(classLoader);
        this.tenant = tenant;
    }

    public DatabaseEngine(final String tenant) {
        this(DatabaseEngine.class.getClassLoader(), tenant);
    }

    @Override
    public Set<Tier> getAvailableTiers() {
        return this.storageRegistry.getAvailableTiers();
    }

    @Override
    public boolean isAvailable(final Tier tier) {
        return this.storageRegistry.isAvailable(tier);
    }

    @Override
    public StorageProvider getStorageProvider(final Tier tier) {
        return this.storageRegistry.getProvider(tier);
    }

    @Override
    public synchronized <E extends Entity> void registerHolder(final Holder<E> holder) {
        if (!this.getAvailableTiers().containsAll(holder.getAssignedTiers())) {
            throw new IllegalArgumentException("Unavailable storage tiers for %s".formatted(holder.getEntityType().getSimpleName()));
        }

        if (this.holderMap.containsKey(holder.getEntityType())) {
            throw new IllegalStateException("Holder already registered for %s".formatted(holder.getEntityType().getSimpleName()));
        }

        if (this.namespaceMap.containsKey(holder.getNamespace())) {
            throw new IllegalStateException("Namespace %s already registered".formatted(holder.getNamespace()));
        }

        this.namespaceMap.put(holder.getNamespace(), holder.getEntityType());

        this.holderMap.put(holder.getEntityType(), holder);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <E extends Entity> Holder<E> getHolder(final Class<E> entityType) {
        final Holder<?> holder = this.holderMap.get(entityType);
        if (holder == null) {
            throw new IllegalStateException("Holder not registered for %s".formatted(entityType.getSimpleName()));
        }

        return (Holder<E>) holder;
    }
}