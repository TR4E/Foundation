package me.trae.foundation.database.api.storage;

import java.util.List;
import java.util.Optional;

public interface ExpiringStorage<Key, Value> extends Storage<Key, Value> {

    Optional<Value> getAndRefresh(final Key key, final long ttlMillis);

    void saveWithExpiry(final Key key, final Value value, final long ttlMillis);

    void deleteWithExpiry(final Key key);

    List<Key> findExpired(final int limit);

    boolean isExpired(final Key key);
}