package me.trae.foundation.database.engine.integration;

import com.zaxxer.hikari.HikariPoolMXBean;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertTrue;

final class BenchmarkPhase {

    private static final double NANOS_PER_MILLI = 1_000_000.0;
    private static final double BYTES_PER_MIB = 1_048_576.0;

    static int run(final String phase, final int workers, final int operations, final List<HikariPoolMXBean> poolList, final IntConsumer operation) throws InterruptedException {
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch completed = new CountDownLatch(workers);
        final long[] latencyArray = new long[operations];
        final AtomicInteger errors = new AtomicInteger(0);
        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        final BenchmarkMeasurements metrics = new BenchmarkMeasurements(poolList);

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
             final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor()) {
            for (int worker = 0; worker < workers; worker++) {
                final int offset = worker;

                executor.execute(() -> {
                    ready.countDown();

                    try {
                        start.await();

                        for (int index = offset; index < operations; index += workers) {
                            final long entered = System.nanoTime();

                            try {
                                operation.accept(index);
                            } catch (final Exception | AssertionError failure) {
                                errors.incrementAndGet();
                                firstError.compareAndSet(null, failure);
                            } finally {
                                latencyArray[index] = System.nanoTime() - entered;
                            }
                        }
                    } catch (final InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    } finally {
                        completed.countDown();
                    }
                });
            }

            if (!ready.await(30L, TimeUnit.SECONDS)) {
                start.countDown();
                executor.shutdownNow();

                throw new IllegalStateException("Virtual workers did not reach the start barrier");
            }

            metrics.start();

            sampler.scheduleAtFixedRate(metrics::sample, 5L, 5L, TimeUnit.MILLISECONDS);

            final long started = System.nanoTime();

            start.countDown();

            if (!completed.await(150L, TimeUnit.SECONDS)) {
                executor.shutdownNow();

                throw new IllegalStateException("Timed out phase %s with %d workers".formatted(phase, workers));
            }

            final long duration = System.nanoTime() - started;

            sampler.shutdown();

            assertTrue(sampler.awaitTermination(5L, TimeUnit.SECONDS));

            metrics.finish();
            print(phase, workers, duration, errors.get(), latencyArray, metrics);
        } finally {
            start.countDown();
        }

        final Throwable failure = firstError.get();
        if (failure != null) {
            System.err.printf("%s with %d workers, first failure:%n", phase, workers);
            failure.printStackTrace(System.err);
        }

        return errors.get();
    }

    static void printHeader() {
        System.out.println("phase,workers,attempts,seconds,successful_ops_per_second,mean_ms,p50_ms,p95_ms,p99_ms,max_ms,errors,error_percent,heap_start_mib,heap_peak_mib,heap_end_mib,nonheap_peak_mib,pool_avg_active,pool_peak_active,pool_peak_waiters,pool_peak_total,samples");
    }

    private static void print(final String phase, final int workers, final long duration, final int errors, final long[] latencyArray, final BenchmarkMeasurements metrics) {
        Arrays.sort(latencyArray);

        final double seconds = duration / 1_000_000_000.0;
        final double averageMillis = Arrays.stream(latencyArray).average().orElseThrow() / NANOS_PER_MILLI;

        System.out.printf(Locale.ROOT, "%s,%d,%d,%.6f,%.2f,%.6f,%.6f,%.6f,%.6f,%.6f,%d,%.4f,%.2f,%.2f,%.2f,%.2f,%.2f,%d,%d,%d,%d%n",
                phase, workers, latencyArray.length, seconds, (latencyArray.length - errors) / seconds, averageMillis,
                percentile(latencyArray, 0.50), percentile(latencyArray, 0.95), percentile(latencyArray, 0.99), latencyArray[latencyArray.length - 1] / NANOS_PER_MILLI,
                errors, 100.0 * errors / latencyArray.length, metrics.getHeapStart() / BYTES_PER_MIB, metrics.getHeapPeak() / BYTES_PER_MIB, metrics.getHeapEnd() / BYTES_PER_MIB,
                metrics.getNonHeapPeak() / BYTES_PER_MIB, metrics.averageActive(), metrics.getActivePeak(), metrics.getPendingPeak(), metrics.getAvailableConnections(), metrics.getSampleCount());
    }

    private static double percentile(final long[] sortedArray, final double quantile) {
        return sortedArray[(int) Math.ceil(sortedArray.length * quantile) - 1] / NANOS_PER_MILLI;
    }
}