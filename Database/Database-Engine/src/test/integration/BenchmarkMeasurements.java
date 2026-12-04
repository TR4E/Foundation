package me.trae.foundation.database.engine.integration;

import com.zaxxer.hikari.HikariPoolMXBean;
import lombok.Getter;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.List;

@Getter
final class BenchmarkMeasurements {

    private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    private final List<HikariPoolMXBean> poolList;

    private long heapStart, heapPeak, heapEnd, nonHeapPeak, activeSamples;
    private int activePeak, pendingPeak, availableConnections, sampleCount;

    BenchmarkMeasurements(final List<HikariPoolMXBean> poolList) {
        this.poolList = poolList;
    }

    void start() {
        this.heapStart = this.memory.getHeapMemoryUsage().getUsed();

        this.sample();
    }

    void sample() {
        this.heapPeak = Math.max(this.heapPeak, this.memory.getHeapMemoryUsage().getUsed());
        this.nonHeapPeak = Math.max(this.nonHeapPeak, this.memory.getNonHeapMemoryUsage().getUsed());

        int active = 0;
        int pending = 0;
        int total = 0;

        for (final HikariPoolMXBean pool : this.poolList) {
            active += pool.getActiveConnections();
            pending += pool.getThreadsAwaitingConnection();
            total += pool.getTotalConnections();
        }

        this.activeSamples += active;
        this.activePeak = Math.max(this.activePeak, active);
        this.pendingPeak = Math.max(this.pendingPeak, pending);
        this.availableConnections = Math.max(this.availableConnections, total);
        this.sampleCount++;
    }

    void finish() {
        this.sample();

        this.heapEnd = this.memory.getHeapMemoryUsage().getUsed();
    }

    double averageActive() {
        return (double) this.activeSamples / this.sampleCount;
    }
}