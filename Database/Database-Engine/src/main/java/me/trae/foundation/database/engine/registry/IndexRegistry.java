package me.trae.foundation.database.engine.registry;

import lombok.Getter;
import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
        return this.uniqueIndexMap.getOrDefault(tier, Collections.emptyMap()).containsKey(property) || this.groupIndexMap.getOrDefault(tier, Collections.emptyMap()).containsKey(property);
    }

    public Set<UUID> find(final Tier tier, final Property<E, ?> property, final Object value) {
        if (value == null) {
            return Collections.emptySet();
        }

        final Storage<Object, UUID> uniqueStorage = this.uniqueIndexMap.getOrDefault(tier, Collections.emptyMap()).get(property);
        if (uniqueStorage != null) {
            return uniqueStorage.get(this.encodeIndexValue(tier, property, value)).map(Set::of).orElseGet(Set::of);
        }

        final IndexStorage groupStorage = this.groupIndexMap.getOrDefault(tier, Collections.emptyMap()).get(property);
        if (groupStorage != null) {
            return groupStorage.get(this.encodeIndexValue(tier, property, value));
        }

        throw new IllegalArgumentException("Property is not indexed");
    }

    public boolean repairUniqueReservation(final Property<E, ?> property, final UniqueReservationException exception, final E current) {
        final Storage<Object, UUID> storage = this.uniqueIndexMap.getOrDefault(Tier.REDIS, Collections.emptyMap()).get(property);

        if (storage == null) {
            return false;
        }

        if (current != null && Objects.deepEquals(this.encodeIndexValue(Tier.REDIS, property, property.get(current)), exception.getValue())) {
            return false;
        }

        if (storage.deleteIfEqual(exception.getValue(), exception.getOwner())) {
            return true;
        }

        return storage.get(exception.getValue()).filter(exception.getOwner()::equals).isEmpty();
    }

    public Runnable reserveUnique(final E previous, final E updated, final boolean reserveLocal, final boolean recheckRedisMemory) {
        return this.reserveUnique(reserveLocal ? new Tier[]{Tier.REDIS, Tier.LOCAL} : new Tier[]{Tier.REDIS}, previous, updated, true, recheckRedisMemory);
    }

    public Runnable reserveUnique(final E previous, final E updated, final boolean reserveLocal) {
        return this.reserveUnique(previous, updated, reserveLocal, false);
    }

    public Runnable reserveUnique(final Tier tier, final E previous, final E updated) {
        return this.reserveUnique(new Tier[]{tier}, previous, updated, false, false);
    }

    public Runnable reserveUnique(final E previous, final E updated) {
        return this.reserveUnique(previous, updated, true);
    }

    public void save(final Tier tier, final E entity) {
        this.uniqueIndexMap.getOrDefault(tier, Collections.emptyMap()).forEach((property, storage) -> {
            final Object value = this.encodeIndexValue(tier, property, property.get(entity));
            if (value == null) {
                return;
            }

            this.saveUnique(storage, value, entity.getId());
        });

        this.groupIndexMap.getOrDefault(tier, Collections.emptyMap()).forEach((property, storage) -> {
            final Object value = this.encodeIndexValue(tier, property, property.get(entity));
            if (value == null) {
                return;
            }

            storage.add(value, entity.getId());
        });
    }

    public void delete(final Tier tier, final E entity) {
        this.uniqueIndexMap.getOrDefault(tier, Collections.emptyMap()).forEach((property, storage) -> {
            final Object value = this.encodeIndexValue(tier, property, property.get(entity));
            if (value == null) {
                return;
            }

            storage.deleteIfEqual(value, entity.getId());
        });

        this.groupIndexMap.getOrDefault(tier, Collections.emptyMap()).forEach((property, storage) -> {
            final Object value = this.encodeIndexValue(tier, property, property.get(entity));
            if (value == null) {
                return;
            }

            storage.remove(value, entity.getId());
        });
    }

    public void update(final Tier tier, final E previous, final E updated) {
        this.uniqueIndexMap.getOrDefault(tier, Collections.emptyMap()).forEach((property, storage) -> {
            final Object oldValue = this.encodeIndexValue(tier, property, property.get(previous));
            final Object newValue = this.encodeIndexValue(tier, property, property.get(updated));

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

        this.groupIndexMap.getOrDefault(tier, Collections.emptyMap()).forEach((property, storage) -> {
            final Object oldValue = this.encodeIndexValue(tier, property, property.get(previous));
            final Object newValue = this.encodeIndexValue(tier, property, property.get(updated));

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

    public void evictRedis(final E entity) {
        this.uniqueIndexMap.getOrDefault(Tier.REDIS, Collections.emptyMap()).forEach((property, storage) -> {
            if (property.getIndexType() != IndexType.UNIQUE && !property.hasTag(PropertyTag.MEMORY)) {
                return;
            }

            final Object value = this.encodeIndexValue(Tier.REDIS, property, property.get(entity));
            if (value == null) {
                return;
            }

            storage.deleteIfEqual(value, entity.getId());
        });

        this.groupIndexMap.getOrDefault(Tier.REDIS, Collections.emptyMap()).forEach((property, storage) -> {
            final Object value = this.encodeIndexValue(Tier.REDIS, property, property.get(entity));

            if (value != null) {
                storage.remove(value, entity.getId());
            }
        });
    }

    private Runnable reserveUnique(final Tier[] tiers, final E previous, final E updated, final boolean recoverable, final boolean recheckRedisMemory) {
        final List<Runnable> rollback = new ArrayList<>();

        try {
            for (final Tier tier : tiers) {
                this.uniqueIndexMap.getOrDefault(tier, Collections.emptyMap()).forEach((property, storage) -> {
                    final Object value = this.encodeIndexValue(tier, property, property.get(updated));
                    if (value == null) {
                        return;
                    }

                    if (previous != null && !(recheckRedisMemory && tier == Tier.REDIS && property.hasTag(PropertyTag.MEMORY)) && Objects.equals(this.encodeIndexValue(tier, property, property.get(previous)), value)) {
                        return;
                    }

                    final boolean existed = storage.get(value).filter(updated.getId()::equals).isPresent();

                    if (!storage.saveIfAbsentOrEqual(value, updated.getId())) {
                        if (recoverable && tier == Tier.REDIS) {
                            final Optional<UUID> owner = storage.get(value);

                            if (owner.isPresent() && !owner.get().equals(updated.getId())) {
                                throw new UniqueReservationException(property.getFieldName(), value, owner.get(), storage.getNamespace());
                            }
                        }

                        throw new IllegalStateException("Duplicate unique index value in %s".formatted(storage.getNamespace()));
                    }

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

    private <Value> Object encodeIndexValue(final Tier tier, final Property<E, Value> property, final Object value) {
        if (value == null) {
            return null;
        }

        final ValueConverter<Value, ?> valueConverter = property.getValueConverter();

        final Object encoded = valueConverter != null ? valueConverter.serialize(property.getValueType().cast(value)) : value;

        if (tier == Tier.LOCAL && encoded instanceof final byte[] bytes) {
            return ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer();
        }

        return encoded;
    }

    private void saveUnique(final Storage<Object, UUID> storage, final Object value, final UUID id) {
        if (storage.saveIfAbsentOrEqual(value, id)) {
            return;
        }

        throw new IllegalStateException("Duplicate unique index value in %s".formatted(storage.getNamespace()));
    }

    @Getter
    public static final class UniqueReservationException extends IllegalStateException {

        private final String propertyName;

        private final Object value;

        private final UUID owner;

        private UniqueReservationException(final String propertyName, final Object value, final UUID owner, final String namespace) {
            super("Duplicate unique index value in %s".formatted(namespace));

            this.propertyName = propertyName;
            this.value = value;
            this.owner = owner;
        }
    }
}