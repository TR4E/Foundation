package me.trae.foundation.database.api.storage;

import java.util.Set;
import java.util.UUID;

public interface IndexStorage {

    void add(final Object key, final UUID id);

    void remove(final Object key, final UUID id);

    Set<UUID> get(final Object key);
}
