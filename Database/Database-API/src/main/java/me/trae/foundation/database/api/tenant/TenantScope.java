package me.trae.foundation.database.api.tenant;

/**
 * Defines whether backend storage and indexes are isolated by tenant
 * or shared across tenants.
 */
public enum TenantScope {

    /**
     * Isolates entity data and indexes by tenant, preventing access
     * to another tenant's stored entities through the same Holder.
     */
    ISOLATED,

    /**
     * Shares entity data and indexes across tenants without
     * tenant-specific storage partitioning.
     */
    SHARED
}