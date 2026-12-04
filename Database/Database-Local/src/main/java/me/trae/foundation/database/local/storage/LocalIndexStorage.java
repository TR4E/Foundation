package me.trae.foundation.database.local.storage;

import me.trae.foundation.database.api.storage.IndexStorage;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class LocalIndexStorage implements IndexStorage {

    private final ConcurrentHashMap<Object, Set<UUID>> map = new ConcurrentHashMap<>();

    @Override
    public void add(final Object key, final UUID id) {
        this.map.compute(key, (ignored, previous) -> {
            final Set<UUID> ids = previous == null ? ConcurrentHashMap.newKeySet() : previous;

            ids.add(id);

            return ids;
        });
    }

    @Override
    public void remove(final Object key, final UUID id) {
        this.map.computeIfPresent(key, (ignored, previous) -> {
            previous.remove(id);

            return previous.isEmpty() ? null : previous;
        });
    }

    @Override
    public Set<UUID> get(final Object key) {
        return Set.copyOf(this.map.getOrDefault(key, Collections.emptySet()));
    }
}
