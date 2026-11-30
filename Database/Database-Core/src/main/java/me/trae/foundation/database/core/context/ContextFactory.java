package me.trae.foundation.database.core.context;

import io.lettuce.core.RedisException;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.CustomLog;
import lombok.Getter;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.entity.EntityInstantiator;
import me.trae.foundation.database.api.event.ChangeEvent;
import me.trae.foundation.database.api.exception.ConnectionException;
import me.trae.foundation.database.api.exception.SchemaException;
import me.trae.foundation.database.api.exception.VersionConflictException;
import me.trae.foundation.database.api.key.EntityKey;
import me.trae.foundation.database.api.marker.SharedMarker;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyRegistry;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.storage.Namespace;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.storage.VersionedEntity;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.api.write.DeleteWrite;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteGate;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.api.write.WriteResult;
import me.trae.foundation.database.batch.BatchQueue;
import me.trae.foundation.database.concurrency.InFlight;
import me.trae.foundation.database.concurrency.Stampede;
import me.trae.foundation.database.core.converter.EntityPayloadConverter;
import me.trae.foundation.database.core.namespace.NamespaceFactory;
import me.trae.foundation.database.core.registry.EntityRegistry;
import me.trae.foundation.database.core.settings.DatabaseSettings;
import me.trae.foundation.database.holder.context.HolderContext;
import me.trae.foundation.database.holder.context.HolderContextFactory;
import me.trae.foundation.database.holder.entity.EntityHolder;
import me.trae.foundation.database.index.IndexStores;
import me.trae.foundation.database.index.IndexUpdater;
import me.trae.foundation.database.local.LocalStorage;
import me.trae.foundation.database.lookup.Backfill;
import me.trae.foundation.database.lookup.EntityLookup;
import me.trae.foundation.database.lookup.LoadGuard;
import me.trae.foundation.database.postgres.repository.PostgresRepository;
import me.trae.foundation.database.redis.codec.EntityCodec;
import me.trae.foundation.database.redis.codec.ValueCodec;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.event.RedisEvents;
import me.trae.foundation.database.redis.storage.RedisEntityStorage;
import me.trae.foundation.database.redis.write.RedisEntityWriter;
import me.trae.foundation.database.tenant.Tenant;
import me.trae.foundation.database.tenant.TenantScope;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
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
import java.util.stream.Collectors;

@CustomLog
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
public final class ContextFactory implements HolderContextFactory {

    private final DatabaseSettings settings;
    private final TenantScope tenantScope;
    private final NamespaceFactory namespaceFactory;
    private final List<StorageProvider> providers;
    private final SharedMarker marker;
    private final BatchQueue batchQueue;
    private final WriteGate gate;
    private final RedisDriver redisDriver;
    private final EntityRegistry registry;
    private final Runnable flush;

    public ContextFactory(final DatabaseSettings settings, final TenantScope tenantScope, final NamespaceFactory namespaceFactory, final List<StorageProvider> providers, final SharedMarker marker, final BatchQueue batchQueue, final WriteGate gate, final RedisDriver redisDriver, final EntityRegistry registry) {
        this(
                settings,
                tenantScope,
                namespaceFactory,
                providers,
                marker,
                batchQueue,
                gate,
                redisDriver,
                registry,
                () -> {}
        );
    }

    public ContextFactory withFlush(final Runnable flush) {
        return new ContextFactory(
                this.settings,
                this.tenantScope,
                this.namespaceFactory,
                this.providers,
                this.marker,
                this.batchQueue,
                this.gate,
                this.redisDriver,
                this.registry,
                flush
        );
    }

    @Override
    public <EntityType extends Entity> HolderContext<EntityType> create(final Repository<EntityType> repository, final Set<Tier> tiers) {
        return this.create(repository, tiers, false);
    }

    @Override
    public <EntityType extends Entity> HolderContext<EntityType> createBuffered(final Repository<EntityType> repository, final Set<Tier> tiers) {
        return this.create(repository, tiers, true);
    }

