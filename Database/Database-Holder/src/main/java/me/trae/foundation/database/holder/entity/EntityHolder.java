package me.trae.foundation.database.holder.entity;

import lombok.AccessLevel;
import lombok.CustomLog;
import lombok.Getter;
import me.trae.foundation.database.api.declaration.DeclarationLoader;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.event.ChangeEvent;
import me.trae.foundation.database.api.exception.OwnershipException;
import me.trae.foundation.database.api.exception.SchemaException;
import me.trae.foundation.database.api.exception.VersionConflictException;
import me.trae.foundation.database.api.holder.Holder;
import me.trae.foundation.database.api.index.GroupedIndex;
import me.trae.foundation.database.api.index.UniqueIndex;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyRegistry;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.VersionedEntity;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.holder.context.HolderContext;
import me.trae.foundation.database.holder.context.HolderContextFactory;
import me.trae.foundation.database.holder.event.EventApplier;
import me.trae.foundation.database.holder.event.EventMailbox;
import me.trae.foundation.database.holder.refresh.HoldRefresher;
import me.trae.foundation.database.holder.write.BufferedCounters;
import me.trae.foundation.database.holder.write.EntityWriter;
import me.trae.foundation.database.index.GroupedIndexStore;
import me.trae.foundation.database.index.IndexUpdater;
import me.trae.foundation.database.index.UniqueIndexStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@CustomLog
@Getter
public abstract class EntityHolder<EntityType extends Entity, RepositoryType extends Repository<EntityType>> implements Holder<EntityType> {

    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5L);

    private static final int RELOAD_ATTEMPTS = 3;
    private static final int EVENT_WORKERS = 4;
    private static final int CHANNELS = 64;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "Database-Refetch");

        thread.setDaemon(true);

        return thread;
    });

    private final AtomicInteger workers = new AtomicInteger();

    private final ExecutorService events = Executors.newFixedThreadPool(EVENT_WORKERS, runnable -> {
        final Thread thread = new Thread(runnable, "Database-Events-" + this.workers.getAndIncrement());

        thread.setDaemon(true);

        return thread;
    });

    private final ConcurrentLinkedQueue<UUID> evictions = new ConcurrentLinkedQueue<>();
    private final Set<UUID> subscriptions = ConcurrentHashMap.newKeySet();
    private final List<Object> channelList = Stream.generate(Object::new).limit(CHANNELS).collect(Collectors.toCollection(ArrayList::new));

    private final Class<EntityType> entityType;
    private final RepositoryType repository;
    private final HolderContext<EntityType> context;
    private final List<Property<?, ?>> properties;
    private final IndexUpdater updater;
    private final EntityWriter<EntityType> writer;
    private final EventApplier<EntityType> applier;
    private final EventMailbox mailbox;
    private final HoldRefresher<EntityType> refresher;

    @Getter(AccessLevel.NONE)
    private final BufferedCounters<EntityType> bufferedCounters;

    private volatile boolean owned, claimed, interrupted;

    protected EntityHolder(final Class<EntityType> entityType, final RepositoryType repository, final HolderContextFactory contextFactory, final Set<Tier> tiers, final Duration counterInterval, final int counterLimit, final Class<?>... declarations) {
        DeclarationLoader.load(declarations);

        this.entityType = entityType;
        this.repository = repository;
        this.context = counterInterval == null ? contextFactory.create(repository, tiers) : contextFactory.createBuffered(repository, tiers);
        this.properties = PropertyRegistry.getProperties(entityType);
        this.updater = new IndexUpdater(this.context.getIndexStores());
        this.writer = new EntityWriter<>(
                this.context.getTable(),
                this.context.getTenant(),
                this.properties,
                this.context.getAuthority(),
                this.context.getPersistence(),
                this::refetch,
                this.context.getGate(),
                this.context.isPostgresFirst() ? this.context.getTiers().contains(Tier.LOCAL) : tiers.contains(Tier.LOCAL),
                this::holds,
                id -> this.local(id).orElse(null)
        );
        this.applier = new EventApplier<>(
                this.properties,
                this.context.getStorageMap().get(Tier.LOCAL),
                this.writer,
                this.updater,
                this.context.getDecoder(),
                this::refetch,
                this::release
        );
        this.mailbox = new EventMailbox(this.events, this::apply, this.context.isPostgresFirst());
        this.refresher = new HoldRefresher<>(this::getHeld, this::refreshAll, this.context.getRefreshInterval());
        this.bufferedCounters = counterInterval == null ? null : new BufferedCounters<>(
                repository,
                this.writer,
                this.context.getStorageMap().get(Tier.LOCAL),
                counterInterval,
                counterLimit
        );

        Optional.ofNullable(this.context.getStorageMap().get(Tier.LOCAL)).ifPresent(storage -> storage.onEviction(this.evictions::add));

        contextFactory.register(this);
    }

    protected EntityHolder(final Class<EntityType> entityType, final RepositoryType repository, final HolderContextFactory contextFactory, final Set<Tier> tiers, final Class<?>... declarations) {
        this(entityType, repository, contextFactory, tiers, null, 0, declarations);
    }

    @Override
    public Optional<EntityType> get(final UUID id, final Set<Tier> tiers) {
        return this.context.getLookup().find(id, tiers);
    }

    @Override
    public Optional<EntityType> get(final UUID id) {
        return this.context.getLookup().find(id);
    }

    @Override
    public List<EntityType> getAll(final Collection<UUID> ids) {
        return this.collect(ids);
    }

    @Override
    public <Value> Optional<EntityType> getByProperty(final Property<EntityType, Value> property, final Value value) {
        final UniqueIndexStore store = this.context.getIndexStores().byProperty(property);

        if (store == null) {
            final Optional<EntityType> scanned = this.scan(property, value);

            return scanned.isEmpty() ? this.query(property, value) : scanned;
        }

        final Optional<EntityType> indexed = this.byStore(store, value);

        return indexed.isEmpty() ? this.query(property, value) : indexed;
    }

    @Override
    public <Value> Optional<EntityType> getByIndex(final UniqueIndex<EntityType, Value> index, final Value key) {
        final UniqueIndexStore store = this.context.getIndexStores().unique(index);

        return store == null ? Optional.empty() : this.byStore(store, key);
    }

    @Override
    public <Value> List<EntityType> getAllByIndex(final GroupedIndex<EntityType, Value> index, final Value key) {
        final GroupedIndexStore store = this.context.getIndexStores().grouped(index);

        if (store == null) {
            return new ArrayList<>();
        }

        final Set<UUID> members = store.members(key);

        final List<EntityType> entities = new ArrayList<>(members.size());

        members.forEach(id -> this.member(id, entities));

        return entities;
    }

    @Override
    public List<EntityType> getHeld() {
        final List<EntityType> entities = Optional.ofNullable(this.context.getStorageMap().get(Tier.LOCAL)).map(storage -> new ArrayList<EntityType>(storage.values())).orElseGet(ArrayList::new);

        this.drain();

        return entities;
    }

    @Override
    public void holdAll() {
        if (!this.context.getTiers().contains(Tier.POSTGRES)) {
            return;
        }

        this.claim();

        final List<EntityType> entities = this.repository.find(Query.all());

        final List<UUID> keys = entities.stream().map(Entity::getId).collect(Collectors.toCollection(ArrayList::new));

        final Map<UUID, VersionedEntity<EntityType>> snapshots = this.context.getSnapshots().apply(keys);

        final List<EntityType> held = new ArrayList<>();

        entities.forEach(entity -> this.store(snapshots.get(entity.getId()), entity, held));

        this.updater.index(held);

        this.drain();

        this.reconcile(keys);

        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Held {} of {} entities on {}", held.size(), entities.size(), this.context.getTable());
        }
    }

    @Override
    public void hold(final UUID id) {
        if (!this.context.isPostgresFirst() && this.bufferedCounters == null) {
            this.loadHold(id);
            return;
        }

        final Lock lock = this.writer.lock(id).writeLock();
        lock.lock();

        try {
            if (this.bufferedCounters == null || !this.holds(id)) {
                this.loadHold(id);
            }
        } finally {
            lock.unlock();
        }
    }

    private void loadHold(final UUID id) {
        if (this.context.isPostgresFirst()) {
            this.context.getSnapshot().apply(id).ifPresent(snapshot -> this.take(snapshot.getEntity(), snapshot.getVersion()));
            return;
        }

        this.context.getSnapshot().apply(id).ifPresentOrElse(snapshot -> this.take(snapshot.getEntity(), snapshot.getVersion()), () -> this.get(id).ifPresent(this::take));
    }

    @Override
    public void release(final UUID id) {
        this.release(id, null);
    }

    private void release(final UUID id, final Long tracked) {
        this.context.getGate().enter();

        try {
            synchronized (this.writer.state(id)) {
                if (tracked != null && this.writer.getVersion(id) != tracked) {
                    return;
                }

                if (!this.context.isPostgresFirst()) {
                    this.updater.unindex(id);
                }

                Optional.ofNullable(this.context.getStorageMap().get(Tier.LOCAL)).ifPresent(storage -> storage.remove(id));

                this.subscriptions.remove(id);

                if (this.bufferedCounters != null && this.writer.isDeleted(id)) {
                    this.bufferedCounters.discard(id);
                }

                if (this.context.isPostgresFirst()) {
                    this.writer.untrack(id);

                    try {
                        this.updater.unindex(id);
                    } catch (final RuntimeException exception) {
                        LOGGER.warn("Could not remove index entries for {}, {}", id, exception.getMessage());
                    }
                } else {
                    this.writer.clearVersion(id);
                }
            }

            this.reconcile(id);

            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Released {}, held count {}", id, Optional.ofNullable(this.context.getStorageMap().get(Tier.LOCAL)).map(storage -> storage.values().size()).orElse(0));
            }
        } finally {
            this.context.getGate().exit();
        }
    }

    @Override
    public boolean holds(final UUID id) {
        return Optional.ofNullable(this.context.getStorageMap().get(Tier.LOCAL)).map(storage -> storage.contains(id)).orElse(false);
    }

    @Override
    public void save(final EntityType entity) {
        this.authorize();

        this.context.getGate().enter();

        try {
            this.writer.save(entity);

            this.afterWrite(entity.getId(), () -> this.updater.index(entity));
        } finally {
            this.context.getGate().exit();
        }
    }

    @Override
    public <Value> void set(final EntityType entity, final Property<EntityType, Value> property, final Value value) {
        this.requirePersistent(property);
        this.authorize();

        this.context.getGate().enter();

        try {
            this.writer.set(entity, property, value, this.context.isPostgresFirst());

            this.afterWrite(entity.getId(), () -> this.updater.index(entity, property));
        } catch (final VersionConflictException exception) {
            if (this.context.isPostgresFirst() && this.holds(entity.getId())) {
                this.refetch(entity.getId());
            }

            throw exception;
        } finally {
            this.context.getGate().exit();
        }
    }

    @Override
    public long increment(final EntityType entity, final Property<EntityType, Long> property, final long delta) {
        this.requirePersistent(property);
        this.authorize();

        this.context.getGate().enter();

        try {
            final long value = this.writer.increment(entity, property, delta);

            this.afterWrite(entity.getId(), () -> this.updater.index(entity, property));

            return value;
        } finally {
            this.context.getGate().exit();
        }
    }

    @Override
    public long decrement(final EntityType entity, final Property<EntityType, Long> property, final long delta) {
        return this.increment(entity, property, -delta);
    }

    @Override
    public boolean incrementBuffered(final UUID id, final Property<EntityType, Long> property, final long delta) {
        if (this.bufferedCounters == null) {
            return Holder.super.incrementBuffered(id, property, delta);
        }

        this.context.getGate().enter();

        try {
            return this.bufferedCounters.add(id, property, delta);
        } finally {
            this.context.getGate().exit();
        }
    }

    public boolean hasBufferedCounters() {
        return this.bufferedCounters != null;
    }

    @Override
    public boolean decrementIfAtLeast(final EntityType entity, final Property<EntityType, Long> property, final long delta, final long floor) {
        this.requirePersistent(property);
        this.authorize();

        this.context.getGate().enter();

        try {
            final boolean decremented = this.writer.decrementIfAtLeast(entity, property, delta, floor);

            if (decremented) {
                this.afterWrite(entity.getId(), () -> this.updater.index(entity, property));
            }

            return decremented;
        } finally {
            this.context.getGate().exit();
        }
    }

    @Override
    public void delete(final EntityType entity) {
        this.authorize();

        this.context.getGate().enter();

        try {
            this.writer.delete(entity);

            this.afterWrite(entity.getId(), () -> this.release(entity.getId()));
        } finally {
            this.context.getGate().exit();
        }
    }

    @Override
    public void reindex(final EntityType entity) {
        this.context.getGate().enter();

        try {
            this.updater.index(entity);
        } finally {
            this.context.getGate().exit();
        }
    }

    public void start() {
        this.refresher.start();

        if (this.bufferedCounters != null) {
            this.bufferedCounters.start();
        }
    }

    public void close() {
        this.refresher.stop();

        if (this.bufferedCounters != null) {
            this.bufferedCounters.stop();
        }

        this.events.shutdown();
        this.executor.shutdown();

        final long deadline = System.nanoTime() + CLOSE_TIMEOUT.toNanos();
        this.settle(this.events, deadline);
        this.settle(this.executor, deadline);
    }

    private void requirePersistent(final Property<?, ?> property) {
        if (this.context.isPostgresFirst() && !property.isPersistent()) {
            throw new SchemaException("PostgreSQL-first writes require a persistent property, %s is memory-only".formatted(property.getColumn()));
        }
    }

    private void afterWrite(final UUID id, final Runnable localUpdate) {
        if (!this.context.isPostgresFirst()) {
            localUpdate.run();
            return;
        }

        try {
            localUpdate.run();
        } catch (final RuntimeException exception) {
            LOGGER.error("Could not finish local synchronization after committing {}", id, exception);
            this.refetch(id);
        }

        this.context.getReplication().accept(id);
    }

    private List<EntityType> collect(final Collection<UUID> ids) {
        final List<EntityType> entityList = new ArrayList<>(ids.size());
        final List<UUID> missingIdList = new ArrayList<>();
        final Storage<UUID, EntityType> storage = this.context.getStorageMap().get(Tier.LOCAL);

        for (final UUID id : ids) {
            final EntityType entity = storage == null ? null : storage.get(id).orElse(null);
            if (entity == null) {
                missingIdList.add(id);
            } else {
                entityList.add(entity);
            }
        }

        if (missingIdList.isEmpty()) {
            return entityList;
        }

        final Map<UUID, VersionedEntity<EntityType>> snapshotMap = this.context.getSnapshots().apply(missingIdList);
        for (final UUID id : missingIdList) {
            final VersionedEntity<EntityType> snapshot = snapshotMap.get(id);
            if (snapshot == null) {
                this.get(id).ifPresent(entityList::add);
            } else {
                entityList.add(snapshot.getEntity());
            }
        }

        return entityList;
    }

    private void member(final UUID id, final List<EntityType> entities) {
        final EntityType held = this.local(id).orElse(null);

        if (held != null) {
            entities.add(held);
            return;
        }

        this.get(id).ifPresent(entities::add);
    }

    private Optional<EntityType> local(final UUID id) {
        return Optional.ofNullable(this.context.getStorageMap().get(Tier.LOCAL)).flatMap(storage -> storage.get(id));
    }

    private void take(final EntityType entity, final long version) {
        final boolean stored = this.store(entity, version);

        this.reconcile(entity.getId());

        if (!stored) {
            return;
        }

        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Held {} at version {}", entity.getId(), version);
        }
    }

    private void take(final EntityType entity) {
        this.take(entity, this.context.getVersion().applyAsLong(entity.getId()));
    }

    private boolean store(final EntityType entity, final long version, final boolean index) {
        try {
            synchronized (this.writer.state(entity.getId())) {
                if (this.bufferedCounters != null && this.holds(entity.getId())) {
                    return false;
                }

                if (this.context.isPostgresFirst() && !this.holds(entity.getId())) {
                    this.writer.setVersion(entity.getId(), version);
                } else if (!this.writer.install(entity.getId(), version)) {
                    return false;
                }

                final Storage<UUID, EntityType> storage = this.context.getStorageMap().get(Tier.LOCAL);

                if (storage != null) {
                    if (this.bufferedCounters != null) {
                        this.bufferedCounters.overlay(entity);
                    }

                    storage.put(entity.getId(), entity);

                    if (!storage.contains(entity.getId())) {
                        return false;
                    }

                    this.subscriptions.add(entity.getId());
                }

                if (index) {
                    this.updater.index(entity);
                }

                return true;
            }
        } finally {
            this.drain();
        }
    }

    private boolean store(final EntityType entity, final long version) {
        return this.store(entity, version, true);
    }

    private void store(final VersionedEntity<EntityType> snapshot, final EntityType entity, final List<EntityType> held) {
        if (snapshot == null) {
            if (!this.context.isPostgresFirst() && this.store(entity, 0L, false)) {
                held.add(entity);
            }
            return;
        }

        if (this.store(snapshot.getEntity(), snapshot.getVersion(), false)) {
            held.add(snapshot.getEntity());
        }
    }

    private void dispatch(final ChangeEvent event) {
        if (this.mailbox.accept(event)) {
            return;
        }

        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Dropped an event for {} on {}, the holder is closed", event.getKey().getId(), this.context.getTable());
        }
    }

    private void apply(final ChangeEvent event) {
        try {
            if (this.context.isPostgresFirst()) {
                this.reloadCommitted(event.getKey().getId());
            } else if (this.bufferedCounters != null && event.getKind() != WriteKind.DELETE
                    && event.getChanges().stream().anyMatch(change -> change.getType() != ChangeType.INCREMENT)) {
                this.reload(event.getKey().getId());
            } else {
                this.applier.apply(event);
            }
        } catch (final RuntimeException exception) {
            if (LOGGER.isErrorEnabled()) {
                LOGGER.error("Failed to apply event for {}", event.getKey().getId(), exception);
            }
        }
    }

    private void refetch(final UUID id) {
        try {
            this.executor.execute(() -> this.attempt(id));
        } catch (final RejectedExecutionException exception) {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Dropped a refetch of {} on {}, the holder is closed", id, this.context.getTable());
            }
        }
    }

    private void attempt(final UUID id) {
        try {
            this.reload(id);
        } catch (final RuntimeException exception) {
            if (LOGGER.isErrorEnabled()) {
                LOGGER.error("Failed to refetch {}", id, exception);
            }

            throw exception;
        }
    }

    private void settle(final ExecutorService service, final long deadline) {
        while (!service.isTerminated()) {
            final long remaining = deadline - System.nanoTime();
            if (remaining <= 0L) {
                final int cancelled = service.shutdownNow().size();
                LOGGER.warn("Stopped waiting for {} holder worker after {} seconds, cancelled {} queued tasks", this.context.getTable(), CLOSE_TIMEOUT.toSeconds(), cancelled);
                return;
            }

            try {
                service.awaitTermination(remaining, TimeUnit.NANOSECONDS);
            } catch (final InterruptedException exception) {
                this.interrupted = true;
            }
        }
    }

    private void reload(final UUID id) {
        if (this.context.isPostgresFirst()) {
            this.reloadCommitted(id);
            return;
        }

        if (this.bufferedCounters == null) {
            this.reloadRedis(id);
            return;
        }

        final Lock lock = this.writer.lock(id).writeLock();
        lock.lock();

        try {
            this.reloadRedis(id);
        } finally {
            lock.unlock();
        }
    }

    private void reloadRedis(final UUID id) {
        for (final int ignored : IntStream.range(0, RELOAD_ATTEMPTS).toArray()) {
            if (!this.holds(id)) {
                return;
            }

            final long tracked = this.writer.getVersion(id);

            final VersionedEntity<EntityType> snapshot = this.context.getSnapshot().apply(id).orElse(null);

            final boolean installed = snapshot == null ? this.recover(id, tracked) : this.install(id, snapshot, tracked);

            if (installed) {
                return;
            }
        }

        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Gave up reloading {} after {} attempts, tracking kept moving", id, RELOAD_ATTEMPTS);
        }
    }

    private void reloadCommitted(final UUID id) {
        if (!this.holds(id)) {
            return;
        }

        final Lock lock = this.writer.lock(id).writeLock();
        lock.lock();

        try {
            final VersionedEntity<EntityType> snapshot = this.context.getSnapshot().apply(id).orElse(null);
            if (snapshot == null) {
                this.release(id);
                return;
            }

            synchronized (this.writer.state(id)) {
                this.local(id).ifPresent(entity -> {
                    this.writer.refresh(entity, snapshot);
                    this.updater.index(entity);
                });
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean recover(final UUID id, final long tracked) {
        if (!this.context.getTiers().contains(Tier.REDIS)) {
            return this.fallback(id).map(snapshot -> this.install(id, snapshot, tracked)).orElse(true);
        }

        if (tracked >= 0L || this.bufferedCounters != null && tracked == BufferedCounters.UNKNOWN_VERSION) {
            final Optional<VersionedEntity<EntityType>> snapshot = this.context.getRecovery().apply(id, Math.max(tracked, 0L));
            if (snapshot.isPresent()) {
                return this.install(id, snapshot.get(), tracked);
            }
        }

        this.release(id, tracked);

        return true;
    }

    private Optional<VersionedEntity<EntityType>> fallback(final UUID id) {
        return this.repository.findById(id)
                .map(entity -> new VersionedEntity<>(entity, this.context.getVersion().applyAsLong(id)));
    }

    private boolean install(final UUID id, final VersionedEntity<EntityType> snapshot, final long tracked) {
        final Storage<UUID, EntityType> storage = this.context.getStorageMap().get(Tier.LOCAL);

        try {
            synchronized (this.writer.state(id)) {
                if (storage != null && !storage.contains(id)) {
                    return true;
                }

                if (!this.writer.adopt(id, snapshot.getVersion(), tracked)) {
                    return false;
                }

                if (this.bufferedCounters != null) {
                    this.bufferedCounters.overlay(snapshot.getEntity());
                    this.writer.setVersion(id, snapshot.getVersion());
                    this.local(id).ifPresent(entity -> {
                        this.writer.refresh(entity, snapshot);
                        this.updater.index(entity);
                    });

                    return true;
                }

                if (storage != null) {
                    storage.put(id, snapshot.getEntity());
                }

                this.updater.index(snapshot.getEntity());

                return true;
            }
        } finally {
            this.drain();
        }
    }

    private Optional<EntityType> byStore(final UniqueIndexStore store, final Object key) {
        final UUID id = store.lookup(key);

        return id == null ? Optional.empty() : this.get(id);
    }

    private void refreshAll(final List<EntityType> entities) {
        if (this.context.isPostgresFirst()) {
            this.refreshCommitted(entities);
            this.context.getRefresher().accept(entities.stream().filter(entity -> this.holds(entity.getId())).toList());
            this.drain();
            this.revalidate();
            return;
        }

        this.context.getRefresher().accept(entities);

        this.sweep(entities);

        this.drain();

        this.revalidate();
    }

    private void refreshCommitted(final List<EntityType> entities) {
        final List<UUID> idList = entities.stream().map(Entity::getId).toList();
        final Map<UUID, VersionedEntity<EntityType>> snapshotMap = this.context.getSnapshots().apply(idList);

        entities.forEach(entity -> {
            final VersionedEntity<EntityType> snapshot = snapshotMap.get(entity.getId());
            if (snapshot == null || !this.writer.matches(entity, snapshot)) {
                this.reloadCommitted(entity.getId());
            }
        });
    }

    private void revalidate() {
        if (!this.exclusive()) {
            return;
        }

        this.repository.verify();

        this.owned = this.repository.claim(this.context.getTenant());

        this.claimed = true;

        if (this.owned) {
            return;
        }

        if (LOGGER.isErrorEnabled()) {
            LOGGER.error("Lost exclusive ownership of {} on tenant {}, refusing writes until it is regained", this.context.getTable(), this.context.getTenant());
        }
    }

    private void claim() {
        if (!this.exclusive()) {
            return;
        }

        this.owned = this.repository.claim(this.context.getTenant());

        this.claimed = true;

        if (this.owned) {
            return;
        }

        throw new OwnershipException("Another instance already holds %s on tenant %s. A holder without a Redis tier can only be held by one instance at a time".formatted(this.context.getTable(), this.context.getTenant()));
    }

    private void authorize() {
        if (!this.exclusive()) {
            return;
        }

        if (!this.claimed) {
            this.claim();
        }

        if (this.owned) {
            return;
        }

        throw new OwnershipException("Lost exclusive ownership of %s on tenant %s, another instance holds it".formatted(this.context.getTable(), this.context.getTenant()));
    }

    private void drain() {
        UUID id = this.evictions.poll();

        while (id != null) {
            this.evicted(id);

            id = this.evictions.poll();
        }
    }

    private void evicted(final UUID id) {
        this.context.getGate().enter();

        try {
            synchronized (this.writer.state(id)) {
                if (this.holds(id)) {
                    return;
                }

                this.subscriptions.remove(id);

                this.writer.clearVersion(id);
            }
        } finally {
            this.context.getGate().exit();
        }

        this.reconcile(id);
    }

    private void reconcile(final Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return;
        }

        if (ids.size() == 1) {
            this.reconcile(ids.iterator().next());
            return;
        }

        final LinkedHashMap<Object, List<UUID>> groupMap = new LinkedHashMap<>();

        ids.forEach(id -> groupMap.computeIfAbsent(this.channel(id), _ -> new ArrayList<>()).add(id));

        groupMap.forEach(this::reconcile);
    }

    private void reconcile(final UUID id) {
        synchronized (this.channel(id)) {
            if (this.subscriptions.contains(id)) {
                this.context.getSubscriber().accept(List.of(id), this::dispatch);
                return;
            }

            this.context.getUnsubscriber().accept(id);
        }
    }

    private void reconcile(final Object monitor, final List<UUID> ids) {
        synchronized (monitor) {
            final List<UUID> wanted = ids.stream().filter(this.subscriptions::contains).collect(Collectors.toCollection(ArrayList::new));

            if (!wanted.isEmpty()) {
                this.context.getSubscriber().accept(wanted, this::dispatch);
            }

            ids.stream().filter(id -> !this.subscriptions.contains(id)).forEach(this.context.getUnsubscriber());
        }
    }

    private Object channel(final UUID id) {
        return this.channelList.get(Math.floorMod(id.hashCode(), CHANNELS));
    }

    private boolean exclusive() {
        if (this.context.getTenant() == null) {
            return false;
        }

        return !this.context.getTiers().contains(Tier.REDIS);
    }

    private void sweep(final List<EntityType> entities) {
        if (!this.context.getTiers().contains(Tier.REDIS)) {
            return;
        }

        final List<UUID> ids = entities.stream().map(Entity::getId).collect(Collectors.toCollection(ArrayList::new));

        this.context.getVersions().apply(ids).forEach(this::diverged);
    }

    private void diverged(final UUID id, final long version) {
        if (version == this.writer.getVersion(id)) {
            return;
        }

        this.refetch(id);
    }

    private <Value> Optional<EntityType> scan(final Property<EntityType, Value> property, final Value value) {
        return Optional.ofNullable(this.context.getStorageMap().get(Tier.LOCAL))
                .flatMap(storage -> storage.values().stream()
                        .filter(entity -> Objects.equals(property.get(entity), value))
                        .findFirst());
    }

    private <Value> Optional<EntityType> query(final Property<EntityType, Value> property, final Value value) {
        if (!this.context.getTiers().contains(Tier.POSTGRES)) {
            return Optional.empty();
        }

        final Optional<EntityType> entity = this.repository.find(Query.where(property, value)).stream().findFirst();

        entity.ifPresent(this.updater::index);

        return entity;
    }
}
