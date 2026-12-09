package me.trae.foundation.database.engine.holder;

import lombok.Getter;
import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceChannel;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.holder.Holder;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.query.Condition;
import me.trae.foundation.database.api.query.Condition.Operator;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.storage.DistributedStorageProvider;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.PersistentStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.concurrency.InFlight;
import me.trae.foundation.database.concurrency.KeyLock;
import me.trae.foundation.database.engine.mutation.FailedBufferedMutation;
import me.trae.foundation.database.engine.registry.BufferedMutationRegistry;
import me.trae.foundation.database.engine.registry.IndexRegistry;
import me.trae.foundation.database.engine.registry.PinSnapshotRegistry;
import me.trae.foundation.database.engine.registry.PropertyRegistry;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public abstract class EntityHolder<E extends Entity> implements Holder<E> {

    private static final Tier[] READ_ORDER = {Tier.LOCAL, Tier.REDIS, Tier.POSTGRES};

    private static final Tier[] WRITE_ORDER = {Tier.POSTGRES, Tier.REDIS, Tier.LOCAL};

    private static final Set<Class<?>> QUERY_INDEX_TYPES = Set.of(String.class, UUID.class, boolean.class, Boolean.class, byte.class, Byte.class, short.class, Short.class, int.class, Integer.class, long.class, Long.class, BigInteger.class, char.class, Character.class, Instant.class, LocalDate.class, LocalTime.class, LocalDateTime.class, byte[].class);

    private static final long TIMEOUT = 10_000L;

    private final InFlight<Lookup, LookupResult<E>> inFlight = new InFlight<>();

    private final KeyLock<UUID> keyLock = new KeyLock<>();

    private final Set<UUID> pinnedEntitySet = ConcurrentHashMap.newKeySet();

    private final ConcurrentHashMap<UUID, Long> localAccessMap = new ConcurrentHashMap<>();

    @Getter
    private final Database database;

    @Getter
    private final Class<E> entityType;

    @Getter
    private final String namespace, tableName;

    @Getter
    private final Set<Tier> assignedTiers;

    @Getter
    private final TenantScope tenantScope;

    @Getter
    private final CoherenceScope coherenceScope;

    @Getter
    private final LocalCachePolicy localCachePolicy;

    @Getter
    private final Duration localCacheTTL, redisCacheTTL;

    private final Tier authoritativeTier;

    private final boolean localOwnership, localExpiration, hasMemoryProperties, hasIndexedMemoryProperties;

    private final List<Property<E, ?>> localMemoryUniqueProperties;

    private final long localCacheNanos, redisCacheMillis;

    private final PropertyRegistry<E> propertyRegistry;
    private final BufferedMutationRegistry<E> bufferedMutationRegistry;
    private final PinSnapshotRegistry pinSnapshotRegistry;
    private final IndexRegistry<E> indexRegistry;

    private final Map<Tier, Storage<UUID, E>> storages;

    private final PersistentStorage<E> persistentStorage;

    private final ExpiringStorage<UUID, E> expiringRedis;

    private final DistributedStorageProvider distributedStorageProvider;

    private final String distributedNamespace;

    private final CoherenceChannel coherenceChannel;

    private final BiConsumer<UUID, Boolean> publisher;

    protected EntityHolder(final Database database, final Class<E> entityType, final Class<?> propertyType, final String namespace, final String tableName, final Set<Tier> assignedTiers, final TenantScope tenantScope, final CoherenceScope coherenceScope, final LocalCachePolicy localCachePolicy, final Duration localCacheTTL, final Duration redisCacheTTL) {
        synchronized (database) {
            database.requireOpen();

            if (assignedTiers.isEmpty()) {
                throw new IllegalArgumentException("Holder must have at least one assigned tier");
            }

            if (tenantScope == null) {
                throw new IllegalArgumentException("Invalid tenant scope");
            }

            if (coherenceScope == null) {
                throw new IllegalArgumentException("Invalid coherence scope");
            }

            if (coherenceScope == CoherenceScope.DISTRIBUTED && !assignedTiers.contains(Tier.REDIS)) {
                throw new IllegalArgumentException("Distributed coherence requires Redis");
            }

            if (localCachePolicy == null) {
                throw new IllegalArgumentException("Invalid LOCAL cache policy");
            }

            if (localCacheTTL == null || localCacheTTL.isNegative() || localCacheTTL.isZero()) {
                throw new IllegalArgumentException("Invalid LOCAL cache TTL");
            }

            if (redisCacheTTL == null || redisCacheTTL.isNegative() || redisCacheTTL.isZero()) {
                throw new IllegalArgumentException("Invalid REDIS cache TTL");
            }

            this.database = database;
            this.entityType = entityType;
            this.namespace = namespace;
            this.tableName = tableName;
            this.assignedTiers = Set.copyOf(assignedTiers);
            this.tenantScope = tenantScope;
            this.coherenceScope = coherenceScope;
            this.localCachePolicy = localCachePolicy;
            this.localCacheTTL = localCacheTTL;
            this.redisCacheTTL = redisCacheTTL;

            this.authoritativeTier = this.resolveAuthoritativeTier();

            this.pinSnapshotRegistry = this.assignedTiers.contains(Tier.LOCAL) && this.authoritativeTier != Tier.LOCAL && this.localCachePolicy != LocalCachePolicy.AUTOMATIC ? new PinSnapshotRegistry() : null;

            this.propertyRegistry = new PropertyRegistry<>(entityType, propertyType);
            this.hasMemoryProperties = this.propertyRegistry.getPropertyMap().size() != this.propertyRegistry.getPersistentPropertyMap().size();

            final List<Property<E, ?>> indexedMemoryProperties = this.propertyRegistry.getIndexedPropertyMap().values().stream().filter(property -> property.hasTag(PropertyTag.MEMORY)).toList();

            this.hasIndexedMemoryProperties = !indexedMemoryProperties.isEmpty();
            this.localMemoryUniqueProperties = this.assignedTiers.contains(Tier.LOCAL) && this.authoritativeTier != Tier.LOCAL ? indexedMemoryProperties.stream().filter(property -> property.hasTag(PropertyTag.INDEX_UNIQUE)).toList() : Collections.emptyList();

            final boolean localUniqueOwnership = !this.assignedTiers.contains(Tier.REDIS) && this.propertyRegistry.getIndexedPropertyMap().values().stream().anyMatch(property -> property.hasTag(PropertyTag.INDEX_UNIQUE) && !property.hasTag(PropertyTag.MEMORY) && property.getIndexType() != IndexType.UNIQUE);

            this.localOwnership = this.authoritativeTier == Tier.LOCAL || localUniqueOwnership;

            this.localExpiration = this.assignedTiers.contains(Tier.LOCAL) && this.authoritativeTier != Tier.LOCAL && !localUniqueOwnership && this.localCachePolicy != LocalCachePolicy.MANUAL;

            if (this.assignedTiers.contains(Tier.LOCAL) && this.authoritativeTier != Tier.LOCAL && localUniqueOwnership && this.localCachePolicy != LocalCachePolicy.AUTOMATIC) {
                throw new IllegalArgumentException("LOCAL is required to retain persistent unique ownership");
            }

            this.localCacheNanos = localCacheTTL.toNanos();
            this.redisCacheMillis = Math.max(1L, redisCacheTTL.toMillis());

            this.bufferedMutationRegistry = new BufferedMutationRegistry<>(this.propertyRegistry.getPropertyMap().values());

            final Map<Tier, Storage<UUID, E>> storages = new EnumMap<>(Tier.class);

            for (final Tier tier : this.assignedTiers) {
                final String name = tier == Tier.POSTGRES ? this.tableName : this.namespace;

                storages.put(tier, database.getStorageProvider(tier).createEntityStorage(entityType, name, this.propertyRegistry.getPropertyMap(), this.tenantScope));
            }

            this.storages = Map.copyOf(storages);

            final Storage<UUID, E> redis = this.storages.get(Tier.REDIS);

            this.expiringRedis = this.authoritativeTier == Tier.POSTGRES && redis != null ? this.resolveExpiringRedis(redis) : null;

            this.indexRegistry = new IndexRegistry<>(database, this.propertyRegistry, namespace, this.assignedTiers, this.tenantScope);

            this.persistentStorage = this.resolvePersistentStorage();

            this.distributedStorageProvider = this.resolveDistributedStorageProvider();

            this.distributedNamespace = this.distributedStorageProvider != null ? this.storages.get(Tier.REDIS).getNamespace() : null;

            this.coherenceChannel = this.coherenceScope == CoherenceScope.DISTRIBUTED ? this.distributedStorageProvider.openTargetedChannel(this.distributedNamespace, this::invalidateLocal, this::clearPin, this::invalidateBulkPinSnapshots) : null;

            this.publisher = this.coherenceChannel != null ? this.coherenceChannel::publish : null;

            this.database.registerBufferedMutation(this::flushBufferedMutations, this::hasBufferedMutations, this.bufferedMutationRegistry::close);
        }
    }

    protected EntityHolder(final Database database, final Class<E> entityType, final Class<?> propertyType, final String namespace, final String tableName, final Set<Tier> assignedTiers, final TenantScope tenantScope, final CoherenceScope coherenceScope) {
        this(database, entityType, propertyType, namespace, tableName, assignedTiers, tenantScope, coherenceScope, LocalCachePolicy.AUTOMATIC, Duration.ofMinutes(5), Duration.ofMinutes(10));
    }

    @Override
    public final void pin(final E entity) {
        this.validatePinning();

        final UUID id = entity.getId();

        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        this.executeLocal(id, () -> {
            synchronized (storage) {
                final boolean exists = storage.contains(id);

                if (!exists && !this.pinSnapshotRegistry.contains(entity)) {
                    throw new ConcurrentModificationException("Entity %s snapshot is no longer valid for pinning".formatted(id));
                }

                final boolean added = this.pinnedEntitySet.add(id);

                try {
                    if (!exists && !this.write(Tier.LOCAL, storage, entity)) {
                        throw new IllegalStateException("A LOCAL MEMORY index value already has an owner");
                    }

                    this.localAccessMap.remove(id);
                } catch (final RuntimeException | Error exception) {
                    if (added) {
                        this.pinnedEntitySet.remove(id);
                    }

                    throw exception;
                }
            }
        });
    }

    @Override
    public final void unpin(final E entity) {
        this.validatePinning();

        final UUID id = entity.getId();

        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        synchronized (storage) {
            if (!this.pinnedEntitySet.remove(id)) {
                return;
            }

            if (this.localCachePolicy == LocalCachePolicy.MANUAL) {
                this.remove(Tier.LOCAL, storage, id);

                return;
            }

            if (storage.contains(id)) {
                this.localAccessMap.put(id, System.nanoTime());
            } else {
                this.localAccessMap.remove(id);
            }
        }
    }

    @Override
    public final boolean isPinnedByEntity(final E entity) {
        return this.pinnedEntitySet.contains(entity.getId());
    }

    @Override
    public final boolean isPinnedById(final UUID id) {
        return this.pinnedEntitySet.contains(id);
    }

    @Override
    public final void save(final E entity, final Runnable onSuccess, final Consumer<Throwable> onFailure) {
        this.mutate(entity.getId(), () -> {
            final Storage<UUID, E> authoritativeStorage = this.storages.get(this.authoritativeTier);

            if (authoritativeStorage.contains(entity.getId())) {
                throw new DuplicateEntityException(entity.getId());
            }

            final E copy = this.propertyRegistry.copy(entity);

            this.verifyLease();

            final Runnable rollback = this.reserveUnique(null, copy, false);

            if (this.authoritativeTier == Tier.POSTGRES) {
                try {
                    this.preparePersistentMutation(copy.getId());
                    this.verifyLease();
                    authoritativeStorage.save(copy.getId(), copy);
                } catch (final RuntimeException exception) {
                    this.rollback(rollback, exception);

                    throw exception;
                }
            } else {
                this.write(this.authoritativeTier, copy);
            }

            for (final Tier tier : WRITE_ORDER) {
                if (tier == this.authoritativeTier || !this.assignedTiers.contains(tier)) {
                    continue;
                }

                this.write(tier, copy);
            }
        }, onSuccess, onFailure);
    }

    @Override
    public final void delete(final E entity, final Runnable onSuccess, final Consumer<Throwable> onFailure) {
        this.mutate(entity.getId(), () -> {
            final UUID id = entity.getId();

            final Optional<MutationSnapshot<E>> result = this.getMutationSnapshot(id);

            if (result.isEmpty()) {
                this.clearPin(id);

                for (final Tier tier : WRITE_ORDER) {
                    if (tier == this.authoritativeTier || !this.assignedTiers.contains(tier)) {
                        continue;
                    }

                    this.remove(tier, id);
                }

                return;
            }

            final MutationSnapshot<E> snapshot = result.get();

            if (this.persistentStorage != null) {
                this.preparePersistentMutation(id);

                this.verifyLease();

                if (!this.persistentStorage.delete(id, snapshot.revision())) {
                    throw new ConcurrentModificationException("Entity %s revision has changed".formatted(id));
                }

                this.indexRegistry.delete(Tier.REDIS, snapshot.entity());
            } else {
                this.remove(this.authoritativeTier, id);
            }

            this.clearPin(id);

            for (final Tier tier : WRITE_ORDER) {
                if (tier == this.authoritativeTier || !this.assignedTiers.contains(tier)) {
                    continue;
                }

                this.remove(tier, id);
            }
        }, onSuccess, onFailure, true);
    }

    @Override
    public final void update(final E entity, final Consumer<E> update, final Runnable onSuccess, final Consumer<Throwable> onFailure) {
        final AtomicReference<PreparedUpdate<E>> preparedUpdate = new AtomicReference<>();

        this.mutate(entity.getId(), () -> {
            final UUID id = entity.getId();

            final MutationSnapshot<E> snapshot = this.getMutationSnapshot(id).orElseThrow();

            final E previous = snapshot.entity();

            final PreparedUpdate<E> prepared = preparedUpdate.get();

            final E updated;

            if (prepared == null) {
                updated = this.propertyRegistry.copy(previous);

                update.accept(updated);

                preparedUpdate.set(new PreparedUpdate<>(snapshot, updated));
            } else {
                if (snapshot.revision() != prepared.snapshot().revision() || !this.propertyRegistry.changes(prepared.snapshot().entity(), previous, false).isEmpty()) {
                    throw new ConcurrentModificationException("Entity %s changed during reservation recovery".formatted(id));
                }

                updated = prepared.updated();
            }

            if (!previous.getId().equals(updated.getId())) {
                throw new IllegalArgumentException("Entity ID cannot be modified");
            }

            final Map<String, Object> changes = this.propertyRegistry.changes(previous, updated, false);

            if (changes.isEmpty()) {
                return;
            }

            this.verifyLease();

            final Runnable rollback = this.reserveUnique(previous, updated, snapshot.recheckRedisMemory());

            if (this.persistentStorage != null) {
                final Map<String, Object> persistentChanges = this.propertyRegistry.changes(previous, updated, true);

                if (!persistentChanges.isEmpty()) {
                    try {
                        this.preparePersistentMutation(id);

                        this.verifyLease();

                        if (!this.persistentStorage.update(id, snapshot.revision(), persistentChanges)) {
                            throw new ConcurrentModificationException("Entity %s revision has changed".formatted(id));
                        }
                    } catch (final RuntimeException exception) {
                        this.rollback(rollback, exception);

                        throw exception;
                    }

                    this.indexRegistry.update(Tier.REDIS, previous, updated);
                }
            } else {
                this.write(this.authoritativeTier, updated);
            }

            for (final Tier tier : WRITE_ORDER) {
                if (tier == this.authoritativeTier || !this.assignedTiers.contains(tier)) {
                    continue;
                }

                this.write(tier, updated);
            }
        }, onSuccess, onFailure);
    }

    @Override
    public final <Value extends Number> void increment(final E entity, final Property<E, Value> property, final Value amount, final Runnable onSuccess, final Consumer<Throwable> onFailure) {
        if (!this.propertyRegistry.contains(property)) {
            onFailure.accept(new IllegalArgumentException("Property is not registered"));
            return;
        }

        this.update(entity, updated -> property.set(updated, this.calculate(property.get(updated), amount, false)), onSuccess, onFailure);
    }

    @Override
    public final <Value extends Number> void decrement(final E entity, final Property<E, Value> property, final Value amount, final Runnable onSuccess, final Consumer<Throwable> onFailure) {
        if (!this.propertyRegistry.contains(property)) {
            onFailure.accept(new IllegalArgumentException("Property is not registered"));
            return;
        }

        this.update(entity, updated -> property.set(updated, this.calculate(property.get(updated), amount, true)), onSuccess, onFailure);
    }

    @Override
    public final <Value extends Number> void incrementBuffered(final E entity, final Property<E, Value> property, final Value amount) {
        this.bufferedMutationRegistry.increment(entity, property, amount);
    }

    @Override
    public final <Value extends Number> void decrementBuffered(final E entity, final Property<E, Value> property, final Value amount) {
        this.bufferedMutationRegistry.decrement(entity, property, amount);
    }

    @Override
    public final Optional<E> findById(final UUID id, final Set<Tier> tiers) {
        final Set<Tier> requestedTiers = Set.copyOf(tiers);

        this.validateTiers(requestedTiers);

        final Collection<UUID> interests = this.retainInterest(id, this.pinSnapshotRegistry != null || requestedTiers.contains(Tier.LOCAL));

        final PinSnapshotRegistry.Read read = this.beginPinRead(id);

        try {
            if (requestedTiers.contains(Tier.LOCAL)) {
                final Optional<E> result = this.readLocal(id);

                if (result.isPresent()) {
                    if (this.coherenceScope == CoherenceScope.STANDALONE) {
                        return result.map(entity -> this.copyForPin(entity, read));
                    }

                    final Optional<E> remote = this.readRedis(id);

                    if (remote.isPresent()) {
                        if (!this.propertyRegistry.changes(result.get(), remote.get(), false).isEmpty()) {
                            return Optional.of(this.copyReplacementForPin(remote.get(), read));
                        }

                        return remote.map(entity -> this.copyForPin(entity, read));
                    }

                    this.invalidateLocal(id);
                }
            }

            final LookupResult<E> result = this.inFlight.execute(new Lookup(id, requestedTiers), () -> new LookupResult<>(this.fetch(id, requestedTiers), read), TIMEOUT);

            return result.entity().map(entity -> this.copyForPin(entity, result.read()));
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException("Entity lookup interrupted", exception);
        } catch (final TimeoutException exception) {
            throw new IllegalStateException("Entity lookup timed out", exception);
        } finally {
            try {
                this.endPinRead(read);
            } finally {
                this.releaseInterest(interests);
            }
        }
    }

    @Override
    public final <Value> Optional<E> findByProperty(final Property<E, Value> property, final Value value, final Set<Tier> tiers) {
        if (property == null) {
            throw new IllegalArgumentException("Property is not registered");
        }

        this.validateTiers(tiers);

        if (tiers.contains(Tier.POSTGRES) && !property.hasTag(PropertyTag.MEMORY)) {
            final String name = this.propertyRegistry.getName(property);

            if (this.persistentStorage.supportsExactLookup(name)) {
                final Optional<E> result = this.persistentStorage.findBy(name, value);

                return result.flatMap(entity -> this.execute(entity.getId(), () -> this.readPersistentMatch(entity.getId(), property, value, tiers)));
            }
        }

        return this.findByCondition(property, value == null ? Condition.isNull() : Condition.equalTo(value), tiers);
    }

    @Override
    public final <Value> Set<E> findAllByProperty(final Property<E, Value> property, final Value value, final Set<Tier> tiers) {
        if (property == null) {
            throw new IllegalArgumentException("Property is not registered");
        }

        this.validateTiers(tiers);

        if (tiers.contains(Tier.POSTGRES) && !property.hasTag(PropertyTag.MEMORY)) {
            final String name = this.propertyRegistry.getName(property);

            if (this.persistentStorage.supportsExactLookup(name)) {
                return Set.copyOf(this.readQueryResults(() -> this.persistentStorage.findAllBy(name, value), tiers, Tier.POSTGRES, this.propertyRegistry::copy));
            }
        }

        return Set.copyOf(this.findAllByCondition(property, value == null ? Condition.isNull() : Condition.equalTo(value), tiers));
    }

    @Override
    public final List<E> findAllByQuery(final Query<E> query, final Set<Tier> tiers) {
        final Set<Tier> requestedTiers = Set.copyOf(tiers);

        this.validateTiers(requestedTiers);

        if (query == null || query.getEntityType() != this.entityType) {
            throw new IllegalArgumentException("Invalid query for %s".formatted(this.entityType.getSimpleName()));
        }

        final boolean persistent = this.validateQuery(query);

        if (persistent && requestedTiers.contains(Tier.POSTGRES)) {
            return this.readQueryResults(() -> this.persistentStorage.findAllByQuery(query), requestedTiers, Tier.POSTGRES, entity -> this.propertyRegistry.copy(entity, false));
        }

        final boolean local = requestedTiers.contains(Tier.LOCAL);
        final boolean redis = requestedTiers.contains(Tier.REDIS);

        if (!local && !redis) {
            throw new IllegalArgumentException("PostgreSQL queries cannot filter or sort on MEMORY properties");
        }

        return this.readQueryResults(() -> this.findCacheQuery(query, local, redis), requestedTiers, redis ? Tier.REDIS : Tier.LOCAL, Function.identity());
    }


    public final void expireLocal() {
        if (this.pinSnapshotRegistry != null) {
            this.pinSnapshotRegistry.clean();
        }

        if (this.localExpiration) {
            final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

            final long now = System.nanoTime();

            final long ttl = this.localCacheNanos;

            this.localAccessMap.forEach((id, lastAccess) -> {
                if (now - lastAccess < ttl) {
                    return;
                }

                synchronized (storage) {
                    final Long currentAccess = this.localAccessMap.get(id);

                    if (currentAccess == null || this.isPinnedById(id) || System.nanoTime() - currentAccess < ttl) {
                        return;
                    }

                    this.remove(Tier.LOCAL, storage, id);
                }
            });
        }

        if (this.coherenceChannel != null) {
            this.coherenceChannel.prune(this::hasCoherenceInterest);
        }
    }

    public final void expireRedis(final BooleanSupplier stopping) {
        if (this.expiringRedis == null) {
            return;
        }

        for (final UUID id : this.expiringRedis.findExpired(1024)) {
            if (stopping.getAsBoolean()) {
                return;
            }

            this.execute(id, () -> {
                if (!this.expiringRedis.isExpired(id)) {
                    return null;
                }

                this.expiringRedis.get(id).ifPresent(this.indexRegistry::evictRedis);

                this.expiringRedis.deleteWithExpiry(id);

                return null;
            });
        }
    }

    public final void flushBufferedMutations() {
        this.bufferedMutationRegistry.flush((mutation, onFailure) -> this.update(mutation.entity(), updated -> mutation.changes().forEach((property, amount) -> this.applyBufferedMutation(updated, property, amount)), () -> {}, onFailure));
    }

    public final boolean hasBufferedMutations() {
        return !this.bufferedMutationRegistry.isEmpty();
    }

    public final Map<UUID, FailedBufferedMutation<E>> getFailedBufferedMutations() {
        return this.bufferedMutationRegistry.getFailures();
    }

    public final void resolveBufferedMutationFailure(final UUID id, final boolean committed) {
        this.bufferedMutationRegistry.resolveFailure(id, committed);
    }

    public final void closeCoherence() {
        if (this.coherenceChannel != null) {
            this.coherenceChannel.close();
        }
    }

    private Optional<MutationSnapshot<E>> getMutationSnapshot(final UUID id, final Set<Tier> tiers, final boolean mutation) {
        if (this.persistentStorage == null) {
            return this.storages.get(this.authoritativeTier).get(id).map(entity -> new MutationSnapshot<>(this.propertyRegistry.copy(entity), 0L, false));
        }

        final Optional<PersistentStorage.Snapshot<E>> result = this.persistentStorage.getSnapshot(id);

        if (result.isEmpty()) {
            return Optional.empty();
        }

        final PersistentStorage.Snapshot<E> snapshot = result.get();

        final E entity = snapshot.entity();
        final E remote = this.hasMemoryProperties && tiers.contains(Tier.REDIS) ? this.expiringRedis.getAllUnexpired(List.of(id)).get(id) : null;
        final boolean recheckRedisMemory = mutation && this.hasIndexedMemoryProperties && tiers.contains(Tier.REDIS) && remote == null;

        if (recheckRedisMemory) {
            this.expiringRedis.get(id).ifPresent(expired -> {
                this.indexRegistry.evictRedis(expired);
                this.expiringRedis.deleteWithExpiry(id);
            });
        }

        if (this.hasMemoryProperties) {
            final E cached = remote == null && tiers.contains(Tier.LOCAL) && this.coherenceScope == CoherenceScope.STANDALONE ? this.readLocal(id, false).orElse(null) : remote;

            if (cached != null) {
                this.propertyRegistry.applyMemory(cached, entity);
            }
        }

        return Optional.of(new MutationSnapshot<>(this.propertyRegistry.copy(entity), snapshot.revision(), recheckRedisMemory));
    }

    private Optional<MutationSnapshot<E>> getMutationSnapshot(final UUID id) {
        return this.getMutationSnapshot(id, this.assignedTiers, true);
    }

    private Optional<E> fetch(final UUID id, final Set<Tier> tiers) {
        return this.execute(id, () -> {
            for (final Tier tier : READ_ORDER) {
                if (!tiers.contains(tier)) {
                    continue;
                }

                final Optional<E> result = tier == Tier.POSTGRES && this.hasMemoryProperties && tiers.size() > 1 ? this.getMutationSnapshot(id, tiers, false).map(MutationSnapshot::entity) : this.read(tier, id);

                if (result.isEmpty()) {
                    continue;
                }

                this.populate(tier, result.get(), tiers);

                return result;
            }

            if (!tiers.contains(this.authoritativeTier)) {
                throw new IllegalStateException("Entity absence cannot be confirmed from the requested tiers");
            }

            this.clearPin(id);

            return Optional.empty();
        });
    }

    private <Value> Optional<E> readPersistentMatch(final UUID id, final Property<E, Value> property, final Value value, final Set<Tier> tiers) {
        final Collection<UUID> interests = this.retainInterest(id, this.pinSnapshotRegistry != null || tiers.contains(Tier.LOCAL));

        final PinSnapshotRegistry.Read read = this.beginPinRead(id);

        try {
            final Optional<E> result = this.hasMemoryProperties && tiers.size() > 1 ? this.getMutationSnapshot(id, tiers, false).map(MutationSnapshot::entity) : this.storages.get(Tier.POSTGRES).get(id);

            final Optional<E> matched = result.filter(entity -> this.matchesValue(property, property.get(entity), value));

            matched.ifPresent(entity -> this.populate(Tier.POSTGRES, entity, tiers));

            return matched.map(entity -> this.copyForPin(entity, read));
        } finally {
            try {
                this.endPinRead(read);
            } finally {
                this.releaseInterest(interests);
            }
        }
    }

    private Optional<E> read(final Tier tier, final UUID id) {
        final Optional<E> result = switch (tier) {
            case LOCAL -> this.readLocal(id);
            case REDIS -> this.readRedis(id);
            case POSTGRES -> this.storages.get(tier).get(id);
        };

        if (tier != Tier.LOCAL || this.coherenceScope != CoherenceScope.DISTRIBUTED || result.isEmpty()) {
            return result;
        }

        final Optional<E> remote = this.readRedis(id);
        if (remote.isEmpty()) {
            this.invalidateLocal(id);

            return Optional.empty();
        }

        if (!this.propertyRegistry.changes(result.get(), remote.get(), false).isEmpty()) {
            this.invalidatePinSnapshots(id);

            this.write(Tier.LOCAL, remote.get());
        }

        return remote;
    }

    private void preparePersistentMutation(final UUID id) {
        this.verifyLease();

        final Storage<UUID, E> redis = this.storages.get(Tier.REDIS);
        if (redis != null) {
            if (this.expiringRedis != null) {
                this.expiringRedis.deleteWithExpiry(id);
            } else {
                redis.delete(id);
            }
        }

        this.invalidateLocal(id);

        this.publish(id);
    }

    private void populate(final Tier source, final E entity, final Set<Tier> tiers) {
        for (final Tier tier : WRITE_ORDER) {
            if (tier.ordinal() >= source.ordinal() || !tiers.contains(tier)) {
                continue;
            }

            this.write(tier, entity);
        }
    }

    private Runnable reserveUnique(final E previous, final E updated, final boolean recheckRedisMemory) {
        if (this.assignedTiers.contains(Tier.REDIS) || this.localMemoryUniqueProperties.isEmpty() || !this.canCacheLocal(updated.getId())) {
            return this.indexRegistry.reserveUnique(previous, updated, this.localOwnership, recheckRedisMemory);
        }

        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        synchronized (storage) {
            if (!this.prepareLocalMemoryIndexes(storage, updated)) {
                throw new IllegalStateException("A LOCAL MEMORY index value already has an owner");
            }

            return this.indexRegistry.reserveUnique(previous, updated, true);
        }
    }

    private boolean prepareLocalMemoryIndexes(final Storage<UUID, E> storage, final E entity) {
        final UUID id = entity.getId();

        for (final Property<E, ?> property : this.localMemoryUniqueProperties) {
            for (final UUID owner : this.indexRegistry.find(Tier.LOCAL, property, property.get(entity))) {
                if (owner.equals(id)) {
                    continue;
                }

                if (!this.isLocalExpired(owner)) {
                    return false;
                }

                this.remove(Tier.LOCAL, storage, owner);
            }
        }

        return true;
    }

    private void write(final Tier tier, final E entity) {
        this.verifyLease();

        final Storage<UUID, E> storage = this.storages.get(tier);

        if (tier == Tier.LOCAL) {
            synchronized (storage) {
                this.write(tier, storage, entity);
            }

            return;
        }

        this.write(tier, storage, entity);
    }

    private boolean write(final Tier tier, final Storage<UUID, E> storage, final E entity) {
        final UUID id = entity.getId();

        if (tier == Tier.LOCAL) {
            if (!this.canCacheLocal(id)) {
                return false;
            }

            if (!this.prepareLocalMemoryIndexes(storage, entity)) {
                this.remove(Tier.LOCAL, storage, id);
                return false;
            }
        }

        final Optional<E> previous = storage.get(id);

        final E copy = this.propertyRegistry.copy(entity);

        this.indexRegistry.reserveUnique(tier, previous.orElse(null), copy);

        previous.ifPresent(previousEntity -> this.indexRegistry.update(tier, previousEntity, copy));

        this.indexRegistry.save(tier, copy);

        if (tier == Tier.REDIS && this.expiringRedis != null) {
            this.expiringRedis.saveWithExpiry(id, copy, this.redisCacheMillis);
        } else {
            storage.save(id, copy);
        }

        if (tier == Tier.LOCAL) {
            this.touchLocal(id);
        }

        return true;
    }

    private void remove(final Tier tier, final Storage<UUID, E> storage, final UUID id) {
        if (tier == Tier.LOCAL) {
            this.localAccessMap.remove(id);
        }

        final Optional<E> previous = storage.get(id);

        if (tier == Tier.REDIS && this.expiringRedis != null) {
            previous.ifPresent(entity -> this.indexRegistry.delete(tier, entity));
            this.expiringRedis.deleteWithExpiry(id);

            return;
        }

        if (previous.isEmpty()) {
            return;
        }

        storage.delete(id);

        this.indexRegistry.delete(tier, previous.get());
    }

    private void remove(final Tier tier, final UUID id) {
        if (tier != Tier.LOCAL) {
            this.verifyLease();
        }

        final Storage<UUID, E> storage = this.storages.get(tier);
        if (storage == null) {
            return;
        }

        if (tier == Tier.LOCAL) {
            synchronized (storage) {
                this.remove(tier, storage, id);
            }

            return;
        }

        this.remove(tier, storage, id);
    }

    private void invalidateLocal(final UUID id) {
        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);
        if (storage == null) {
            return;
        }

        synchronized (storage) {
            this.invalidatePinSnapshots(id);

            this.remove(Tier.LOCAL, storage, id);
        }
    }

    private void mutate(final UUID id, final Runnable operation, final Runnable onSuccess, final Consumer<Throwable> onFailure, final boolean deleted) {
        int attempts = 0;

        while (true) {
            try {
                this.executeWithInterest(id, () -> {
                    try {
                        operation.run();
                    } catch (final DuplicateEntityException | IndexRegistry.UniqueReservationException exception) {
                        throw exception;
                    } catch (final RuntimeException exception) {
                        if (this.authoritativeTier != Tier.LOCAL) {
                            this.invalidateLocal(id);
                        }

                        try {
                            this.publish(id);
                        } catch (final RuntimeException suppressed) {
                            exception.addSuppressed(suppressed);
                        }

                        throw exception;
                    }

                    this.invalidatePinSnapshots(id);

                    this.publish(id, deleted);

                    return null;
                });

                break;
            } catch (final IndexRegistry.UniqueReservationException exception) {
                if (attempts++ >= this.propertyRegistry.getIndexedPropertyMap().size()) {
                    onFailure.accept(exception);
                    return;
                }

                final boolean recovered;

                try {
                    recovered = this.recoverUniqueReservation(exception);
                } catch (final RuntimeException suppressed) {
                    exception.addSuppressed(suppressed);

                    onFailure.accept(exception);

                    return;
                }

                if (!recovered) {
                    onFailure.accept(exception);
                    return;
                }
            } catch (final Exception exception) {
                onFailure.accept(exception);

                return;
            }
        }

        onSuccess.run();
    }

    private void mutate(final UUID id, final Runnable operation, final Runnable onSuccess, final Consumer<Throwable> onFailure) {
        this.mutate(id, operation, onSuccess, onFailure, false);
    }

    private void publish(final UUID id) {
        this.publish(id, false);
    }

    private void publish(final UUID id, final boolean deleted) {
        if (this.publisher != null) {
            this.publisher.accept(id, deleted);
        }
    }

    private void rollback(final Runnable rollback, final RuntimeException exception) {
        try {
            rollback.run();
        } catch (final RuntimeException suppressed) {
            exception.addSuppressed(suppressed);
        }
    }

    private void verifyLease() {
        if (this.distributedStorageProvider != null) {
            this.distributedStorageProvider.verifyLease();
        }
    }

    private <Value> Value execute(final UUID id, final Supplier<Value> supplier) {
        try {
            return this.keyLock.execute(id, () -> {
                final Supplier<Value> operation = () -> {
                    if (this.distributedStorageProvider == null) {
                        return supplier.get();
                    }

                    return this.distributedStorageProvider.execute(this.distributedNamespace, id, supplier);
                };

                if (this.persistentStorage != null && this.distributedStorageProvider != null) {
                    return this.persistentStorage.execute(id, operation);
                }

                return operation.get();
            }, TIMEOUT);
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException("Entity operation interrupted", exception);
        } catch (final TimeoutException exception) {
            throw new IllegalStateException("Entity operation timed out", exception);
        }
    }

    private PersistentStorage<E> resolvePersistentStorage() {
        if (!this.assignedTiers.contains(Tier.POSTGRES)) {
            return null;
        }

        final Storage<UUID, E> storage = this.storages.get(Tier.POSTGRES);

        if (!(storage instanceof PersistentStorage<?>)) {
            throw new IllegalStateException("Postgres storage must implement PersistentStorage");
        }

        return (PersistentStorage<E>) storage;
    }

    private DistributedStorageProvider resolveDistributedStorageProvider() {
        if (!this.assignedTiers.contains(Tier.REDIS)) {
            return null;
        }

        if (!(this.database.getStorageProvider(Tier.REDIS) instanceof final DistributedStorageProvider provider)) {
            throw new IllegalStateException("Redis provider must implement DistributedStorageProvider");
        }

        return provider;
    }

    private Tier resolveAuthoritativeTier() {
        for (final Tier tier : WRITE_ORDER) {
            if (this.assignedTiers.contains(tier)) {
                return tier;
            }
        }

        throw new IllegalStateException("Holder has no authoritative tier");
    }

    private void validateTiers(final Set<Tier> tiers) {
        if (tiers.isEmpty() || !this.assignedTiers.containsAll(tiers)) {
            throw new IllegalArgumentException("Tiers %s not assigned to %s holder, assigned: %s".formatted(tiers, this.entityType.getSimpleName(), this.assignedTiers));
        }
    }

    private <Value> boolean matchesValue(final Property<E, Value> property, final Value first, final Value second) {
        if (first == second) {
            return true;
        }

        if (first == null || second == null) {
            return false;
        }

        final ValueConverter<Value, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            return Objects.deepEquals(valueConverter.serialize(first), valueConverter.serialize(second));
        }

        return Objects.deepEquals(first, second);
    }

    private boolean recoverUniqueReservation(final IndexRegistry.UniqueReservationException exception) {
        return this.execute(exception.getOwner(), () -> {
            final Property<E, ?> property = this.propertyRegistry.getProperty(exception.getPropertyName());

            final Optional<E> current;

            if (this.expiringRedis != null && property.hasTag(PropertyTag.MEMORY)) {
                final UUID owner = exception.getOwner();

                current = Optional.ofNullable(this.expiringRedis.getAllUnexpired(List.of(owner)).get(owner)).filter(_ -> this.persistentStorage.contains(owner));
            } else {
                current = this.storages.get(this.authoritativeTier).get(exception.getOwner());
            }

            return this.indexRegistry.repairUniqueReservation(property, exception, current.orElse(null));
        });
    }

    @SuppressWarnings("unchecked")
    private <Value extends Number> Value calculate(final Value current, final Value amount, final boolean subtract) {
        if (current == null || amount == null) {
            throw new IllegalArgumentException("Numeric values cannot be null");
        }

        final Number result = switch (current) {
            case final Integer value -> subtract ? Math.subtractExact(value, amount.intValue()) : Math.addExact(value, amount.intValue());
            case final Long value -> subtract ? Math.subtractExact(value, amount.longValue()) : Math.addExact(value, amount.longValue());
            case final Float value -> subtract ? value - amount.floatValue() : value + amount.floatValue();
            case final Double value -> subtract ? value - amount.doubleValue() : value + amount.doubleValue();
            default -> throw new IllegalArgumentException("Unsupported numeric type: " + current.getClass().getName());
        };

        if ((result instanceof final Double value && !Double.isFinite(value)) || (result instanceof final Float floatValue && !Float.isFinite(floatValue))) {
            throw new ArithmeticException("Non-finite numeric result");
        }

        return (Value) result;
    }

    private <Value> void applyBufferedMutation(final E entity, final Property<E, Value> property, final Number amount) {
        final Value current = property.get(entity);

        if (current == null) {
            throw new IllegalArgumentException("Numeric property cannot be null");
        }

        final Number result = switch (current) {
            case final Integer value -> Math.toIntExact(Math.addExact(value.longValue(), amount.longValue()));
            case final Long value -> Math.addExact(value, amount.longValue());
            case final Float value -> (float) (value.doubleValue() + amount.doubleValue());
            case final Double value -> value + amount.doubleValue();
            default -> throw new IllegalArgumentException("Unsupported numeric property");
        };

        if ((result instanceof final Float floatValue && !Float.isFinite(floatValue)) || (result instanceof final Double doubleValue && !Double.isFinite(doubleValue))) {
            throw new ArithmeticException("Non-finite numeric result");
        }

        property.set(entity, property.getValueType().cast(result));
    }

    private ExpiringStorage<UUID, E> resolveExpiringRedis(final Storage<UUID, E> storage) {
        if (storage instanceof ExpiringStorage<?, ?>) {
            return (ExpiringStorage<UUID, E>) storage;
        }

        throw new IllegalStateException("REDIS cache must support expiration");
    }

    private Optional<E> readRedis(final UUID id) {
        return this.expiringRedis == null ? this.storages.get(Tier.REDIS).get(id) : this.expiringRedis.getAndRefresh(id, this.redisCacheMillis);
    }

    private void clearPin(final UUID id) {
        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        if (storage == null) {
            return;
        }

        synchronized (storage) {
            this.invalidatePinSnapshots(id);

            this.pinnedEntitySet.remove(id);

            this.remove(Tier.LOCAL, storage, id);
        }
    }

    private Optional<E> readLocal(final UUID id, final boolean refresh) {
        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        if (this.authoritativeTier == Tier.LOCAL) {
            return storage.get(id);
        }

        synchronized (storage) {
            if (!this.canCacheLocal(id)) {
                return Optional.empty();
            }

            if (this.isLocalExpired(id)) {
                if (refresh) {
                    this.remove(Tier.LOCAL, storage, id);
                }

                return Optional.empty();
            }

            final Optional<E> result = storage.get(id);

            if (refresh && result.isPresent()) {
                this.touchLocal(id);
            }

            return result;
        }
    }

    private Optional<E> readLocal(final UUID id) {
        return this.readLocal(id, true);
    }

    private boolean isLocalExpired(final UUID id) {
        final Long lastAccess = this.localAccessMap.get(id);

        return lastAccess != null && !this.isPinnedById(id) && System.nanoTime() - lastAccess >= this.localCacheNanos;
    }

    private boolean canCacheLocal(final UUID id) {
        return this.authoritativeTier == Tier.LOCAL || this.localCachePolicy != LocalCachePolicy.MANUAL || this.isPinnedById(id);
    }

    private void touchLocal(final UUID id) {
        if (!this.localExpiration || this.isPinnedById(id)) {
            return;
        }

        this.localAccessMap.put(id, System.nanoTime());
    }

    private void validatePinning() {
        if (this.assignedTiers.contains(Tier.LOCAL) && this.authoritativeTier != Tier.LOCAL && this.localCachePolicy != LocalCachePolicy.AUTOMATIC) {
            return;
        }

        throw new IllegalStateException("LOCAL pinning is unavailable for this Holder");
    }

    private PinSnapshotRegistry.Read beginPinRead(final UUID id) {
        return this.pinSnapshotRegistry != null ? this.pinSnapshotRegistry.begin(id) : null;
    }

    private void endPinRead(final PinSnapshotRegistry.Read read) {
        if (read == null) {
            return;
        }

        this.pinSnapshotRegistry.end(read);
    }

    private E copyForPin(final E entity, final PinSnapshotRegistry.Read read) {
        final E copy = this.propertyRegistry.copy(entity);

        if (read != null) {
            this.pinSnapshotRegistry.remember(copy, read);
        }

        return copy;
    }

    private void invalidatePinSnapshots(final UUID id) {
        if (this.pinSnapshotRegistry == null) {
            return;
        }

        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        synchronized (storage) {
            this.pinSnapshotRegistry.invalidate(id);
        }
    }

    private void executeLocal(final UUID id, final Runnable runnable) {
        try {
            this.keyLock.execute(id, runnable, TIMEOUT);
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException("LOCAL entity operation interrupted", exception);
        } catch (final TimeoutException exception) {
            throw new IllegalStateException("LOCAL entity operation timed out", exception);
        }
    }

    private void mergeBulkMemory(final List<E> entities, final Set<Tier> tiers) {
        if (entities.isEmpty()) {
            return;
        }

        final Map<UUID, E> remote = tiers.contains(Tier.REDIS) ? this.expiringRedis.getAllUnexpired(entities.stream().map(Entity::getId).toList()) : Collections.emptyMap();
        final boolean useLocal = tiers.contains(Tier.LOCAL) && this.coherenceScope == CoherenceScope.STANDALONE;

        for (final E entity : entities) {
            final E cached = remote.get(entity.getId());

            if (cached != null) {
                this.propertyRegistry.applyMemory(cached, entity);
            } else if (useLocal) {
                this.readLocal(entity.getId(), false).ifPresent(local -> this.propertyRegistry.applyMemory(local, entity));
            }
        }
    }

    private E copyReplacementForPin(final E entity, final PinSnapshotRegistry.Read read) {
        final E copy = this.propertyRegistry.copy(entity);

        final UUID id = entity.getId();

        if (read == null) {
            this.invalidateLocal(id);

            return copy;
        }

        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        synchronized (storage) {
            if (this.pinSnapshotRegistry.rememberReplacement(copy, read)) {
                this.remove(Tier.LOCAL, storage, id);
            }
        }

        return copy;
    }

    private Collection<UUID> retainInterest(final UUID id, final boolean required) {
        if (!required || this.coherenceChannel == null || !this.assignedTiers.contains(Tier.LOCAL)) {
            return Set.of();
        }

        final Set<UUID> ids = Set.of(id);

        this.coherenceChannel.retain(ids);

        return ids;
    }

    private void releaseInterest(final Collection<UUID> ids) {
        if (!ids.isEmpty()) {
            this.coherenceChannel.release(ids);
        }
    }

    private boolean hasCoherenceInterest(final UUID id) {
        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);
        if (storage == null) {
            return false;
        }

        synchronized (storage) {
            return storage.contains(id) || this.pinnedEntitySet.contains(id) || (this.pinSnapshotRegistry != null && this.pinSnapshotRegistry.hasInterest(id));
        }
    }

    private void invalidateBulkPinSnapshots(final UUID id) {
        if (this.pinSnapshotRegistry != null) {
            this.pinSnapshotRegistry.invalidateBulk(id);
        }
    }

    private <Value> Value executeWithInterest(final UUID id, final Supplier<Value> supplier) {
        final Collection<UUID> interests = this.retainInterest(id, this.canCacheLocal(id));

        try {
            return this.execute(id, supplier);
        } finally {
            this.releaseInterest(interests);
        }
    }

    private boolean validateQuery(final Query<E> query) {
        boolean persistent = true;

        for (final Query.Filter<E> filter : query.getFilters()) {
            persistent &= filter.group() == null ? this.validateQueryProperty(filter.property()) : this.validateQuery(filter.group());
        }

        for (final Query.Order<E> order : query.getOrders()) {
            persistent &= this.validateQueryProperty(order.property());
        }

        return persistent;
    }

    private boolean validateQueryProperty(final Property<E, ?> property) {
        if (!this.propertyRegistry.contains(property)) {
            throw new IllegalArgumentException("Property is not registered");
        }

        return !property.hasTag(PropertyTag.MEMORY);
    }

    private List<Query.Filter<E>> indexedFilters(final Query<E> query, final Tier tier) {
        List<Query.Filter<E>> alternatives = null;
        List<Query.Filter<E>> clause = null;

        for (final Query.Filter<E> filter : query.getFilters()) {
            if (filter.alternative()) {
                if (clause == null) {
                    return null;
                }

                if (alternatives == null) {
                    alternatives = new ArrayList<>();
                }

                alternatives.addAll(clause);

                clause = null;
            }

            if (clause != null) {
                continue;
            }

            if (filter.group() != null) {
                clause = this.indexedFilters(filter.group(), tier);
                continue;
            }

            if (filter.condition().getFieldType() != null || filter.condition().getOperator() != Operator.EQUAL) {
                continue;
            }

            final Class<?> type = filter.property().getStoredType();

            if ((QUERY_INDEX_TYPES.contains(type) || type.isEnum()) && this.indexRegistry.contains(tier, filter.property())) {
                clause = List.of(filter);
            }
        }

        if (alternatives == null || clause == null) {
            return clause;
        }

        alternatives.addAll(clause);

        return alternatives;
    }

    private Set<UUID> indexedCandidates(final List<Query.Filter<E>> filters, final Tier tier) {
        if (filters.size() == 1) {
            final Query.Filter<E> filter = filters.getFirst();

            return this.indexRegistry.find(tier, filter.property(), filter.condition().getOperands().getFirst());
        }

        final Set<UUID> ids = new HashSet<>();

        for (final Query.Filter<E> filter : filters) {
            ids.addAll(this.indexRegistry.find(tier, filter.property(), filter.condition().getOperands().getFirst()));
        }

        return ids;
    }

    private List<E> findCacheQuery(final Query<E> query, final boolean local, final boolean redis) {
        final int limit = query.getLimit();

        final List<Query.Filter<E>> indexes = redis && !local ? this.indexedFilters(query, Tier.REDIS) : null;

        final boolean orderedIndex = indexes != null && limit > 0 && query.getOrders().isEmpty();

        final Set<UUID> seen = redis && indexes == null ? new HashSet<>() : Collections.emptySet();

        final Stream<E> remote = redis ? this.redisCandidates(indexes, orderedIndex ? limit : 0) : Stream.empty();

        final Stream<E> nearby = local ? this.localCandidates(query, redis) : Stream.empty();

        final Stream<E> uniqueRemote = redis && indexes == null ? remote.filter(entity -> seen.add(entity.getId())) : remote;

        final Stream<E> uniqueNearby = redis ? nearby.filter(entity -> !seen.contains(entity.getId())) : nearby;

        try (final Stream<E> matching = Stream.concat(uniqueRemote, uniqueNearby).filter(query::matches)) {
            if (orderedIndex) {
                return matching.limit(limit).toList();
            }

            final Comparator<E> order = query.comparator();

            final Function<E, E> detach = local ? entity -> seen.contains(entity.getId()) ? entity : this.propertyRegistry.copy(entity) : Function.identity();

            if (limit == 0) {
                return matching.sorted(order).map(detach).toList();
            }

            if (limit == 1) {
                return matching.min(order).map(detach).map(List::of).orElseGet(Collections::emptyList);
            }

            final PriorityQueue<E> selected = new PriorityQueue<>(Math.min(limit, 128), order.reversed());

            matching.forEach(entity -> {
                if (selected.size() < limit) {
                    selected.add(entity);
                } else if (order.compare(entity, selected.element()) < 0) {
                    selected.remove();
                    selected.add(entity);
                }
            });

            return selected.stream().sorted(order).map(detach).toList();
        }
    }

    private Stream<E> localCandidates(final Query<E> query, final boolean merge) {
        final Storage<UUID, E> storage = this.storages.get(Tier.LOCAL);

        final List<Query.Filter<E>> indexes = merge ? null : this.indexedFilters(query, Tier.LOCAL);

        final Stream<E> candidates = indexes == null ? storage.stream() : this.indexedCandidates(indexes, Tier.LOCAL).stream().flatMap(id -> storage.get(id).stream());

        if (this.authoritativeTier == Tier.LOCAL) {
            return candidates;
        }

        return candidates.filter(entity -> {
            synchronized (storage) {
                final UUID id = entity.getId();

                return this.canCacheLocal(id) && !this.isLocalExpired(id) && storage.get(id).orElse(null) == entity;
            }
        });
    }

    private Stream<E> redisCandidates(final List<Query.Filter<E>> indexes, final int orderedLimit) {
        final Storage<UUID, E> storage = this.storages.get(Tier.REDIS);

        if (indexes == null) {
            return storage.stream();
        }

        final Set<UUID> candidates = this.indexedCandidates(indexes, Tier.REDIS);

        final List<UUID> ids = orderedLimit == 0 ? List.copyOf(candidates) : candidates.stream().sorted(Comparator.comparing(UUID::toString)).toList();

        final int batchSize = orderedLimit == 0 ? 128 : Math.min(orderedLimit, 128);

        return IntStream.iterate(0, start -> start < ids.size(), start -> start + Math.min(batchSize, ids.size() - start)).boxed().flatMap(start -> {
            final List<UUID> batch = ids.subList(start, start + Math.min(batchSize, ids.size() - start));

            final Map<UUID, E> entries = this.expiringRedis == null ? storage.getAll(batch) : this.expiringRedis.getAllUnexpired(batch);

            return orderedLimit == 0 ? entries.values().stream() : batch.stream().map(entries::get).filter(Objects::nonNull);
        });
    }


    private List<E> readQueryResults(final Supplier<List<E>> load, final Set<Tier> tiers, final Tier source, final Function<E, E> copyEntity) {
        final boolean bulk = this.coherenceChannel != null && this.pinSnapshotRegistry != null;

        if (bulk) {
            this.coherenceChannel.beginBulk();
        }

        final PinSnapshotRegistry.BulkRead read = this.pinSnapshotRegistry != null ? this.pinSnapshotRegistry.beginBulk() : null;

        Collection<UUID> interests = Set.of();

        try {
            final List<E> results = load.get();

            if (source == Tier.POSTGRES && this.hasMemoryProperties && tiers.size() > 1) {
                this.mergeBulkMemory(results, tiers);
            }

            if (bulk) {
                final List<UUID> ids = results.stream().map(Entity::getId).distinct().toList();

                this.coherenceChannel.retain(ids);

                interests = ids;
            }

            final List<E> entities = new ArrayList<>(results.size());

            for (final E entity : results) {
                final E copy = copyEntity.apply(entity);

                if (read != null) {
                    this.pinSnapshotRegistry.remember(copy, read);
                }

                entities.add(copy);
            }

            return List.copyOf(entities);
        } finally {
            try {
                if (read != null) {
                    this.pinSnapshotRegistry.endBulk(read);
                }

                this.releaseInterest(interests);
            } finally {
                if (bulk) {
                    this.coherenceChannel.endBulk();
                }
            }
        }
    }

    private record Lookup(UUID id, Set<Tier> tiers) {
    }

    private record LookupResult<E extends Entity>(Optional<E> entity, PinSnapshotRegistry.Read read) {
    }

    private record MutationSnapshot<E extends Entity>(E entity, long revision, boolean recheckRedisMemory) {
    }

    private record PreparedUpdate<E extends Entity>(MutationSnapshot<E> snapshot, E updated) {
    }

    private static final class DuplicateEntityException extends IllegalStateException {

        private DuplicateEntityException(final UUID id) {
            super("Entity %s already exists".formatted(id));
        }
    }
}