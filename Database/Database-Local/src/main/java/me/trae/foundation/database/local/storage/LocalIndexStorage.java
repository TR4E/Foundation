package me.trae.foundation.database.local.storage;

import me.trae.foundation.database.api.storage.IndexStorage;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class LocalIndexStorage implements IndexStorage {

    private final ConcurrentHashMap<Object, Set<UUID>> map = new ConcurrentHashMap<>();

    @Override
    public Set<UUID> get(final Object key) {
        return this.map.getOrDefault(key, Set.of());
    }

    @Override
    public void add(final Object key, final UUID id) {
        this.map.compute(key, (ignored, previous) -> {
            final Set<UUID> ids = previous == null ? new HashSet<>() : new HashSet<>(previous);
            ids.add(id);
            return Set.copyOf(ids);
        });
    }

    @Override
    public void remove(final Object key, final UUID id) {
        this.map.computeIfPresent(key, (ignored, previous) -> {
            final Set<UUID> ids = new HashSet<>(previous);
            ids.remove(id);
            return ids.isEmpty() ? null : Set.copyOf(ids);
        });
    }
}
