package me.trae.foundation.database.lookup;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.concurrency.InFlight;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

@AllArgsConstructor
@Getter
public final class EntityLookup<EntityType extends Entity> {

    private final InFlight<UUID, Optional<EntityType>> loads = new InFlight<>();

    private final Set<Tier> tiers;
    private final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap;
    private final Repository<EntityType> repository;
    private final InFlight<String, Optional<EntityType>> inFlight;
    private final LoadGuard<EntityType> guard;
    private final Backfill<EntityType> backfill;
    private final BiFunction<UUID, Set<Tier>, Optional<EntityType>> loader;

    public EntityLookup(final Set<Tier> tiers, final LinkedHashMap<Tier, Storage<UUID, EntityType>> storageMap, final Repository<EntityType> repository, final InFlight<String, Optional<EntityType>> inFlight, final LoadGuard<EntityType> guard, final Backfill<EntityType> backfill) {
        this(tiers, storageMap, repository, inFlight, guard, backfill, null);
    }

    public Optional<EntityType> find(final UUID id, final Set<Tier> tiers) {
        if (!this.tiers.containsAll(tiers)) {
            final Set<Tier> resolved = EnumSet.noneOf(Tier.class);
            resolved.addAll(this.tiers);
            resolved.retainAll(tiers);

            return this.find(id, resolved);
        }

        return this.get(Tier.LOCAL, id, tiers).or(() -> this.inFlight.get(id + ":" + tiers, () -> this.load(id, tiers)));
    }

    public Optional<EntityType> find(final UUID id) {
        return this.get(Tier.LOCAL, id, this.tiers).or(() -> this.loads.get(id, () -> this.load(id, this.tiers)));
    }

    private Optional<EntityType> load(final UUID id, final Set<Tier> tiers) {
        if (this.loader != null) {
            return this.loader.apply(id, tiers);
        }

        if (!tiers.contains(Tier.POSTGRES)) {
            return this.get(Tier.REDIS, id, tiers);
        }

        return this.get(Tier.REDIS, id, tiers).or(() -> this.guard.load(id, () -> this.query(id, tiers)));
    }

    private Optional<EntityType> query(final UUID id, final Set<Tier> tiers) {
        if (!tiers.contains(Tier.POSTGRES)) {
            return Optional.empty();
        }

        return this.backfill.load(id, tiers, () -> this.repository.findById(id));
    }

    private Optional<EntityType> get(final Tier tier, final UUID id, final Set<Tier> tiers) {
        if (!tiers.contains(tier)) {
            return Optional.empty();
        }

        return Optional.ofNullable(this.storageMap.get(tier)).flatMap(storage -> storage.get(id));
    }
}
