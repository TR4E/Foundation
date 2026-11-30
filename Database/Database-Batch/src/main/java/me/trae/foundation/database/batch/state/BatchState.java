package me.trae.foundation.database.batch.state;

import lombok.Getter;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

public final class BatchState {

    private static final int CLAIMED = 0;
    private static final int WRITING = 1;
    private static final int FENCED = 2;
    private static final int WRITTEN = 3;

    private final AtomicInteger phase = new AtomicInteger(CLAIMED);

    @Getter
    private final UUID receiptId = UUID.randomUUID();

    public boolean begin() {
        return this.phase.compareAndSet(CLAIMED, WRITING);
    }

    public boolean fence() {
        if (this.phase.compareAndSet(CLAIMED, FENCED)) {
            return true;
        }

        return this.phase.get() == FENCED;
    }

    public void complete() {
        this.phase.set(WRITTEN);
    }

    public boolean written() {
        return this.phase.get() == WRITTEN;
    }
}