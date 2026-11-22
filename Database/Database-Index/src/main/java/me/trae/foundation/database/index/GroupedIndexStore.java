package me.trae.foundation.database.index;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.GroupedIndex;
import me.trae.foundation.database.api.index.Index;
import me.trae.foundation.database.index.stripe.IndexStripes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@AllArgsConstructor
public final class GroupedIndexStore {

    private final ConcurrentHashMap<Object, Set<UUID>> idMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Object> keyMap = new ConcurrentHashMap<>();
    private final IndexStripes stripes = new IndexStripes();

    @Getter
    private final GroupedIndex<?, ?> index;

    public Set<UUID> members(final Object key) {
        return this.idMap.getOrDefault(key, Collections.emptySet());
    }

    public List<UUID> lookup(final Object key) {
        return new ArrayList<>(this.members(key));
    }

    public void index(final Entity entity) {
        synchronized (this.stripes.of(entity.getId())) {
            final Object key = extract(this.index, entity);

            if (key == null) {
                this.unindex(entity.getId());
                return;
            }

            final Object previous = this.keyMap.put(entity.getId(), key);

            if (previous != null && !previous.equals(key)) {
                this.discard(previous, entity.getId());
            }

            this.idMap.compute(key, (_, ids) -> add(ids, entity.getId()));
        }
    }

    public void unindex(final UUID id) {
        synchronized (this.stripes.of(id)) {
            final Object key = this.keyMap.remove(id);

            if (key == null) {
                return;
            }

            this.discard(key, id);
        }
    }

    private void discard(final Object key, final UUID id) {
        this.idMap.computeIfPresent(key, (_, ids) -> remove(ids, id));
    }

    private static Set<UUID> add(final Set<UUID> ids, final UUID id) {
        if (ids == null) {
            return Collections.singleton(id);
        }

        if (ids.contains(id)) {
            return ids;
        }

        if (!(ids instanceof ConcurrentHashMap.KeySetView<?, ?>)) {
            final Set<UUID> members = ConcurrentHashMap.newKeySet();

            members.addAll(ids);
            members.add(id);

            return members;
        }

        ids.add(id);

        return ids;
    }

    private static Set<UUID> remove(final Set<UUID> ids, final UUID id) {
        if (!(ids instanceof ConcurrentHashMap.KeySetView<?, ?>)) {
            return ids.contains(id) ? null : ids;
        }

        ids.remove(id);

        return ids.isEmpty() ? null : ids;
    }

    private static <Owner> Object extract(final Index<Owner, ?> index, final Object entity) {
        return index.extract(index.getEntityType().cast(entity));
    }
}