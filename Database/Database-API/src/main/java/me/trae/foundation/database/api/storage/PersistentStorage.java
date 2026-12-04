package me.trae.foundation.database.api.storage;

import me.trae.foundation.database.api.entity.Entity;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public interface PersistentStorage<E extends Entity> extends Storage<UUID, E> {

    Optional<Snapshot<E>> getSnapshot(final UUID id);

    Optional<E> findBy(final String property, final Object value);

    List<E> findAllBy(final String property, final Object value);

    boolean update(final UUID id, final long expectedRevision, final Map<String, Object> changes);

    boolean delete(final UUID id, final long expectedRevision);

    <Value> Value execute(final UUID id, final Supplier<Value> supplier);

    record Snapshot<E extends Entity>(E entity, long revision) {
    }
}