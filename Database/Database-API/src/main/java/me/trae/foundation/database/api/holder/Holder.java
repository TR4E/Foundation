package me.trae.foundation.database.api.holder;

import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.GroupedIndex;
import me.trae.foundation.database.api.index.UniqueIndex;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.tier.Tier;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface Holder<EntityType extends Entity> {

    Optional<EntityType> get(final UUID id, final Set<Tier> tiers);

    Optional<EntityType> get(final UUID id);

    List<EntityType> getAll(final Collection<UUID> ids);

    <Value> Optional<EntityType> getByProperty(final Property<EntityType, Value> property, final Value value);

    <Value> Optional<EntityType> getByIndex(final UniqueIndex<EntityType, Value> index, final Value key);

    <Value> List<EntityType> getAllByIndex(final GroupedIndex<EntityType, Value> index, final Value key);

    List<EntityType> getHeld();

    void holdAll();

    void hold(final UUID id);

    void release(final UUID id);

    boolean holds(final UUID id);

    void save(final EntityType entity);

    <Value> void set(final EntityType entity, final Property<EntityType, Value> property, final Value value);

    default <Value> void update(final EntityType entity, final Property<EntityType, Value> property, final Value value) {
        this.set(entity, property, value);
    }

    default <Value> void update(final EntityType entity, final Property<EntityType, Value> property, final Value value, final Runnable onSuccess, final Runnable onError) {
        try {
            this.update(entity, property, value);
        } catch (final RuntimeException exception) {
            onError.run();
            return;
        }

        onSuccess.run();
    }

    long increment(final EntityType entity, final Property<EntityType, Long> property, final long delta);

    default boolean incrementBuffered(final UUID id, final Property<EntityType, Long> property, final long delta) {
        throw new UnsupportedOperationException("This holder does not buffer counters");
    }

    long decrement(final EntityType entity, final Property<EntityType, Long> property, final long delta);

    boolean decrementIfAtLeast(final EntityType entity, final Property<EntityType, Long> property, final long delta, final long floor);

    void delete(final EntityType entity);

    void reindex(final EntityType entity);
}