package me.trae.foundation.database.concurrency;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.Optional;
import java.util.UUID;

@AllArgsConstructor
public final class DistributedLock {

    private final Backend backend;

    public Optional<Lease> tryAcquire(final String key, final long leaseMillis) {
        if (leaseMillis <= 0L) {
            throw new IllegalArgumentException("Lease duration must be positive");
        }

        final UUID token = UUID.randomUUID();

        if (!this.backend.acquire(key, token, leaseMillis)) {
            return Optional.empty();
        }

        return Optional.of(new Lease(this.backend, key, token));
    }

    public interface Backend {

        boolean acquire(final String key, final UUID token, final long leaseMillis);

        boolean release(final String key, final UUID token);

        boolean renew(final String key, final UUID token, final long leaseMillis);
    }

    @AllArgsConstructor
    public static final class Lease implements AutoCloseable {

        private final Backend backend;
        private final String key;
        @Getter
        private final UUID token;

        public boolean renew(final long leaseMillis) {
            if (leaseMillis <= 0L) {
                throw new IllegalArgumentException("Lease duration must be positive");
            }

            return this.backend.renew(this.key, this.token, leaseMillis);
        }

        @Override
        public void close() {
            this.backend.release(this.key, this.token);
        }
    }
}