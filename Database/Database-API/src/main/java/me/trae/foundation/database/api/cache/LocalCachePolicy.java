package me.trae.foundation.database.api.cache;

/**
 * Defines how entities are admitted, retained, and evicted from the LOCAL cache.
 * This policy applies only when LOCAL is used as a non-authoritative storage tier.
 */
public enum LocalCachePolicy {

    /**
     * Automatically caches entities on retrieval and expires them after
     * a configurable period of inactivity. Each access refreshes the
     * expiration period. Explicit pinning is not supported.
     */
    AUTOMATIC,

    /**
     * Only caches explicitly pinned entities. Pinned entities do not expire
     * through inactivity and are immediately evicted when unpinned.
     */
    MANUAL,

    /**
     * Combines automatic caching with explicit pinning. Unpinned entities
     * expire after a configurable period of inactivity, while pinned entities
     * are exempt from expiration. Unpinning starts a fresh expiration period.
     */
    HYBRID
}