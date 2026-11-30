package me.trae.foundation.database.core.settings;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.tier.Tier;

import java.time.Duration;
import java.util.Set;

@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
public final class DatabaseSettings {

    private final Set<Tier> tiers;
    private final String tenant;
    private final Duration entityTtl, refreshInterval, batchInterval, markerLease, markerTimeout, localTtl;
    private final int localLimit, batchLimit;
    private final boolean postgresFirst;

    public DatabaseSettings(final Set<Tier> tiers, final String tenant, final Duration entityTtl, final Duration refreshInterval, final Duration batchInterval, final Duration markerLease, final Duration markerTimeout, final Duration localTtl, final int localLimit, final int batchLimit) {
        this(
                tiers,
                tenant,
                entityTtl,
                refreshInterval,
                batchInterval,
                markerLease,
                markerTimeout,
                localTtl,
                localLimit,
                batchLimit,
                true
        );
    }

    public DatabaseSettings withPostgresFirst() {
        return new DatabaseSettings(
                this.tiers,
                this.tenant,
                this.entityTtl,
                this.refreshInterval,
                this.batchInterval,
                this.markerLease,
                this.markerTimeout,
                this.localTtl,
                this.localLimit,
                this.batchLimit,
                true
        );
    }
}
