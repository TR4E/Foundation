package me.trae.foundation.database.local.storage;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.storage.Storage;

import java.util.AbstractMap;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@AllArgsConstructor
public final class LocalStorage<Key, Value> implements Storage<Key, Value> {

    private final ConcurrentHashMap<Key, Value> map = new ConcurrentHashMap<>();

    @Getter
    private final String namespace;

    @Override
    public void save(final Key key, final Value value) {
        this.map.put(key, value);
    }

    @Override
    public boolean saveIfAbsentOrEqual(final Key key, final Value value) {
        final Value previous = this.map.putIfAbsent(key, value);

        return previous == null || previous.equals(value);
    }

    @Override
    public void saveAll(final Map<Key, Value> map) {
        this.map.putAll(map);
    }

    @Override
    public void delete(final Key key) {
        this.map.remove(key);
    }

    @Override
    public boolean deleteIfEqual(final Key key, final Value value) {
        return this.map.remove(key, value);
    }

    @Override
    public void deleteAll(final Collection<Key> keys) {
        keys.forEach(this.map::remove);
    }

    @Override
    public Optional<Value> get(final Key key) {
        return Optional.ofNullable(this.map.get(key));
    }

    @Override
    public Map<Key, Value> getAll(final Collection<Key> keys) {
        return keys.stream().map(key -> new AbstractMap.SimpleEntry<>(key, this.map.get(key))).filter(entry -> entry.getValue() != null).collect(Collectors.toMap(AbstractMap.SimpleEntry::getKey, AbstractMap.SimpleEntry::getValue, (first, _) -> first));
    }

    @Override
    public Stream<Value> stream() {
        return this.map.values().stream();
    }

    @Override
    public boolean contains(final Key key) {
        return this.map.containsKey(key);
    }

    @Override
    public long size() {
        return this.map.mappingCount();
    }

    public Map<Key, Value> getAll() {
        return Map.copyOf(this.map);
    }
}