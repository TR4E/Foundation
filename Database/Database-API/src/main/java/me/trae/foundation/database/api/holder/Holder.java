package me.trae.foundation.database.api.holder;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

public interface Holder<E extends Entity> {

    Database getDatabase();

    Class<E> getEntityType();

    String getNamespace();

    String getTableName();

    Set<Tier> getAssignedTiers();

    TenantScope getTenantScope();

    CoherenceScope getCoherenceScope();

    LocalCachePolicy getLocalCachePolicy();

    Duration getLocalCacheTTL();

    Duration getRedisCacheTTL();

    void pin(final E entity);

    void unpin(final E entity);

    boolean isPinnedByEntity(final E entity);

    boolean isPinnedById(final UUID id);

    void save(final E entity, final Runnable onSuccess, final Consumer<Throwable> onFailure);

    void delete(final E entity, final Runnable onSuccess, final Consumer<Throwable> onFailure);

    void update(final E entity, final Consumer<E> update, final Runnable onSuccess, final Consumer<Throwable> onFailure);

    <Value extends Number> void increment(final E entity, final Property<E, Value> property, final Value amount, final Runnable onSuccess, final Consumer<Throwable> onFailure);

    <Value extends Number> void decrement(final E entity, final Property<E, Value> property, final Value amount, final Runnable onSuccess, final Consumer<Throwable> onFailure);

    <Value extends Number> void incrementBuffered(final E entity, final Property<E, Value> property, final Value amount);

    <Value extends Number> void decrementBuffered(final E entity, final Property<E, Value> property, final Value amount);

    Optional<E> findById(final UUID id, final Set<Tier> tiers);

    default Optional<E> findById(final UUID id, final Tier tier) {
        return this.findById(id, Collections.singleton(tier));
    }

    default Optional<E> findById(final UUID id) {
        return this.findById(id, this.getAssignedTiers());
    }

    <Value> Optional<E> findByProperty(final Property<E, Value> property, final Value value, final Set<Tier> tiers);

    default <Value> Optional<E> findByProperty(final Property<E, Value> property, final Value value, final Tier tier) {
        return this.findByProperty(property, value, Collections.singleton(tier));
    }

    default <Value> Optional<E> findByProperty(final Property<E, Value> property, final Value value) {
        return this.findByProperty(property, value, this.getAssignedTiers());
    }

    <Value> Set<E> findAllByProperty(final Property<E, Value> property, final Value value, final Set<Tier> tiers);

    default <Value> Set<E> findAllByProperty(final Property<E, Value> property, final Value value, final Tier tier) {
        return this.findAllByProperty(property, value, Collections.singleton(tier));
    }

    default <Value> Set<E> findAllByProperty(final Property<E, Value> property, final Value value) {
        return this.findAllByProperty(property, value, this.getAssignedTiers());
    }
}