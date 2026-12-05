package me.trae.foundation.database.engine.integration;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;
import me.trae.foundation.database.engine.registry.BufferedMutationRegistry;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

public final class LifecycleAdmissionBenchmark {

    public static void main(final String[] arguments) throws Exception {
        final String variant = arguments[0];
        final String keys = arguments[1];
        final int workers = Integer.parseInt(arguments[2]);
        final int operations = Integer.parseInt(arguments[3]);
        final int warmup = Integer.parseInt(arguments[4]);

        if (!Set.of("hot", "disjoint").contains(keys) || workers < 1 || workers > 100 || operations < workers || operations > 2_000_000 || warmup < workers || warmup > 1_000_000) {
            throw new IllegalArgumentException("Invalid admission benchmark parameters");
        }

        final int keyCount = keys.equals("hot") ? 1 : workers;
        final Counter[] itemArray = new Counter[keyCount];
        for (int index = 0; index < keyCount; index++) {
            itemArray[index] = new Counter(new UUID(0L, index + 1L));
        }

        final BufferedMutationRegistry<Counter> registry = new BufferedMutationRegistry<>(Set.of(Properties.COUNT));

        try (final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            measure(pool, registry, itemArray, workers, warmup, false);
            verify(registry, itemArray.length, warmup, workers);
            final double[] metrics = measure(pool, registry, itemArray, workers, operations, true);
            verify(registry, itemArray.length, operations, workers);

            System.out.printf(Locale.ROOT, "admission,%s,%s,%d,%d,%d,%.9f,%.2f,%.2f,%.2f%n", variant, keys, workers, warmup, operations, metrics[0], operations / metrics[0], metrics[1] / operations, metrics[2] / operations);
        }
    }

    private static double[] measure(final ExecutorService pool, final BufferedMutationRegistry<Counter> registry, final Counter[] items, final int workers, final int operations, final boolean measured) throws Exception {
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<?>> tasks = new ArrayList<>();
        final OperatingSystemMXBean cpu = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        final ThreadMXBean threads = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);

        for (int worker = 0; worker < workers; worker++) {
            final int workerIndex = worker;
            final Counter item = items[worker % items.length];

            tasks.add(pool.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10L, TimeUnit.SECONDS));

                for (int operation = workerIndex; operation < operations; operation += workers) {
                    registry.increment(item, Properties.COUNT, 1);
                }

                return null;
            }));
        }

        if (!ready.await(10L, TimeUnit.SECONDS)) {
            start.countDown();
            throw new IllegalStateException("Admission benchmark workers did not start");
        }

        final long cpuBefore = measured ? cpu.getProcessCpuTime() : 0L;
        final long bytesBefore = measured ? threads.getTotalThreadAllocatedBytes() : 0L;
        final long begin = System.nanoTime();

        start.countDown();
        for (final Future<?> task : tasks) {
            task.get(20L, TimeUnit.SECONDS);
        }

        final double elapsed = (System.nanoTime() - begin) / 1_000_000_000.0;

        return new double[]{elapsed, measured ? cpu.getProcessCpuTime() - cpuBefore : 0L, measured ? threads.getTotalThreadAllocatedBytes() - bytesBefore : 0L};
    }

    private static void verify(final BufferedMutationRegistry<Counter> registry, final int keys, final int operations, final int workers) {
        final AtomicLong total = new AtomicLong(0L);
        final AtomicLong rows = new AtomicLong(0L);

        registry.flush((mutation, _) -> {
            final long count = mutation.changes().get(Properties.COUNT).longValue();
            final long ordinal = mutation.entity().getId().getLeastSignificantBits() - 1L;
            final long expected = keys == 1 ? operations : (operations - 1L - ordinal) / workers + 1L;

            assertEquals(expected, count);
            rows.incrementAndGet();
            total.addAndGet(count);
        });

        assertEquals(keys, rows.get());
        assertEquals(operations, total.get());
        assertTrue(registry.isEmpty());
    }
}