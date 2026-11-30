package me.trae.foundation.database.holder.write;

import lombok.CustomLog;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.exception.SchemaException;
import me.trae.foundation.database.api.key.EntityKey;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

@CustomLog
public final class BufferedCounters<EntityType extends Entity> {

    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5L);

    public static final long UNKNOWN_VERSION = -2L;

    private static final int BATCH_SIZE = 256;

    private final ScheduledExecutorService executorService = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("Database-Buffered-Counters").factory()
    );

    private final ConcurrentHashMap<UUID, Map<Property<EntityType, Long>, Long>> pendingMap = new ConcurrentHashMap<>();

    private final Repository<EntityType> repository;
    private final EntityWriter<EntityType> writer;
    private final Storage<UUID, EntityType> storage;
    private final Duration interval;
    private final Semaphore capacity;

    public BufferedCounters(final Repository<EntityType> repository, final EntityWriter<EntityType> writer, final Storage<UUID, EntityType> storage, final Duration interval, final int limit) {
        if (interval.toMillis() < 1L || limit < 1) {
            throw new SchemaException("Buffered counters require a positive interval in milliseconds and pending entity limit");
        }

        this.repository = repository;
        this.writer = writer;
        this.storage = storage;
        this.interval = interval;
        this.capacity = new Semaphore(limit);
    }

    public boolean add(final UUID id, final Property<EntityType, Long> property, final long delta) {
        if (!property.isPersistent() || property.getConverter() != null || !this.writer.getProperties().contains(property)) {
            throw new SchemaException("Buffered increments require a registered, unconverted persistent counter");
        }

        synchronized (this.writer.state(id)) {
            final EntityType entity = this.storage.get(id).orElse(null);
            if (entity == null || this.writer.isDeleted(id)) {
                return false;
            }

            if (delta == 0L) {
                return true;
            }

            final Map<Property<EntityType, Long>, Long> deltaMap = this.pendingMap.get(id);
            final long pending = Math.addExact(deltaMap == null ? 0L : deltaMap.getOrDefault(property, 0L), delta);
            final Long value = property.get(entity);
            final long updated = Math.addExact(value == null ? 0L : value, delta);

            if (deltaMap != null) {
                property.set(entity, updated);

                if (pending == 0L) {
                    deltaMap.remove(property);
                    if (deltaMap.isEmpty()) {
                        this.take(id);
                    }
                } else {
                    deltaMap.put(property, pending);
                }

                return true;
            }

            if (!this.capacity.tryAcquire()) {
                return false;
            }

            try {
                property.set(entity, updated);

                final Map<Property<EntityType, Long>, Long> newDeltaMap = new LinkedHashMap<>();
                newDeltaMap.put(property, pending);
                this.pendingMap.put(id, newDeltaMap);

                return true;
            } catch (final RuntimeException | Error exception) {
                this.capacity.release();

                throw exception;
            }
        }
    }

    public void overlay(final EntityType entity) {
        final Map<Property<EntityType, Long>, Long> deltaMap = this.pendingMap.get(entity.getId());
        if (deltaMap == null) {
            return;
        }

        deltaMap.forEach((property, delta) -> {
            final Long value = property.get(entity);

            property.set(entity, Math.addExact(value == null ? 0L : value, delta));
        });
    }

    public void discard(final UUID id) {
        synchronized (this.writer.state(id)) {
            this.take(id);
        }
    }

    public void start() {
        this.executorService.scheduleWithFixedDelay(this::flush, this.interval.toMillis(), this.interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        if (this.executorService.isShutdown()) {
            return;
        }

        this.executorService.execute(this::flush);
        this.executorService.shutdown();

        try {
            if (!this.executorService.awaitTermination(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                this.executorService.shutdownNow();
            }
        } catch (final InterruptedException exception) {
            this.executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void flush() {
        final List<Write> writeList = new ArrayList<>(BATCH_SIZE);

        for (final UUID id : List.copyOf(this.pendingMap.keySet())) {
            try {
                final Write write = this.publish(id);
                if (write != null) {
                    writeList.add(write);
                }
            } catch (final RuntimeException exception) {
                LOGGER.warn("Could not publish buffered counters on {} for {}, {}", this.writer.getTable(), id, exception.getMessage());
                break;
            }

            if (writeList.size() == BATCH_SIZE && !this.persist(writeList)) {
                return;
            }
        }

        this.persist(writeList);
    }

    private boolean persist(final List<Write> writeList) {
        if (writeList.isEmpty()) {
            return true;
        }

        try {
            this.repository.applyCounterUpdates(writeList);
            writeList.clear();

            return true;
        } catch (final RuntimeException exception) {
            LOGGER.warn("Could not persist {} buffered counter writes on {}, {}", writeList.size(), this.writer.getTable(), exception.getMessage());

            return false;
        }
    }

    private Write publish(final UUID id) {
        final Lock lock = this.writer.lock(id).writeLock();
        lock.lock();

        try {
            final Map<Property<EntityType, Long>, Long> deltaMap;
            final long expected;

            synchronized (this.writer.state(id)) {
                deltaMap = this.take(id);
                expected = this.writer.getVersion(id);
            }

            if (deltaMap == null || this.writer.isDeleted(id)) {
                return null;
            }

            final List<Change> changeList = deltaMap.entrySet().stream()
                    .sorted(Comparator.comparing(entry -> entry.getKey().getColumn()))
                    .map(entry -> new Change(entry.getKey().getColumn(), ChangeType.INCREMENT, entry.getValue()))
                    .toList();

            final EntityKey key = new EntityKey(this.writer.getTable(), this.writer.getTenant(), id);
            final long version;

            try {
                version = this.writer.getAuthority()
                        .apply(new Write(key, WriteKind.UPDATE, changeList, Math.max(expected, 0L)))
                        .getVersion();
            } catch (final RuntimeException exception) {
                this.reconcile(id, 0L);

                throw exception;
            }

            this.reconcile(id, version);

            return version > 0L ? new Write(key, WriteKind.UPDATE, changeList, 0L) : null;
        } finally {
            lock.unlock();
        }
    }

    private void reconcile(final UUID id, final long version) {
        synchronized (this.writer.state(id)) {
            if (this.writer.isDeleted(id) || !this.storage.contains(id)) {
                return;
            }

            final long current = this.writer.getVersion(id);
            if (version > 0L && version == current + 1L) {
                this.writer.setVersion(id, version);
                return;
            }

            this.writer.setVersion(id, UNKNOWN_VERSION);
        }
    }

    private Map<Property<EntityType, Long>, Long> take(final UUID id) {
        final Map<Property<EntityType, Long>, Long> deltaMap = this.pendingMap.remove(id);
        if (deltaMap != null) {
            this.capacity.release();
        }

        return deltaMap;
    }
}
