package me.trae.foundation.database.api.coherence;

/**
 * Defines how cached entity state is kept consistent within and across JVM instances.
 */
public enum CoherenceScope {

    /**
     * Maintains cache consistency within the current JVM without
     * cross-instance invalidation or distributed cache validation.
     */
    STANDALONE,

    /**
     * Maintains cache consistency across JVM instances using Redis
     * invalidation notifications and distributed cache validation.
     * Requires the REDIS storage tier.
     */
    DISTRIBUTED
}