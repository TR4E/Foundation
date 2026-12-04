package me.trae.foundation.database.api.storage;

import me.trae.foundation.database.api.entity.Entity;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface PersistentStorage<E extends Entity> extends Storage<UUID, E> {

    Optional<Snapshot<E>> getSnapshot(final UUID id);

    Optional<E> findBy(final String property, final Object value);

    boolean update(final UUID id, final long expectedRevision, final Map<String, Object> changes);

    boolean delete(final UUID id, final long expectedRevision);

    record Snapshot<E extends Entity>(E entity, long revision) {
    }
}