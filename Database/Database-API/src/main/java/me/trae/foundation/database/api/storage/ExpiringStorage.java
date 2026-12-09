package me.trae.foundation.database.api.storage;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ExpiringStorage<Key, Value> extends Storage<Key, Value> {

    Optional<Value> getAndRefresh(final Key key, final long ttlMillis);

    default Map<Key, Value> getAllUnexpired(final Collection<Key> keys) {
        throw new UnsupportedOperationException("Non-refreshing expiration-aware reads are not supported");
    }

    void saveWithExpiry(final Key key, final Value value, final long ttlMillis);

    void deleteWithExpiry(final Key key);

    List<Key> findExpired(final int limit);

    boolean isExpired(final Key key);
}