    private <EntityType extends Entity> HolderContext<EntityType> create(final Repository<EntityType> repository, final Set<Tier> tiers, final boolean buffered) {
        final Set<Tier> resolved = EnumSet.noneOf(Tier.class);

        resolved.addAll(tiers);
        resolved.retainAll(this.settings.getTiers());
        if (this.redisDriver == null) {
            resolved.remove(Tier.REDIS);
        }

        if (buffered && (!resolved.containsAll(Tier.ALL) || this.redisDriver == null || !(repository instanceof PostgresRepository<?>))) {
            throw new SchemaException("Buffered counters on %s require LOCAL, REDIS, POSTGRES and a PostgresRepository".formatted(repository.getTable()));
        }

        final List<Property<?, ?>> properties = PropertyRegistry.getProperties(repository.getEntityType());

        final EntityCodec<EntityType> codec = new EntityCodec<>(new EntityInstantiator<>(repository.getEntityType()), properties);

        final EntityPayloadConverter<EntityType> converter = new EntityPayloadConverter<>(codec);

        final PostgresRepository<EntityType> postgresRepository = buffered ? null : this.postgres(repository, resolved);

        final Namespace<UUID, EntityType> namespace = this.namespaceFactory.entity(repository.getEntityType(), repository.getTable(), converter);
        final RedisEntityStorage<EntityType> redisStorage = this.redis(buffered ? namespace : this.namespaceFactory.committed(namespace), codec, resolved);

        final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap = this.storages(namespace, redisStorage, resolved);
        final List<StorageProvider> indexProviderList = buffered
                ? this.providers.stream().filter(provider -> provider.getTier() == Tier.LOCAL).toList()
                : this.providers;

        final IndexStores indexStores = new IndexStores(repository.getEntityType(), resolved, indexProviderList, index -> buffered ? this.namespaceFactory.index(index) : this.namespaceFactory.committed(this.namespaceFactory.index(index)));

        final BiFunction<UUID, Long, Optional<VersionedEntity<EntityType>>> recovery = this.recovery(repository, postgresRepository == null ? redisStorage : null, resolved, buffered);
        final Function<Write, WriteResult> authority = buffered
                ? this.authority(repository, redisStorage, storageMap.get(Tier.LOCAL), properties, resolved, recovery)
                : this.ordinaryAuthority(repository, resolved);

        return new HolderContext<>(
                resolved,
                repository.getTable(),
                this.tenant(),
                repository,
                storageMap,
                this.lookup(repository, storageMap, converter, resolved, postgresRepository, redisStorage),
                indexStores,
                authority,
                buffered ? this.bufferedPersistence(repository) : _ -> {},
                this.gate,
                this.subscriber(repository.getTable(), redisStorage),
                this.unsubscriber(redisStorage),
                ValueCodec::decode,
                this.version(redisStorage),
                this.versions(redisStorage),
                postgresRepository == null ? this.snapshot(redisStorage) : postgresRepository::snapshot,
                postgresRepository == null ? this.snapshots(redisStorage) : postgresRepository::snapshots,
                recovery,
                this.refresher(storageMap, indexStores, postgresRepository != null),
                this.settings.getRefreshInterval(),
                this.replication(postgresRepository, redisStorage)
        );
    }

    @Override
    public void register(final EntityHolder<?, ?> holder) {
        this.registry.register(holder.getRepository(), holder);
    }

    private <EntityType extends Entity> PostgresRepository<EntityType> postgres(final Repository<EntityType> repository, final Set<Tier> tiers) {
        if (!tiers.contains(Tier.POSTGRES)) {
            return null;
        }

        if (repository instanceof final PostgresRepository<EntityType> postgresRepository) {
            return postgresRepository;
        }

        if (tiers.contains(Tier.REDIS)) {
            throw new SchemaException("Shared committed snapshots require a PostgresRepository for %s".formatted(repository.getTable()));
        }

        return null;
    }

    private <EntityType extends Entity> RedisEntityStorage<EntityType> redis(final Namespace<UUID, EntityType> namespace, final EntityCodec<EntityType> codec, final Set<Tier> tiers) {
        if (this.redisDriver == null || !tiers.contains(Tier.REDIS)) {
            return null;
        }

        return new RedisEntityStorage<>(namespace, this.redisDriver, codec);
    }

    private <EntityType extends Entity> LinkedHashMap<Tier, Storage<UUID, EntityType>> storages(final Namespace<UUID, EntityType> namespace, final RedisEntityStorage<EntityType> redisStorage, final Set<Tier> tiers) {
        final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap = new LinkedHashMap<>();

        if (tiers.contains(Tier.LOCAL)) {
            storageMap.put(Tier.LOCAL, new LocalStorage<>(namespace, this.settings.getLocalLimit(), this.settings.getLocalTtl()));
        }

        if (redisStorage != null) {
            storageMap.put(Tier.REDIS, redisStorage);
        }

        return storageMap;
    }

    private <EntityType extends Entity> EntityLookup<EntityType> lookup(final Repository<EntityType> repository, final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap, final ValueConverter<EntityType, String> converter, final Set<Tier> tiers, final PostgresRepository<EntityType> postgresRepository, final RedisEntityStorage<EntityType> redisStorage) {
        final LoadGuard<EntityType> loadGuard = new LoadGuard<>(this.stampede(tiers), converter, id -> "load:%s:%s:%s".formatted(this.tenant(), repository.getTable(), id));

        final Backfill<EntityType> backfill = new Backfill<>(storageMap, id -> storageMap.containsKey(Tier.LOCAL) && storageMap.get(Tier.LOCAL).contains(id));

        return new EntityLookup<>(
                tiers,
                storageMap,
                repository,
                new InFlight<>(),
                loadGuard,
                backfill,
                postgresRepository == null ? null : (id, requested) -> this.loadCommitted(postgresRepository, redisStorage, id, requested)
        );
    }

