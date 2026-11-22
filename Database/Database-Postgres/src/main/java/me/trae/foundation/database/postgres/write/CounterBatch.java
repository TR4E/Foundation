package me.trae.foundation.database.postgres.write;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

public final class CounterBatch {

    private final List<CounterSlot> slotList = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock(true);

    public synchronized CounterSlot join(final long delta) {
        final CounterSlot slot = new CounterSlot(delta);

        this.slotList.add(slot);

        return slot;
    }

    public synchronized List<CounterSlot> drain() {
        final List<CounterSlot> drained = new ArrayList<>(this.slotList);

        this.slotList.clear();

        return drained;
    }

    public synchronized boolean isPending() {
        return !this.slotList.isEmpty();
    }

    public void lock() {
        if (this.lock.tryLock()) {
            return;
        }

        this.lock.lock();
    }

    public void unlock() {
        this.lock.unlock();
    }

    public boolean isIdle() {
        if (this.lock.isLocked() || this.lock.hasQueuedThreads()) {
            return false;
        }

        return !this.isPending();
    }
}