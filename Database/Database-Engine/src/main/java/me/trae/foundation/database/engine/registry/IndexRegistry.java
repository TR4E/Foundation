package me.trae.foundation.database.engine.registry;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class IndexRegistry<E extends Entity> {

    private final Map<Tier, Map<Property<E, ?>, Storage<Object, UUID>>> uniqueIndexMap;

    private final Map<Tier, Map<Property<E, ?>, IndexStorage>> groupIndexMap;

    public IndexRegistry(final Database database, final PropertyRegistry<E> propertyRegistry, final String namespace, final Set<Tier> tiers, final TenantScope tenantScope) {
        final Map<Tier, Map<Property<E, ?>, Storage<Object, UUID>>> uniqueIndexes = new EnumMap<>(Tier.class);

        final Map<Tier, Map<Property<E, ?>, IndexStorage>> groupIndexes = new EnumMap<>(Tier.class);

        for (final Tier tier : tiers) {
            if (tier == Tier.POSTGRES) {
                continue;
            }

            final Map<Property<E, ?>, Storage<Object, UUID>> uniqueStorages = new HashMap<>();

            final Map<Property<E, ?>, IndexStorage> groupStorages = new HashMap<>();

            propertyRegistry.getIndexedPropertyMap().forEach((name, property) -> {
                final String indexNamespace = "%s:index:%s".formatted(namespace, name);

                if (property.hasTag(PropertyTag.INDEX_UNIQUE)) {
                    uniqueStorages.put(property, database.getStorageProvider(tier).create(indexNamespace, tenantScope));
                }

                if (property.hasTag(PropertyTag.INDEX_GROUP)) {
                    groupStorages.put(property, database.getStorageProvider(tier).createIndex(indexNamespace, tenantScope));
                }
            });

            uniqueIndexes.put(tier, Map.copyOf(uniqueStorages));

            groupIndexes.put(tier, Map.copyOf(groupStorages));
        }

        this.uniqueIndexMap = Map.copyOf(uniqueIndexes);

        this.groupIndexMap = Map.copyOf(groupIndexes);
    }

    public boolean contains(final Tier tier, final Property<E, ?> property) {
        return this.uniqueIndexMap.getOrDefault(tier, Map.of()).containsKey(property) || this.groupIndexMap.getOrDefault(tier, Map.of()).containsKey(property);
    }

    public <Value> Set<UUID> find(final Tier tier, final Property<E, Value> property, final Value value) {
        if (value == null) {
            return Set.of();
        }

        final Storage<Object, UUID> uniqueStorage = this.uniqueIndexMap.getOrDefault(tier, Map.of()).get(property);
        if (uniqueStorage != null) {
            return uniqueStorage.get(value).map(Set::of).orElseGet(Set::of);
        }

        final IndexStorage groupStorage = this.groupIndexMap.getOrDefault(tier, Map.of()).get(property);
        if (groupStorage != null) {
            return groupStorage.get(value);
        }

        throw new IllegalArgumentException("Property is not indexed");
    }

    public Runnable reserveUnique(final E previous, final E updated) {
        return this.reserveUnique(new Tier[]{Tier.REDIS, Tier.LOCAL}, previous, updated);
    }

    public Runnable reserveUnique(final Tier tier, final E previous, final E updated) {
        return this.reserveUnique(new Tier[]{tier}, previous, updated);
    }

    private Runnable reserveUnique(final Tier[] tiers, final E previous, final E updated) {
        final List<Runnable> rollback = new ArrayList<>();

        try {
            for (final Tier tier : tiers) {
                this.uniqueIndexMap.getOrDefault(tier, Map.of()).forEach((property, storage) -> {
                    final Object value = property.get(updated);
                    if (value == null || (previous != null && Objects.equals(property.get(previous), value))) {
                        return;
                    }

                    final boolean existed = storage.get(value).filter(updated.getId()::equals).isPresent();

                    this.saveUnique(storage, value, updated.getId());

                    if (!existed) {
                        rollback.add(() -> storage.deleteIfEqual(value, updated.getId()));
                    }
                });
            }
        } catch (final RuntimeException exception) {
            this.rollback(rollback, exception);

            throw exception;
        }

        return () -> {
            final IllegalStateException exception = new IllegalStateException("Failed to roll back unique index reservations");
            this.rollback(rollback, exception);

            if (exception.getSuppressed().length != 0) {
                throw exception;
            }
        };
    }

    private void rollback(final List<Runnable> rollback, final RuntimeException exception) {
        for (final Runnable operation : rollback.reversed()) {
            try {
                operation.run();
            } catch (final RuntimeException suppressed) {
                exception.addSuppressed(suppressed);
            }
        }
    }

    public void save(final Tier tier, final E entity) {
        this.uniqueIndexMap.getOrDefault(tier, Map.of()).forEach((property, storage) -> {
            final Object value = property.get(entity);
            if (value == null) {
                return;
            }

            this.saveUnique(storage, value, entity.getId());
        });

        this.groupIndexMap.getOrDefault(tier, Map.of()).forEach((property, storage) -> {
            final Object value = property.get(entity);
            if (value == null) {
                return;
            }

            storage.add(value, entity.getId());
        });
    }

    public void delete(final Tier tier, final E entity) {
        this.uniqueIndexMap.getOrDefault(tier, Map.of()).forEach((property, storage) -> {
            final Object value = property.get(entity);
            if (value == null) {
                return;
            }

            storage.deleteIfEqual(value, entity.getId());
        });

        this.groupIndexMap.getOrDefault(tier, Map.of()).forEach((property, storage) -> {
            final Object value = property.get(entity);
            if (value == null) {
                return;
            }

            storage.remove(value, entity.getId());
        });
    }

    public void update(final Tier tier, final E previous, final E updated) {
        this.uniqueIndexMap.getOrDefault(tier, Map.of()).forEach((property, storage) -> {
            final Object oldValue = property.get(previous);
            final Object newValue = property.get(updated);

            if (Objects.equals(oldValue, newValue)) {
                return;
            }

            if (newValue != null) {
                this.saveUnique(storage, newValue, updated.getId());
            }

            if (oldValue != null) {
                storage.deleteIfEqual(oldValue, previous.getId());
            }
        });

        this.groupIndexMap.getOrDefault(tier, Map.of()).forEach((property, storage) -> {
            final Object oldValue = property.get(previous);
            final Object newValue = property.get(updated);

            if (Objects.equals(oldValue, newValue)) {
                return;
            }

            if (newValue != null) {
                storage.add(newValue, updated.getId());
            }

            if (oldValue != null) {
                storage.remove(oldValue, previous.getId());
            }
        });
    }

    private void saveUnique(final Storage<Object, UUID> storage, final Object value, final UUID id) {
        if (storage.saveIfAbsentOrEqual(value, id)) {
            return;
        }

        throw new IllegalStateException("Duplicate unique index value in %s".formatted(storage.getNamespace()));
    }
}