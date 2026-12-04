package me.trae.foundation.database.concurrency;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

public final class Backpressure {

    private final Semaphore semaphore;

    public Backpressure(final int permits) {
        if (permits <= 0) {
            throw new IllegalArgumentException("Permits must be positive");
        }

        this.semaphore = new Semaphore(permits);
    }

    public <Value> Value execute(final Supplier<Value> supplier) {
        if (!this.semaphore.tryAcquire()) {
            throw new RejectedExecutionException("Maximum concurrent operations reached");
        }

        try {
            return supplier.get();
        } finally {
            this.semaphore.release();
        }
    }

    public void execute(final Runnable runnable) {
        this.execute(() -> {
            runnable.run();

            return null;
        });
    }

    public int availablePermits() {
        return this.semaphore.availablePermits();
    }
}