    private <EntityType extends Entity> Optional<EntityType> loadCommitted(final PostgresRepository<EntityType> repository, final RedisEntityStorage<EntityType> storage, final UUID id, final Set<Tier> tiers) {
        if (storage != null && tiers.contains(Tier.REDIS)) {
            if (!tiers.contains(Tier.POSTGRES)) {
                return storage.committed(id).map(VersionedEntity::getEntity);
            }

            try {
                return storage.committed(id).map(VersionedEntity::getEntity).or(() -> storage.loadCommitted(id, () -> repository.snapshot(id)));
            } catch (final RedisException | ConnectionException exception) {
                return repository.findById(id);
            }
        }

        return tiers.contains(Tier.POSTGRES) ? repository.findById(id) : Optional.empty();
    }

    private <EntityType extends Entity> Consumer<UUID> replication(final PostgresRepository<EntityType> repository, final RedisEntityStorage<EntityType> storage) {
        if (repository == null) {
            return null;
        }

        if (storage == null) {
            return _ -> {};
        }

        return id -> {
            try {
                storage.replicate(id, () -> repository.snapshot(id));
            } catch (final RuntimeException exception) {
                LOGGER.warn("Could not refresh Redis after a PostgreSQL commit for {}, {}", id, exception.getMessage());
            }
        };
    }

    private Stampede stampede(final Set<Tier> tiers) {
        if (this.marker == null || !tiers.contains(Tier.REDIS)) {
            return null;
        }

        return new Stampede(this.marker, this.settings.getMarkerLease(), this.settings.getMarkerTimeout());
    }

    private Function<Write, WriteResult> ordinaryAuthority(final Repository<?> repository, final Set<Tier> tiers) {
        if (tiers.contains(Tier.POSTGRES)) {
            return repository::apply;
        }

        if (tiers.contains(Tier.REDIS)) {
            return _ -> {
                throw new SchemaException("Ordinary writes on %s require POSTGRES when REDIS is enabled".formatted(repository.getTable()));
            };
        }

        return _ -> new WriteResult(0L, null);
    }

    private <EntityType extends Entity> Function<Write, WriteResult> authority(final Repository<EntityType> repository, final RedisEntityStorage<EntityType> storage, final Storage<UUID, EntityType> localStorage, final List<Property<?, ?>> properties, final Set<Tier> tiers, final BiFunction<UUID, Long, Optional<VersionedEntity<EntityType>>> recovery) {
        if (storage != null) {
            final RedisEntityWriter redisEntityWriter = new RedisEntityWriter(this.redisDriver, properties);

            final boolean durable = tiers.contains(Tier.POSTGRES);
            return write -> this.write(redisEntityWriter, storage, localStorage, recovery, write, durable);
        }

        if (!tiers.contains(Tier.POSTGRES)) {
            return _ -> new WriteResult(0L, null);
        }

        return repository::apply;
    }

    private <EntityType extends Entity> WriteResult write(final RedisEntityWriter writer, final RedisEntityStorage<EntityType> storage, final Storage<UUID, EntityType> localStorage, final BiFunction<UUID, Long, Optional<VersionedEntity<EntityType>>> recovery, final Write write, final boolean durable) {
        final UUID id = write.getKey().getId();
        final String path = storage.path(id);

        final String channel = RedisEntityStorage.channel(path);

        if (write.getKind() == WriteKind.DELETE) {
            final String token = durable && write instanceof final DeleteWrite deleteWrite ? deleteWrite.getDeletionToken() : null;
            writer.delete(path, channel, write.getExpectedVersion(), token);
            return new WriteResult(0L, null);
        }

        final WriteResult result = writer.apply(path, channel, write, this.settings.getEntityTtl());
        if (result.getVersion() != 0L || !durable || localStorage == null || !localStorage.contains(id)) {
            return result;
        }

        if (recovery.apply(id, write.getExpectedVersion()).isEmpty()) {
            return result;
        }

        return writer.apply(path, channel, write, this.settings.getEntityTtl());
    }

    private <EntityType extends Entity> BiFunction<UUID, Long, Optional<VersionedEntity<EntityType>>> recovery(final Repository<EntityType> repository, final RedisEntityStorage<EntityType> storage, final Set<Tier> tiers, final boolean buffered) {
        if (storage == null || !tiers.contains(Tier.POSTGRES)) {
            return (_, _) -> Optional.empty();
        }

        if (buffered) {
            return (id, version) -> storage.recover(id, version, () -> repository.findById(id));
        }

        final String tenant = this.tenant();
        return (id, version) -> this.recover(repository, storage, new EntityKey(repository.getTable(), tenant, id), version);
    }

