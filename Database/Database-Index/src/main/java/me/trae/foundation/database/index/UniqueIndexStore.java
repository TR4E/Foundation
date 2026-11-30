package me.trae.foundation.database.index;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.Index;
import me.trae.foundation.database.api.index.UniqueIndex;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.index.stripe.IndexStripes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

@AllArgsConstructor
public final class UniqueIndexStore {

    private final IndexStripes stripes = new IndexStripes();

    @Getter
    private final UniqueIndex<?, ?> index;

    private final List<Storage<Object, UUID>> storageList;

    public UUID lookup(final Object key) {
        for (final Storage<Object, UUID> storage : this.storageList) {
            final UUID id = storage.get(key).orElse(null);

            if (id != null) {
                return id;
            }
        }

        return null;
    }

    public void index(final Entity entity) {
        final UUID id = entity.getId();
        final Map<UUID, Object> keyMap = this.stripes.keys(id);

        synchronized (keyMap) {
            final Object key = extract(this.index, entity);

            if (key == null) {
                this.remove(keyMap, id);
                return;
            }

            final Object previous = keyMap.put(id, key);

            if (key.equals(previous)) {
                return;
            }

            if (previous != null) {
                this.discard(previous, id);
            }

            for (final Storage<Object, UUID> storage : this.storageList) {
                storage.put(key, id);
            }
        }
    }

    public void indexAll(final Collection<? extends Entity> entities) {
        final long mask = entities.stream()
                .mapToLong(entity -> IndexStripes.bit(entity.getId()))
                .reduce(0L, (first, second) -> first | second);
        if (mask == 0L) {
            return;
        }

        this.stripes.with(mask, () -> this.indexLocked(entities));
    }

    public void unindex(final UUID id) {
        final Map<UUID, Object> keyMap = this.stripes.keys(id);
        synchronized (keyMap) {
            this.remove(keyMap, id);
        }
    }

    public void refreshAll(final Collection<? extends Entity> entities) {
        final List<Object> keys = entities.stream().map(entity -> extract(this.index, entity)).filter(Objects::nonNull).collect(Collectors.toCollection(ArrayList::new));

        if (keys.isEmpty()) {
            return;
        }

        this.storageList.forEach(storage -> storage.refreshAll(keys));
    }

    public void refresh(final Entity entity) {
        final Object key = extract(this.index, entity);

        if (key == null) {
            return;
        }

        this.storageList.forEach(storage -> storage.refresh(key));
    }

    private void discard(final Object key, final UUID id) {
        for (final Storage<Object, UUID> storage : this.storageList) {
            storage.remove(key, id);
        }
    }

    private void remove(final Map<UUID, Object> keyMap, final UUID id) {
        final Object key = keyMap.remove(id);
        if (key != null) {
            this.discard(key, id);
        }
    }

    private void indexLocked(final Collection<? extends Entity> entities) {
        final Map<Object, UUID> entries = new LinkedHashMap<>();
        entities.forEach(entity -> this.collect(entries, entity));

        if (!entries.isEmpty()) {
            this.storageList.forEach(storage -> storage.putAll(entries));
        }
    }

    private void collect(final Map<Object, UUID> entries, final Entity entity) {
        final UUID id = entity.getId();
        final Object key = extract(this.index, entity);
        final Map<UUID, Object> keyMap = this.stripes.keys(id);
        final Object previous = key == null ? keyMap.remove(id) : keyMap.put(id, key);

        if (Objects.equals(key, previous)) {
            return;
        }

        if (previous != null) {
            entries.remove(previous, id);
            this.discard(previous, id);
        }

        if (key != null) {
            entries.put(key, id);
        }
    }

    private static <Owner> Object extract(final Index<Owner, ?> index, final Object entity) {
        return index.extract(index.getEntityType().cast(entity));
    }
}