package me.trae.foundation.database.api.storage;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

public interface Storage<Key, Value> {

    String getNamespace();

    void save(final Key key, final Value value);

    void saveAll(final Map<Key, Value> map);

    void delete(final Key key);

    void deleteAll(final Collection<Key> keys);

    Optional<Value> get(final Key key);

    Map<Key, Value> getAll(final Collection<Key> keys);

    boolean contains(final Key key);

    long size();
}