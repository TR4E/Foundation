package me.trae.foundation.database.holder.context;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.event.ChangeEvent;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.VersionedEntity;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteGate;
import me.trae.foundation.database.api.write.WriteResult;
import me.trae.foundation.database.index.IndexStores;
import me.trae.foundation.database.lookup.EntityLookup;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToLongFunction;

@AllArgsConstructor
@Getter
public final class HolderContext<EntityType extends Entity> {

    private final Set<Tier> tiers;
    private final String table, tenant;
    private final Repository<EntityType> repository;
    private final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap;
    private final EntityLookup<EntityType> lookup;
    private final IndexStores indexStores;
    private final Function<Write, WriteResult> authority;
    private final Consumer<Write> persistence;
    private final WriteGate gate;
    private final BiConsumer<Collection<UUID>, Consumer<ChangeEvent>> subscriber;
    private final Consumer<UUID> unsubscriber;
    private final BiFunction<Property<?, ?>, String, Object> decoder;
    private final ToLongFunction<UUID> version;
    private final Function<Collection<UUID>, Map<UUID, Long>> versions;
    private final Function<UUID, Optional<VersionedEntity<EntityType>>> snapshot;
    private final Function<Collection<UUID>, Map<UUID, VersionedEntity<EntityType>>> snapshots;
    private final BiFunction<UUID, Long, Optional<VersionedEntity<EntityType>>> recovery;
    private final Consumer<List<EntityType>> refresher;
    private final Duration refreshInterval;
    private final Consumer<UUID> replication;

    public HolderContext(final Set<Tier> tiers, final String table, final String tenant, final Repository<EntityType> repository, final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap, final EntityLookup<EntityType> lookup, final IndexStores indexStores, final Function<Write, WriteResult> authority, final Consumer<Write> persistence, final WriteGate gate, final BiConsumer<Collection<UUID>, Consumer<ChangeEvent>> subscriber, final Consumer<UUID> unsubscriber, final BiFunction<Property<?, ?>, String, Object> decoder, final ToLongFunction<UUID> version, final Function<Collection<UUID>, Map<UUID, Long>> versions, final Function<UUID, Optional<VersionedEntity<EntityType>>> snapshot, final Function<Collection<UUID>, Map<UUID, VersionedEntity<EntityType>>> snapshots, final BiFunction<UUID, Long, Optional<VersionedEntity<EntityType>>> recovery, final Consumer<List<EntityType>> refresher, final Duration refreshInterval) {
        this(
                tiers,
                table,
                tenant,
                repository,
                storageMap,
                lookup,
                indexStores,
                authority,
                persistence,
                gate,
                subscriber,
                unsubscriber,
                decoder,
                version,
                versions,
                snapshot,
                snapshots,
                recovery,
                refresher,
                refreshInterval,
                null
        );
    }

    public HolderContext(final Set<Tier> tiers, final String table, final String tenant, final Repository<EntityType> repository, final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap, final EntityLookup<EntityType> lookup, final IndexStores indexStores, final Function<Write, WriteResult> authority, final Consumer<Write> persistence, final WriteGate gate, final BiConsumer<Collection<UUID>, Consumer<ChangeEvent>> subscriber, final Consumer<UUID> unsubscriber, final BiFunction<Property<?, ?>, String, Object> decoder, final ToLongFunction<UUID> version, final Function<Collection<UUID>, Map<UUID, Long>> versions, final Function<UUID, Optional<VersionedEntity<EntityType>>> snapshot, final Function<Collection<UUID>, Map<UUID, VersionedEntity<EntityType>>> snapshots, final Consumer<List<EntityType>> refresher, final Duration refreshInterval) {
        this(
                tiers,
                table,
                tenant,
                repository,
                storageMap,
                lookup,
                indexStores,
                authority,
                persistence,
                gate,
                subscriber,
                unsubscriber,
                decoder,
                version,
                versions,
                snapshot,
                snapshots,
                (_, _) -> Optional.empty(),
                refresher,
                refreshInterval
        );
    }

    public boolean isPostgresFirst() {
        return this.replication != null;
    }
}