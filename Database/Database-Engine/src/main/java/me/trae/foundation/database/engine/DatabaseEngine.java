package me.trae.foundation.database.engine;

import lombok.CustomLog;
import lombok.Getter;
import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.holder.Holder;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.registry.StorageRegistry;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@CustomLog
public final class DatabaseEngine implements Database {

    private static final long BUFFER_FLUSH_INTERVAL = 1_000L;

    private final ScheduledExecutorService bufferedMutationScheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("database-buffer").factory());

    private final ConcurrentHashMap<Class<? extends Entity>, Holder<?>> holderMap = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Class<? extends Entity>> namespaceMap = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<Runnable, BufferedLifecycle> bufferedMutationMap = new ConcurrentHashMap<>();

    private final StorageRegistry storageRegistry;

    @Getter
    private final String tenant;

    public DatabaseEngine(final ClassLoader classLoader, final String tenant) {
        this.storageRegistry = new StorageRegistry(classLoader);
        this.tenant = tenant;

        this.bufferedMutationScheduler.scheduleWithFixedDelay(this::flushBufferedMutations, BUFFER_FLUSH_INTERVAL, BUFFER_FLUSH_INTERVAL, TimeUnit.MILLISECONDS);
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
        this.requireOpen();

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

    @Override
    public synchronized void registerBufferedMutation(final Runnable flush, final BooleanSupplier pending, final Runnable close) {
        this.requireOpen();

        this.bufferedMutationMap.put(flush, new BufferedLifecycle(pending, close));
    }

    @Override
    public synchronized void requireOpen() {
        if (this.bufferedMutationScheduler.isShutdown()) {
            throw new IllegalStateException("Database is closed");
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            this.bufferedMutationScheduler.shutdown();

            this.bufferedMutationMap.values().forEach(lifecycle -> lifecycle.close().run());
        }

        try {
            if (!this.bufferedMutationScheduler.awaitTermination(30L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Buffered mutation scheduler did not terminate");
            }
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException("Buffered mutation shutdown interrupted", exception);
        }

        this.flushBufferedMutations();

        if (this.bufferedMutationMap.values().stream().anyMatch(lifecycle -> lifecycle.pending().getAsBoolean())) {
            throw new IllegalStateException("Unresolved buffered mutations");
        }

        this.bufferedMutationMap.clear();
    }

    public void flushBufferedMutations() {
        this.bufferedMutationMap.keySet().forEach(flush -> {
            try {
                flush.run();
            } catch (final RuntimeException exception) {
                Thread.currentThread().getUncaughtExceptionHandler().uncaughtException(Thread.currentThread(), exception);
            }
        });
    }

    private record BufferedLifecycle(BooleanSupplier pending, Runnable close) {
    }
}