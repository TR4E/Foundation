package me.trae.foundation.database.api.marker;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;

public interface SharedMarker {

    boolean claim(final String key, final Duration lease);

    /**
     * Returns the acquired lease's release callback, or null if another loader owns the key.
     * Pass null to release without publishing a result.
     */
    default Consumer<String> claimLease(final String key, final Duration lease) {
        if (!this.claim(key, lease)) {
            return null;
        }

        return payload -> {
            if (payload == null) {
                this.release(key);
            } else {
                this.release(key, payload);
            }
        };
    }

    Optional<String> await(final String key, final Duration timeout);

    void release(final String key, final String payload);

    void release(final String key);
}
