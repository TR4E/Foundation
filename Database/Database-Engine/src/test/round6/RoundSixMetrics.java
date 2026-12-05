package me.trae.foundation.database.engine.integration;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

final class RoundSixMetrics {

    static final String HEADER = "workload,tiers,dataset,workers,jvm_index,jvms,seconds,warmup_calls,budget,attempted,successful,failed,ops_sec,mean_ms,p50_ms,p90_ms,p95_ms,p99_ms,p999_ms,max_ms,cpu_ns_per_call,bytes_per_call,heap_peak_bytes,nonheap_peak_bytes,gc_count,gc_ms,stop_reason";

    private static final int BUCKETS_PER_POWER = 16;
    private static final ThreadMXBean ALLOCATION = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static final OperatingSystemMXBean SYSTEM = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();

    private final AtomicLongArray bucketArray = new AtomicLongArray(64 * BUCKETS_PER_POWER);
    private final LongAdder nanos = new LongAdder();
    private final LongAdder success = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAccumulator max = new LongAccumulator(Long::max, 0L);
    private final LongAccumulator heap = new LongAccumulator(Long::max, 0L);
    private final LongAccumulator nonHeap = new LongAccumulator(Long::max, 0L);

    private long cpuStart, allocationStart, gcStart, collectionsStart;

    void start() {
        this.cpuStart = SYSTEM.getProcessCpuTime();
        this.allocationStart = ALLOCATION.getTotalThreadAllocatedBytes();
        this.gcStart = gcMillis();
        this.collectionsStart = collections();

        this.sample();
    }

    void sample() {
        this.heap.accumulate(MEMORY.getHeapMemoryUsage().getUsed());
        this.nonHeap.accumulate(MEMORY.getNonHeapMemoryUsage().getUsed());
    }

    void record(final long elapsed, final boolean accepted) {
        final long value = Math.max(1L, elapsed);
        final int power = 63 - Long.numberOfLeadingZeros(value);
        final long base = 1L << power;
        final long width = Math.max(1L, base / BUCKETS_PER_POWER);
        final int offset = (int) Math.min(BUCKETS_PER_POWER - 1L, (value - base) / width);

        this.bucketArray.incrementAndGet(power * BUCKETS_PER_POWER + offset);
        this.nanos.add(value);
        this.max.accumulate(value);

        if (accepted) {
            this.success.increment();
        } else {
            this.failed.increment();
        }
    }

    long completed() {
        return this.success.sum() + this.failed.sum();
    }

    long errors() {
        return this.failed.sum();
    }

    long successes() {
        return this.success.sum();
    }

    String finish(final double seconds, final String reason) {
        this.sample();

        final long count = this.completed();
        final long allocated = ALLOCATION.getTotalThreadAllocatedBytes();
        final long cpu = SYSTEM.getProcessCpuTime();

        return String.format(Locale.ROOT, "%.6f,%d,%d,%d,%.2f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.2f,%.2f,%d,%d,%d,%d,%s", seconds, count, this.success.sum(), this.failed.sum(), this.success.sum() / seconds, this.nanos.sum() / Math.max(1.0, count) / 1_000_000.0, this.percentile(.50), this.percentile(.90), this.percentile(.95), this.percentile(.99), this.percentile(.999), this.max.get() / 1_000_000.0, perCall(cpu, this.cpuStart, count), perCall(allocated, this.allocationStart, count), this.heap.get(), this.nonHeap.get(), collections() - this.collectionsStart, gcMillis() - this.gcStart, reason);
    }

    private double percentile(final double quantile) {
        final long count = this.completed();
        if (count == 0L) {
            return 0.0;
        }

        final long rank = (long) Math.ceil(count * quantile);
        long cumulative = 0L;

        for (int index = 0; index < this.bucketArray.length(); index++) {
            cumulative += this.bucketArray.get(index);

            if (cumulative >= rank) {
                final long base = 1L << (index / BUCKETS_PER_POWER);
                final long width = Math.max(1L, base / BUCKETS_PER_POWER);
                final long upper = base + width * (index % BUCKETS_PER_POWER + 1);

                return Math.min(upper, this.max.get()) / 1_000_000.0;
            }
        }

        throw new IllegalStateException("Latency histogram count changed");
    }

    private static double perCall(final long end, final long start, final long count) {
        return start < 0L || end < start || count == 0L ? -1.0 : (double) (end - start) / count;
    }

    private static long gcMillis() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private static long collections() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }
}