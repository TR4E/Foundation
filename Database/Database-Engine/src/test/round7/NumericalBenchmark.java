package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;

public final class NumericalBenchmark {

    private static final String[] COMMANDS = {"hget", "evalsha", "eval", "hset", "del", "publish", "set", "get"};
    private static final String METRICS = "seconds,attempted,accepted,errors,ops_sec,mean_ms,p50_ms,p90_ms,p95_ms,p99_ms,p999_ms,max_ms,cpu_ns_per_call,bytes_per_call,heap_peak_bytes,nonheap_peak_bytes,gc_count,gc_ms,status";
    private static final String HEADER = "phase,mode,keys,dataset,workers,warmup," + METRICS;

    public static void main(final String[] arguments) throws Exception {
        final String mode = arguments[0];
        final String keys = arguments[1];
        final int dataset = Integer.parseInt(arguments[2]);
        final int workers = Integer.parseInt(arguments[3]);
        final int calls = Integer.parseInt(arguments[4]);
        final int deadline = Integer.parseInt(arguments[5]);
        final boolean local = "local".equals(arguments[6]);

        if (dataset < 1 || dataset > 100_000 || workers < 1 || workers > 100_000 || calls < workers || calls > 100_000_000 || deadline < 1 || deadline > 300) {
            throw new IllegalArgumentException("Invalid dataset, worker, operation or deadline bounds");
        }

        final Set<Tier> tiers = local ? Set.of(Tier.LOCAL) : DISTRIBUTED;
        final CoherenceScope coherence = local ? CoherenceScope.STANDALONE : CoherenceScope.DISTRIBUTED;
        System.out.println(HEADER);
        System.out.println("persistence_header,accepted,pending_entities_before_final_drain,failed_entities,verified_calls,verified_net_delta,postgres_updates,redis_hget,redis_evalsha,redis_eval,redis_hset,redis_del,redis_publish,redis_set,redis_get,coalescing,verified_calls_sec,submission_redis_commands,submission_postgres_updates,first_submission_to_final_drain_ms,flush_cycle_max_ms,result");

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, tiers);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, coherence);

            try {
                scheduler(node.engine).shutdown();
                measure(mode, keys, dataset, workers, calls, deadline, node, holder);
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
            }
        }
    }

    private static void measure(final String mode, final String keys, final int dataset, final int workers, final int calls, final int deadline, final Node node, final Counters holder) throws Exception {
        final Counter[] itemArray = new Counter[dataset];
        final boolean buffered = mode.startsWith("buffer");
        final boolean active = mode.equals("buffer-active");
        final int warmup = buffered ? Math.min(2_000, calls / 10) : Math.min(64, calls / 10);

        for (int index = 0; index < dataset; index++) {
            final Counter item = item(UUID.randomUUID(), 10);
            item.setEncoded(1_000_000L + index);
            save(holder, item);
            itemArray[index] = item;
        }

        for (int index = 0; index < warmup; index++) {
            invoke(holder, itemArray[0], mode, index, "increment");
        }

        holder.flushBufferedMutations();
        final long[] expected = new long[dataset];
        for (int index = 0; index < dataset; index++) {
            expected[index] = count(node, holder, itemArray[index]);
        }

        final Map<String, Long> before = commands(node);
        final long revisionBefore = revisions(node, holder);
        final RoundSixMetrics submission = new RoundSixMetrics();
        final RoundSixMetrics drains = new RoundSixMetrics();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicBoolean stop = new AtomicBoolean();
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(workers);

        try (final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            if (active) {
                pool.submit(() -> {
                    start.await();
                    while (!stop.get()) {
                        recordDrain(holder, drains, error);
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20L));
                    }

                    return null;
                });
            }

            for (int worker = 0; worker < workers; worker++) {
                final int offset = worker;
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();

                        for (int operation = offset; operation < calls && !stop.get(); operation += workers) {
                            final long begin = System.nanoTime();

                            try {
                                invoke(holder, itemArray[target(keys, operation, dataset)], mode, operation, deltaMode(mode));
                                submission.record(System.nanoTime() - begin, true);
                            } catch (final Throwable failure) {
                                submission.record(System.nanoTime() - begin, false);
                                error.compareAndSet(null, failure);
                                stop.set(true);
                            }

                            if ((operation & 8191) == 0) {
                                submission.sample();
                            }
                        }
                    } catch (final InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        error.compareAndSet(null, failure);
                    } finally {
                        finished.countDown();
                    }
                });
            }

            if (!ready.await(30L, TimeUnit.SECONDS)) {
                stop.set(true);
                start.countDown();
                throw new IllegalStateException("Worker startup deadline elapsed");
            }

            drains.start();
            submission.start();
            final long begin = System.nanoTime();
            start.countDown();
            final boolean completed = finished.await(deadline, TimeUnit.SECONDS);
            stop.set(true);
            final long submitEnd = System.nanoTime();
            final String submitMetrics = submission.finish((submitEnd - begin) / 1_000_000_000.0, completed ? "operation-cap" : "deadline");

            pool.shutdown();
            if (!pool.awaitTermination(15L, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                throw new IllegalStateException("Worker cleanup exceeded deadline");
            }

            final long submissionPg = revisions(node, holder) - revisionBefore;
            final long submissionRedis = commandCount(before, commands(node));
            final int pending = pending(holder);
            recordDrain(holder, drains, error);
            final long end = System.nanoTime();
            final String drainMetrics = drains.finish((end - begin) / 1_000_000_000.0, "final-drain");
            final Map<String, Long> after = commands(node);
            final long updates = revisions(node, holder) - revisionBefore;
            final int failed = holder.getFailedBufferedMutations().size();
            final boolean accounted = completed && error.get() == null && failed == 0 && !holder.hasBufferedMutations() && submission.successes() == calls;
            long net = 0L;

            for (int operation = 0; accounted && operation < calls; operation++) {
                final int delta = delta(deltaMode(mode), operation);
                expected[target(keys, operation, dataset)] += delta;
                net += delta;
            }

            boolean consistent = accounted;
            long mismatch = 0L;
            long expectedTotal = 0L;
            long actualTotal = 0L;
            for (int index = 0; accounted && index < dataset; index++) {
                final Counter item = itemArray[index];
                final long actual = count(node, holder, item);
                final long cached = node.tiers.contains(Tier.REDIS) ? cached(holder, Tier.REDIS, item).orElseThrow().getCount() : actual;
                expectedTotal += expected[index];
                actualTotal += actual;

                if (actual != expected[index] || cached != actual) {
                    consistent = false;
                    mismatch++;
                    if (mismatch <= 20L) {
                        System.out.printf("mismatch,%d,%d,%d,%d%n", index, expected[index], actual, cached);
                    }
                }
            }

            System.out.printf("oracle_summary,%d,%d,%d%n", mismatch, expectedTotal, actualTotal);
            final String str = "%s,%s,%d,%d,%d,".formatted(mode, keys, dataset, workers, warmup);
            System.out.println("submission," + str + submitMetrics);
            System.out.println("drains," + str + drainMetrics);
            final StringBuilder commandColumns = new StringBuilder();
            for (final String command : COMMANDS) {
                commandColumns.append(',').append(after.getOrDefault(command, 0L) - before.getOrDefault(command, 0L));
            }

            System.out.printf(Locale.ROOT, "persistence,%d,%d,%d,%d,%d,%d%s,%.4f,%.2f,%d,%d,%.6f,%.6f,%s%n", submission.successes(), pending, failed, consistent ? calls : 0, consistent ? net : 0L, updates, commandColumns, updates > 0L ? (double) calls / updates : -1.0, consistent ? calls / ((end - begin) / 1_000_000_000.0) : 0.0, submissionRedis, submissionPg, (end - begin) / 1_000_000.0, Double.parseDouble(drainMetrics.split(",")[11]), consistent ? "verified" : "unresolved");

            if (!consistent) {
                throw new IllegalStateException("Operation accounting failed. Retained failures: " + holder.getFailedBufferedMutations(), error.get());
            }

            if (!active && buffered && (submissionPg != 0L || submissionRedis != 0L)) {
                throw new IllegalStateException("Buffered submission issued synchronous backend commands");
            }
        }
    }

    private static void invoke(final Counters holder, final Counter item, final String mode, final int operation, final String deltaMode) {
        final int delta = delta(deltaMode, operation);

        switch (mode) {
            case "update" -> complete((ok, error) -> holder.update(item, current -> current.setCount(Math.addExact(current.getCount(), delta)), ok, error));
            case "increment" -> complete((ok, error) -> holder.increment(item, Properties.COUNT, delta, ok, error));
            case "decrement" -> complete((ok, error) -> holder.decrement(item, Properties.COUNT, -delta, ok, error));
            case "buffer-increment", "buffer-decrement", "buffer-mixed", "buffer-active" -> {
                if (delta > 0) {
                    holder.incrementBuffered(item, Properties.COUNT, delta);
                } else {
                    holder.decrementBuffered(item, Properties.COUNT, -delta);
                }
            }
            default -> throw new IllegalArgumentException("Unknown mode " + mode);
        }
    }

    private static String deltaMode(final String mode) {
        return switch (mode) {
            case "decrement", "buffer-decrement" -> "decrement";
            case "buffer-mixed" -> "mixed";
            default -> "increment";
        };
    }

    private static int delta(final String deltaMode, final int operation) {
        return "decrement".equals(deltaMode) || ("mixed".equals(deltaMode) && (operation % 3 == 0)) ? -1 : 1;
    }

    private static int target(final String keys, final int operation, final int dataset) {
        return switch (keys) {
            case "hot" -> 0;
            case "uniform" -> operation % dataset;
            case "skewed" -> operation % 5 == 0 ? Math.floorMod(Integer.rotateLeft(operation * 0x9E3779B9, 13), dataset) : 0;
            case "random" -> Math.floorMod(Integer.rotateLeft(operation * 0x9E3779B9, 13), dataset);
            default -> throw new IllegalArgumentException("Unknown distribution " + keys);
        };
    }

    private static int pending(final Counters holder) throws ReflectiveOperationException {
        final Object registry = field(me.trae.foundation.database.engine.holder.EntityHolder.class, "bufferedMutationRegistry").get(holder);
        final Object buffer = field(registry.getClass(), "mutationBuffer").get(registry);

        return me.trae.foundation.database.concurrency.MutationBuffer.class.cast(buffer).size();
    }

    private static long revisions(final Node node, final Counters holder) {
        if (!node.tiers.contains(Tier.POSTGRES)) {
            return 0L;
        }

        return node.postgres.getContext().fetchSingle("select coalesce(sum(revision), 0) from {0}", table(holder)).get(0, Long.class);
    }

    private static Map<String, Long> commands(final Node node) {
        final Map<String, Long> counts = new HashMap<>();
        if (node.redis == null) {
            return counts;
        }

        for (final String line : node.redis.getCommands().info("commandstats").split("\r?\n")) {
            if (line.startsWith("cmdstat_")) {
                final int nameEnd = line.indexOf(':');
                counts.put(line.substring(8, nameEnd), Long.parseLong(line.substring(nameEnd + 7, line.indexOf(',', nameEnd))));
            }
        }

        return counts;
    }

    private static long commandCount(final Map<String, Long> before, final Map<String, Long> after) {
        long total = 0L;

        for (final String command : COMMANDS) {
            total += after.getOrDefault(command, 0L) - before.getOrDefault(command, 0L);
        }

        return total;
    }

    private static void recordDrain(final Counters holder, final RoundSixMetrics drains, final AtomicReference<Throwable> error) {
        final long start = System.nanoTime();

        try {
            holder.flushBufferedMutations();
            drains.record(System.nanoTime() - start, true);
        } catch (final RuntimeException failure) {
            drains.record(System.nanoTime() - start, false);
            error.compareAndSet(null, failure);
        }
    }
}