    private <EntityType extends Entity> Optional<VersionedEntity<EntityType>> recover(final Repository<EntityType> repository, final RedisEntityStorage<EntityType> storage, final EntityKey key, final long version) {
        return storage.recover(key.getId(), version, () -> {
            this.flush.run();
            if (this.batchQueue != null && this.batchQueue.keys().contains(key)) {
                throw new VersionConflictException("Accepted writes for %s are still being persisted".formatted(key.getId()));
            }

            return repository.findById(key.getId());
        });
    }

    private Consumer<Write> bufferedPersistence(final Repository<?> repository) {
        return write -> {
            try {
                repository.apply(write);
            } finally {
                this.finishDelete(write);
            }
        };
    }

    public void finishDelete(final Write write) {
        if (!(write instanceof final DeleteWrite deleteWrite)) {
            return;
        }

        final EntityKey key = write.getKey();
        final String path = key.getTenant() == null ? "%s:%s".formatted(key.getTable(), key.getId()) : Tenant.of(key.getTenant()).key(key.getTable(), key.getId());
        try {
            RedisEntityStorage.finishDelete(this.redisDriver, path, deleteWrite.getDeletionToken());
        } catch (final RuntimeException exception) {
            LOGGER.warn("Could not clear the Redis deletion fence for {}, {}", key.getId(), exception.getMessage());
        }
    }

    private <EntityType extends Entity> BiConsumer<Collection<UUID>, Consumer<ChangeEvent>> subscriber(final String table, final RedisEntityStorage<EntityType> storage) {
        if (storage == null) {
            return (_, _) -> {};
        }

        return (ids, listener) -> this.redisDriver.subscribe(this.channels(storage, ids, table, listener));
    }

    private <EntityType extends Entity> Consumer<UUID> unsubscriber(final RedisEntityStorage<EntityType> storage) {
        if (storage == null) {
            return _ -> {};
        }

        return id -> this.redisDriver.unsubscribe(storage.channel(id));
    }

    private <EntityType extends Entity> LinkedHashMap<String, Consumer<String>> channels(final RedisEntityStorage<EntityType> storage, final Collection<UUID> ids, final String table, final Consumer<ChangeEvent> listener) {
        final LinkedHashMap<String, Consumer<String>> listenerMap = new LinkedHashMap<>();

        ids.forEach(id -> listenerMap.put(storage.channel(id), message -> this.accept(listener, table, id, message)));

        return listenerMap;
    }

    private <EntityType extends Entity> Function<UUID, Optional<VersionedEntity<EntityType>>> snapshot(final RedisEntityStorage<EntityType> storage) {
        if (storage == null) {
            return _ -> Optional.empty();
        }

        return storage::snapshot;
    }

    private <EntityType extends Entity> Function<Collection<UUID>, Map<UUID, VersionedEntity<EntityType>>> snapshots(final RedisEntityStorage<EntityType> storage) {
        if (storage == null) {
            return _ -> Collections.emptyMap();
        }

        return storage::snapshots;
    }

    private <EntityType extends Entity> ToLongFunction<UUID> version(final RedisEntityStorage<EntityType> storage) {
        if (storage == null) {
            return _ -> 0L;
        }

        return storage::version;
    }

    private <EntityType extends Entity> Function<Collection<UUID>, Map<UUID, Long>> versions(final RedisEntityStorage<EntityType> storage) {
        if (storage == null) {
            return _ -> Collections.emptyMap();
        }

        return storage::versions;
    }

    private <EntityType extends Entity> Consumer<List<EntityType>> refresher(final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap, final IndexStores indexStores, final boolean postgresFirst) {
        final Storage<UUID, EntityType> storage = storageMap.get(Tier.REDIS);

        if (storage == null) {
            return _ -> {};
        }

        final IndexUpdater updater = new IndexUpdater(indexStores);
        if (postgresFirst) {
            return updater::refresh;
        }

        return entities -> {
            storage.refreshAll(entities.stream().map(Entity::getId).collect(Collectors.toCollection(ArrayList::new)));
            updater.refresh(entities);
        };
    }

    private void accept(final Consumer<ChangeEvent> listener, final String table, final UUID id, final String message) {
        if (RedisEvents.origin(message).equals(this.redisDriver.getInstanceId())) {
            return;
        }

        listener.accept(RedisEvents.decode(new EntityKey(table, this.tenant(), id), message));
    }

    private String tenant() {
        return this.tenantScope.getTenant().map(Tenant::getName).orElse(null);
    }
}
