package me.trae.foundation.database.batch;

import lombok.AccessLevel;
import lombok.CustomLog;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.exception.UncertainWriteException;
import me.trae.foundation.database.api.key.EntityKey;
import me.trae.foundation.database.api.write.BatchReceipt;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.batch.record.WriteRecord;
import me.trae.foundation.database.batch.state.BatchState;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.IntStream;

@CustomLog
@RequiredArgsConstructor
@Getter
public final class BatchScheduler {

    private static final Duration TERMINATION_TIMEOUT = Duration.ofSeconds(5);

    private static final int SCHEDULER_ATTEMPTS = 2;
    private static final int WORKER_ATTEMPTS = 15;
    private static final int WORKERS = 8;
    private static final int CHUNK = 256;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "Database-Batch");

        thread.setDaemon(true);

        return thread;
    });

    private final ExecutorService workers = Executors.newFixedThreadPool(WORKERS, runnable -> {
        final Thread thread = new Thread(runnable, "Database-Batch-Worker");

        thread.setDaemon(true);

        return thread;
    });

    private final ConcurrentHashMap<EntityKey, Boolean> inFlightMap = new ConcurrentHashMap<>();

    @Getter(AccessLevel.NONE)
    private final Set<EntityKey> uncertainKeySet = ConcurrentHashMap.newKeySet();

    @Getter(AccessLevel.NONE)
    private final Map<BatchState, List<Write>> claimMap = new HashMap<>();

    @Getter(AccessLevel.NONE)
    private final Object claimLock = new Object();

    private final ReentrantLock persistLock = new ReentrantLock();

    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean interrupted = new AtomicBoolean();
    private final AtomicBoolean abandoned = new AtomicBoolean();
    private final AtomicBoolean terminal = new AtomicBoolean();

    @Getter(AccessLevel.NONE)
    private final ConcurrentLinkedQueue<UUID> confirmedReceiptQueue = new ConcurrentLinkedQueue<>();

    private final BatchQueue queue;
    private final Consumer<List<Write>> writer;
    private final Duration interval;

    @Getter(AccessLevel.NONE)
    private final Consumer<List<UUID>> receiptRetirer;

    public BatchScheduler(final BatchQueue queue, final Consumer<List<Write>> writer, final Duration interval) {
        this(queue, writer, interval, _ -> {});
    }

    public void start() {
        this.executor.scheduleWithFixedDelay(this::flush, this.interval.toMillis(), this.interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    public void stop() {
        if (!this.stopped.compareAndSet(false, true)) {
            return;
        }

        this.close(this.executor, SCHEDULER_ATTEMPTS);

        this.queue.close(this::persist);

        this.close(this.workers, WORKER_ATTEMPTS);

        this.remainder();

        this.retireReceipts();
    }

    public void flush() {
        this.persistLock.lock();

        try {
            this.drain();

            this.retireReceipts();
        } finally {
            this.persistLock.unlock();
        }
    }

    public void persist(final Write write) {
        this.persistLock.lock();

        try {
            if (this.uncertainKeySet.contains(write.getKey())) {
                this.defer(write);

                throw new UncertainWriteException("An earlier write for %s needs reconciliation".formatted(write.getKey().getId()));
            }

            final List<Write> writes = List.of(write);

            try {
                final UUID receiptId = UUID.randomUUID();

                BatchReceipt.run(writes, receiptId, () -> this.writer.accept(writes));

                this.confirmedReceiptQueue.add(receiptId);
            } catch (final UncertainWriteException exception) {
                this.recordUncertain(writes, exception.getMessage());

                throw exception;
            }
        } finally {
            this.persistLock.unlock();
        }
    }

    public int claimedCount() {
        synchronized (this.claimLock) {
            return this.claimMap.values().stream().mapToInt(List::size).sum();
        }
    }

    private void close(final ExecutorService service, final int attempts) {
        service.shutdown();

        if (this.await(service)) {
            return;
        }

        this.abandoned.set(true);

        service.shutdownNow();

        for (final int attempt : IntStream.rangeClosed(1, attempts).toArray()) {
            if (this.await(service)) {
                return;
            }

            if (LOGGER.isWarnEnabled()) {
                LOGGER.warn("Waiting on {} queued and {} in-flight writes after {} seconds of shutdown", this.queue.size(), this.inFlightMap.size(), TERMINATION_TIMEOUT.toSeconds() * (attempt + 1L));
            }
        }

        if (LOGGER.isErrorEnabled()) {
            LOGGER.error("Gave up waiting on {} queued and {} in-flight writes after {} seconds, recording the queue below for replay", this.queue.size(), this.inFlightMap.size(), TERMINATION_TIMEOUT.toSeconds() * (attempts + 1L));
        }
    }

    private void remainder() {
        final Map<BatchState, List<Write>> uncertainMap = new LinkedHashMap<>();

        final List<Write> pending;

        synchronized (this.claimLock) {
            this.terminal.set(true);
            this.inFlightMap.clear();

            this.claimMap.forEach((state, writes) -> {
                if (state.fence()) {
                    writes.forEach(this.queue::requeue);
                } else if (!state.written()) {
                    uncertainMap.put(state, writes);
                }
            });

            this.claimMap.clear();
            pending = this.queue.drain();
        }

        uncertainMap.forEach((batchState, writes) -> this.recordUncertain(
                writes,
                "reconcile the database outcome before replaying receipt %s".formatted(batchState.getReceiptId())
        ));

        final Map<String, List<Write>> tableMap = new LinkedHashMap<>();

        final List<Write> deferred = new ArrayList<>();

        for (final Write write : pending) {
            if (this.uncertainKeySet.contains(write.getKey())) {
                deferred.add(write);
            } else {
                tableMap.computeIfAbsent(write.getKey().getTable(), _ -> new ArrayList<>()).add(write);
            }
        }

        this.record(deferred, "database-unflushed", "reconcile the earlier uncertain write for this entity before replaying");

        if (!this.workers.isTerminated()) {
            tableMap.values().forEach(writes -> this.record(writes, "database-unflushed", "the worker shutdown deadline elapsed"));
            return;
        }

        if (tableMap.isEmpty()) {
            return;
        }

        final LinkedHashMap<BatchState, List<Write>> sweepMap = new LinkedHashMap<>();
        tableMap.values().forEach(writes -> IntStream.iterate(0, start -> start < writes.size(), start -> start + CHUNK)
                .forEach(start -> sweepMap.put(new BatchState(), writes.subList(start, Math.min(start + CHUNK, writes.size())))));

        final AtomicBoolean expired = new AtomicBoolean();

        final ExecutorService sweepExecutor = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("Database-Batch-Shutdown").factory());

        sweepExecutor.submit(() -> sweepMap.forEach((batchState, writes) -> {
            synchronized (expired) {
                if (expired.get() || !batchState.begin()) {
                    return;
                }
            }

            this.sweep(batchState, writes);
        }));

        sweepExecutor.shutdown();

        if (!this.await(sweepExecutor)) {
            synchronized (expired) {
                expired.set(true);
            }

            sweepExecutor.shutdownNow();
        }

        sweepMap.forEach((batchState, writes) -> {
            synchronized (batchState) {
                if (batchState.fence()) {
                    this.record(writes, "database-unflushed", "the shutdown sweep did not start the write");
                } else if (!batchState.written()) {
                    batchState.complete();

                    this.recordUncertain(writes, "the shutdown sweep did not confirm receipt %s".formatted(batchState.getReceiptId()));
                }
            }
        });
    }

    private void record(final List<Write> writes, final String marker, final String outcome) {
        if (writes.isEmpty()) {
            return;
        }

        LOGGER.error("Could not confirm persistence of {} writes, {}", writes.size(), outcome);

        writes.forEach(write -> LOGGER.error("{} {}", marker, WriteRecord.line(write)));
    }

    private void recordUncertain(final List<Write> writes, final String outcome) {
        writes.forEach(write -> this.uncertainKeySet.add(write.getKey()));

        this.record(writes, "database-uncertain", outcome);
    }

    private void defer(final Write write) {
        this.record(List.of(write), "database-unflushed", "reconcile the earlier uncertain write for this entity before replaying");
    }

    private void sweep(final BatchState batchState, final List<Write> writes) {
        try {
            BatchReceipt.run(writes, batchState.getReceiptId(), () -> this.writer.accept(writes));
        } catch (final RuntimeException exception) {
            synchronized (batchState) {
                if (batchState.written()) {
                    return;
                }

                batchState.complete();

                if (exception instanceof UncertainWriteException) {
                    this.recordUncertain(writes, exception.getMessage());
                } else {
                    this.record(writes, "database-unflushed", exception.getMessage());
                }
            }

            return;
        }

        synchronized (batchState) {
            if (!batchState.written()) {
                batchState.complete();

                this.confirmedReceiptQueue.add(batchState.getReceiptId());
            }
        }
    }

    private void drain() {
        if (this.abandoned.get() || this.terminal.get() || this.queue.size() == 0) {
            return;
        }

        final List<Future<?>> futures = new ArrayList<>();
        final Map<String, List<EntityKey>> tableMap = new HashMap<>();

        for (final EntityKey key : this.queue.keys()) {
            if (this.inFlightMap.putIfAbsent(key, Boolean.TRUE) != null) {
                continue;
            }

            final List<EntityKey> chunk = tableMap.computeIfAbsent(key.getTable(), _ -> new ArrayList<>(CHUNK));

            chunk.add(key);

            if (chunk.size() == CHUNK) {
                this.submit(futures, chunk);

                tableMap.remove(key.getTable());
            }
        }

        tableMap.values().forEach(chunk -> this.submit(futures, chunk));

        for (final Future<?> future : futures) {
            if (!this.complete(future)) {
                return;
            }
        }
    }

    private void submit(final List<Future<?>> futures, final List<EntityKey> keys) {
        try {
            futures.add(this.workers.submit(() -> this.apply(keys)));
        } catch (final RejectedExecutionException exception) {
            keys.forEach(this.inFlightMap::remove);

            if (!this.stopped.get()) {
                throw exception;
            }
        }
    }

    private void apply(final List<EntityKey> keys) {
        try {
            final BatchState state = new BatchState();

            final List<Write> writes = this.claim(keys, state);

            if (writes.isEmpty() || !state.begin()) {
                return;
            }

            try {
                BatchReceipt.run(writes, state.getReceiptId(), () -> this.writer.accept(writes));
            } catch (final UncertainWriteException exception) {
                synchronized (this.claimLock) {
                    if (this.claimMap.remove(state) != null) {
                        this.recordUncertain(writes, exception.getMessage());
                    }
                }

                return;
            } catch (final RuntimeException exception) {
                this.retry(state, writes, exception);
                return;
            }

            synchronized (this.claimLock) {
                if (this.claimMap.remove(state) != null) {
                    state.complete();

                    this.confirmedReceiptQueue.add(state.getReceiptId());
                }
            }
        } finally {
            keys.forEach(this.inFlightMap::remove);
        }
    }

    private void retireReceipts() {
        if (this.confirmedReceiptQueue.isEmpty()) {
            return;
        }

        final List<UUID> receiptIdList = new ArrayList<>();

        while (true) {
            final UUID receiptId = this.confirmedReceiptQueue.poll();
            if (receiptId == null) {
                break;
            }

            receiptIdList.add(receiptId);
        }

        if (receiptIdList.isEmpty()) {
            return;
        }

        try {
            this.receiptRetirer.accept(receiptIdList);
        } catch (final RuntimeException exception) {
            this.confirmedReceiptQueue.addAll(receiptIdList);

            LOGGER.warn("Could not retire {} confirmed database receipts", receiptIdList.size(), exception);
        }
    }

    private void retry(final BatchState state, final List<Write> writes, final RuntimeException exception) {
        synchronized (this.claimLock) {
            if (this.claimMap.remove(state) == null) {
                return;
            }

            writes.forEach(this.queue::requeue);
        }

        if (LOGGER.isWarnEnabled()) {
            LOGGER.warn("Retried {} writes on {}, {}", writes.size(), writes.getFirst().getKey().getTable(), exception.getMessage());
        }
    }

    private List<Write> claim(final List<EntityKey> keys, final BatchState state) {
        synchronized (this.claimLock) {
            if (this.terminal.get()) {
                return List.of();
            }

            final List<Write> writes = new ArrayList<>(keys.size());
            for (final EntityKey key : keys) {
                final Write write = this.queue.remove(key);
                if (write == null) {
                    continue;
                }

                if (this.uncertainKeySet.contains(key)) {
                    this.defer(write);
                } else {
                    writes.add(write);
                }
            }

            if (!writes.isEmpty()) {
                this.claimMap.put(state, writes);
            }

            return writes;
        }
    }

    private boolean complete(final Future<?> future) {
        try {
            while (!this.abandoned.get() && !this.terminal.get()) {
                try {
                    future.get(TERMINATION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    return true;
                } catch (final TimeoutException ignored) {
                    // Recheck whether shutdown has abandoned the workers.
                }
            }

            return false;
        } catch (final InterruptedException exception) {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Interrupted while waiting on a batch for {}, abandoning the remaining batches", this.queue.size());
            }

            return false;
        } catch (final ExecutionException exception) {
            if (LOGGER.isWarnEnabled()) {
                LOGGER.warn("A batch failed, {}", exception.getMessage());
            }

            return true;
        }
    }

    private boolean await(final ExecutorService service) {
        try {
            return service.awaitTermination(TERMINATION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException exception) {
            this.interrupted.set(true);

            return false;
        }
    }
}
