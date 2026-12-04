package me.trae.foundation.database.concurrency;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

public final class KeyLock<Key> {

    private final ConcurrentHashMap<Key, Entry> lockMap = new ConcurrentHashMap<>();

    public <Value> Value execute(final Key key, final Supplier<Value> supplier, final long timeoutMillis) throws InterruptedException, TimeoutException {
        final Entry entry = this.lockMap.compute(key, (ignored, existing) -> {
            final Entry result = existing == null ? new Entry() : existing;

            result.references++;

            return result;
        });

        try {
            if (!entry.reentrantLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) {
                throw new TimeoutException("Failed to acquire lock");
            }

            try {
                return supplier.get();
            } finally {
                entry.reentrantLock.unlock();
            }
        } finally {
            this.lockMap.compute(key, (ignored, _) -> {
                entry.references--;

                return entry.references == 0 ? null : entry;
            });
        }
    }

    public void execute(final Key key, final Runnable runnable, final long timeoutMillis) throws InterruptedException, TimeoutException {
        this.execute(key, () -> {
            runnable.run();

            return null;
        }, timeoutMillis);
    }

    private static final class Entry {

        private final ReentrantLock reentrantLock = new ReentrantLock();

        private int references;
    }
}