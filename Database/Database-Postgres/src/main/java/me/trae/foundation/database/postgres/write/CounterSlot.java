package me.trae.foundation.database.postgres.write;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.write.WriteResult;

@RequiredArgsConstructor
public final class CounterSlot {

    @Getter
    private final long delta;

    private WriteResult result;
    private RuntimeException failure;
    private boolean settled;

    public synchronized boolean isSettled() {
        return this.settled;
    }

    public synchronized void settle(final WriteResult result) {
        this.result = result;
        this.settled = true;
    }

    public synchronized void fail(final RuntimeException exception) {
        this.failure = exception;
        this.settled = true;
    }

    public synchronized WriteResult result() {
        if (this.failure != null) {
            throw this.failure;
        }

        return this.result;
    }
}