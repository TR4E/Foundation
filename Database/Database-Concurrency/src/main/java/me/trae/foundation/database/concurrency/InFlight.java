package me.trae.foundation.database.concurrency;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

public final class InFlight<Key, Value> {

    private final ConcurrentHashMap<Key, CompletableFuture<Value>> operationMap = new ConcurrentHashMap<>();

    public Value execute(final Key key, final Supplier<Value> supplier, final long timeoutMillis) throws InterruptedException, TimeoutException {
        final CompletableFuture<Value> future = new CompletableFuture<>();

        final CompletableFuture<Value> existing = this.operationMap.putIfAbsent(key, future);

        if (existing != null) {
            try {
                return existing.get(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (final ExecutionException exception) {
                final Throwable cause = exception.getCause();

                if (cause instanceof final RuntimeException runtimeException) {
                    throw runtimeException;
                }

                if (cause instanceof final Error error) {
                    throw error;
                }

                throw new IllegalStateException(cause);
            }
        }

        try {
            final Value value = supplier.get();

            future.complete(value);

            return value;
        } catch (final RuntimeException | Error exception) {
            future.completeExceptionally(exception);

            throw exception;
        } finally {
            this.operationMap.remove(key, future);
        }
    }

    public long size() {
        return this.operationMap.mappingCount();
    }
}