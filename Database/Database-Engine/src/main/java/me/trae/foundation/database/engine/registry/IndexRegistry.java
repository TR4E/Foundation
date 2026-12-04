package me.trae.foundation.database.engine.registry;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class IndexRegistry<E extends Entity> {

    private final Map<Tier, Map<Property<E, ?>, Storage<Object, UUID>>> indexMap;

    public IndexRegistry(final Database database, final PropertyRegistry<E> propertyRegistry, final String namespace, final Set<Tier> tiers, final TenantScope tenantScope) {
        final Map<Tier, Map<Property<E, ?>, Storage<Object, UUID>>> indexes = new EnumMap<>(Tier.class);

        for (final Tier tier : tiers) {
            if (tier == Tier.POSTGRES) {
                continue;
            }

            final Map<Property<E, ?>, Storage<Object, UUID>> storages = new HashMap<>();

            propertyRegistry.getIndexedPropertyMap().forEach((name, property) -> {
                storages.put(property, database.getStorageProvider(tier).create("%s:index:%s".formatted(namespace, name), tenantScope));
            });

            indexes.put(tier, Map.copyOf(storages));
        }

        this.indexMap = Map.copyOf(indexes);
    }

    public boolean contains(final Tier tier, final Property<E, ?> property) {
        final Map<Property<E, ?>, Storage<Object, UUID>> storages = this.indexMap.get(tier);

        return storages != null && storages.containsKey(property);
    }

    public <Value> Optional<UUID> find(final Tier tier, final Property<E, Value> property, final Value value) {
        final Map<Property<E, ?>, Storage<Object, UUID>> storages = this.indexMap.get(tier);
        if (storages == null) {
            return Optional.empty();
        }

        final Storage<Object, UUID> storage = storages.get(property);
        if (storage == null) {
            throw new IllegalArgumentException("Property is not indexed");
        }

        if (value == null) {
            return Optional.empty();
        }

        return storage.get(value);
    }

    public void save(final Tier tier, final E entity) {
        final Map<Property<E, ?>, Storage<Object, UUID>> storages = this.indexMap.get(tier);
        if (storages == null) {
            return;
        }

        storages.forEach((property, storage) -> {
            final Object value = property.get(entity);
            if (value == null) {
                return;
            }

            storage.save(value, entity.getId());
        });
    }

    public void delete(final Tier tier, final E entity) {
        final Map<Property<E, ?>, Storage<Object, UUID>> storages = this.indexMap.get(tier);
        if (storages == null) {
            return;
        }

        storages.forEach((property, storage) -> {
            final Object value = property.get(entity);
            if (value == null) {
                return;
            }

            storage.delete(value);
        });
    }

    public void update(final Tier tier, final E previous, final E updated) {
        final Map<Property<E, ?>, Storage<Object, UUID>> storages = this.indexMap.get(tier);
        if (storages == null) {
            return;
        }

        storages.forEach((property, storage) -> {
            final Object oldValue = property.get(previous);
            final Object newValue = property.get(updated);

            if (Objects.equals(oldValue, newValue)) {
                return;
            }

            if (oldValue != null) {
                storage.delete(oldValue);
            }

            if (newValue != null) {
                storage.save(newValue, updated.getId());
            }
        });
    }
}