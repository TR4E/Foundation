package me.trae.foundation.database.engine.registry;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.entity.Entity;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class PinSnapshotRegistry {

    private final Map<UUID, Read> readMap = new HashMap<>();

    private final Set<BulkRead> bulkReadSet = new HashSet<>();

    private final ReferenceQueue<Entity> referenceQueue = new ReferenceQueue<>();

    public synchronized Read begin(final UUID id) {
        this.clean();

        final Read read = this.readMap.computeIfAbsent(id, Read::new);

        read.readers++;

        return read;
    }

    public synchronized void end(final Read read) {
        read.readers--;

        this.removeIfUnused(read);
    }

    public synchronized BulkRead beginBulk() {
        this.clean();

        final BulkRead read = new BulkRead();

        this.bulkReadSet.add(read);

        return read;
    }

    public synchronized void endBulk(final BulkRead read) {
        this.bulkReadSet.remove(read);
    }

    public synchronized void remember(final Entity entity, final Read read) {
        if (this.readMap.get(entity.getId()) != read) {
            return;
        }

        read.snapshotSet.add(new SnapshotReference(entity, read, this.referenceQueue));
    }

    public synchronized void remember(final Entity entity, final BulkRead read) {
        if (read.invalidatedIdSet.contains(entity.getId())) {
            return;
        }

        final Read current = this.readMap.computeIfAbsent(entity.getId(), Read::new);

        current.snapshotSet.add(new SnapshotReference(entity, current, this.referenceQueue));
    }

    public synchronized boolean rememberReplacement(final Entity entity, final Read read) {
        final UUID id = entity.getId();

        if (this.readMap.get(id) != read) {
            return false;
        }

        this.invalidate(id);

        final Read replacement = new Read(id);

        this.readMap.put(id, replacement);

        replacement.snapshotSet.add(new SnapshotReference(entity, replacement, this.referenceQueue));

        return true;
    }

    public synchronized boolean contains(final Entity entity) {
        this.clean();

        final Read read = this.readMap.get(entity.getId());

        return read != null && read.snapshotSet.contains(new SnapshotReference(entity, null, null));
    }

    public synchronized void invalidate(final UUID id) {
        this.readMap.remove(id);

        this.invalidateBulk(id);
    }

    public synchronized void invalidateBulk(final UUID id) {
        for (final BulkRead read : this.bulkReadSet) {
            read.invalidatedIdSet.add(id);
        }
    }

    public synchronized boolean hasInterest(final UUID id) {
        return this.readMap.containsKey(id);
    }

    public synchronized void clean() {
        SnapshotReference reference;

        while ((reference = (SnapshotReference) this.referenceQueue.poll()) != null) {
            reference.read.snapshotSet.remove(reference);

            this.removeIfUnused(reference.read);
        }
    }

    private void removeIfUnused(final Read read) {
        if (read.readers == 0 && read.snapshotSet.isEmpty()) {
            this.readMap.remove(read.id, read);
        }
    }

    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Read {

        private final Set<SnapshotReference> snapshotSet = new HashSet<>();

        private final UUID id;

        private int readers;
    }

    public static final class BulkRead {

        private final Set<UUID> invalidatedIdSet = new HashSet<>();

        private BulkRead() {}
    }

    private static final class SnapshotReference extends WeakReference<Entity> {

        private final Read read;

        private final int hashCode;

        private SnapshotReference(final Entity entity, final Read read, final ReferenceQueue<Entity> referenceQueue) {
            super(entity, referenceQueue);

            this.read = read;
            this.hashCode = System.identityHashCode(entity);
        }

        @Override
        public boolean equals(final Object object) {
            if (this == object) {
                return true;
            }

            if (!(object instanceof final SnapshotReference reference)) {
                return false;
            }

            final Entity entity = this.get();

            return entity != null && entity == reference.get();
        }

        @Override
        public int hashCode() {
            return this.hashCode;
        }
    }
}