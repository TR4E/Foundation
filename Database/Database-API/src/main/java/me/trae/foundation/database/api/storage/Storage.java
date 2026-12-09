package me.trae.foundation.database.api.storage;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

public interface Storage<Key, Value> {

    String getNamespace();

    void save(final Key key, final Value value);

    default boolean saveIfAbsentOrEqual(final Key key, final Value value) {
        throw new UnsupportedOperationException("Conditional save is not supported");
    }

    void saveAll(final Map<Key, Value> map);

    void delete(final Key key);

    default boolean deleteIfEqual(final Key key, final Value value) {
        throw new UnsupportedOperationException("Conditional delete is not supported");
    }

    void deleteAll(final Collection<Key> keys);

    Optional<Value> get(final Key key);

    Map<Key, Value> getAll(final Collection<Key> keys);

    default Stream<Value> stream() {
        throw new UnsupportedOperationException("Entity iteration is not supported by this storage");
    }

    boolean contains(final Key key);

    long size();
}