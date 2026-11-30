<h1 align="center">Database-Core</h1>

<p align="center">Database instances, per-holder contexts, and persistence lifecycle.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
</p>

Database-Core assembles PostgreSQL repositories, entity holders, Local storage, Redis, indexes and batching. Holders are application beans; their constructors use Core's HolderContextFactory to create their context and register themselves. Core has no runtime dependency on a DI container.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Construction and registration](#construction-and-registration)
- [Per-holder tiers](#per-holder-tiers)
- [Settings](#settings)
- [Read and write paths](#read-and-write-paths)
- [Lifecycle](#lifecycle)
- [Tenants and packaging](#tenants-and-packaging)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Type | Responsibility |
| --- | --- |
| `CoreDatabase` | Drivers, instance tenant, schema and scheduler lifecycle |
| `DatabaseSettings` | Enabled tiers, tenant and durations |
| `ContextFactory` | HolderContextFactory implementation and holder registration |
| `EntityRegistry` | Entity-class lookup and table-based write dispatch |
| `NamespaceFactory` | Entity/index namespaces and tenant prefixes |
| `EntityPayloadConverter`, `UuidConverter` | Shared-load payloads and index UUID conversion |

## Construction and registration

Construct `CoreDatabase(settings, postgresDriver, redisDriver)`. Redis may be null. Core creates its TenantScope from settings. Use coreDatabase.getTenantScope() for repositories and coreDatabase.getContextFactory() for holders.

A DI container constructs each repository and holder before coreDatabase.start(). The holder constructor loads declaration classes, creates its context with its own tier set and registers through the factory. There is no separate CoreDatabase.register(...) operation.

```java
final ExampleRepository exampleRepository = new ExampleRepository(postgresDriver, coreDatabase.getTenantScope());
final ExampleHolder exampleHolder = new ExampleHolder(exampleRepository, coreDatabase.getContextFactory());
```

The [holder guide](../Database-Holder/README.md#creating-a-holder) defines the holder shape. DI providers should expose these same repository, scope and factory objects, with one lifecycle owner starting Core after bean construction.

The registry stores one holder/repository per entity class and one repository per table. Registering the same class or table again replaces those entries. Independent database instances have independent registries.

## Per-holder tiers

ContextFactory intersects the holder's tier set with DatabaseSettings.tiers. Database settings enable available tiers; the holder chooses which of them to use.

| Holder tiers | Default behavior |
| --- | --- |
| LOCAL, POSTGRES | Local retention and synchronous PostgreSQL writes |
| REDIS, POSTGRES | Redis-first reads, synchronous PostgreSQL writes and Redis cache refresh |
| LOCAL, REDIS, POSTGRES | Local working set, synchronous PostgreSQL writes and Redis notifications |
| REDIS | Read-only access to the committed Redis cache |

Database settings control the available storage providers. Redis storage requires a Redis driver. Core connects PostgreSQL at startup. For a Spring `MULTI_INSTANCE` holder with shared entity storage, use `Set.of(Tier.REDIS, Tier.POSTGRES)`. The holder resolves IDs through Redis and PostgreSQL and has no Local entity store.

## Settings

DatabaseSettings accepts these arguments.

| Argument | Use |
| --- | --- |
| tiers | Available tiers intersected with each holder's set |
| tenant | Instance tenant; null/blank means no tenant |
| entityTtl | Redis entity and unique-index expiry |
| refreshInterval | Held-entry expiry refresh |
| batchInterval | PostgreSQL queue flush |
| markerLease | Shared-load claim duration |
| markerTimeout | Shared-load wait before direct fallback |
| localTtl | Local entity lifetime. Duration.ZERO disables expiry |
| localLimit | Local entity capacity. Zero disables the capacity limit |
| batchLimit | Batch size threshold |

Use positive scheduler intervals and a positive Redis TTL longer than refreshInterval. Zero TTL skips expiry on puts but refresh still calls PEXPIRE with zero. Settings do not validate these combinations.

## Read and write paths

ID lookup checks LOCAL, REDIS and POSTGRES in that order for the enabled tiers. Repository results can backfill Redis and an existing local hold. `InFlight` shares simultaneous reads for the same UUID and requested tiers in the holder. `ContextFactory` supplies shared `Stampede` coordination when the resolved holder has REDIS and a marker is available. With no `Stampede`, `LoadGuard` calls the repository loader directly.

Ordinary holders with POSTGRES write through the repository. When REDIS is enabled, Core publishes a refresh notification after the local update and filters messages originating from its own driver. Explicit read-tier requests are limited to the holder's enabled tiers. The local capacity limit applies to entity storage. Index stores are unbounded.

### PostgreSQL-first operation

PostgreSQL is the write authority for ordinary holders with the POSTGRES tier. Property writes require persistent properties. Call `holder.update(entity, property, value, onSuccess, onError)` or use the three-argument form to receive write exceptions directly. Both are synchronous. In Minecraft, submit database work to your scheduler's async executor and schedule game-state work on the appropriate game thread.

After PostgreSQL confirms a write, Core updates the local entity before refreshing the Redis hash. Redis atomically installs the snapshot or removes the deleted entry and publishes the refresh notification. A cache refresh that loses its claim to a newer write cannot put its older snapshot back. Other instances reload held entities from PostgreSQL. They also reconcile held entities periodically to recover from missed notifications. Redis entries expire even while held, and cache misses load from PostgreSQL. A zero entity TTL uses the refresh interval for committed Redis entries.

This mode uses Redis keys with a `:committed` namespace and leaves the legacy PostgreSQL batch scheduler idle. Core limits the wait for a PostgreSQL pool connection to 500 ms. Finish legacy batches and switch all writers for the same tables together. Redis failures after commit leave the PostgreSQL result successful. The error callback means the write was rejected or PostgreSQL could not confirm the outcome. A reply lost after commit can leave the outcome unknown.

### Buffered counter operation

An [opt-in stats holder](../README.md#buffered-gameplay-counters) uses the same runtime as PostgreSQL-first holders. It requires LOCAL, REDIS and POSTGRES, a Redis driver and a `PostgresRepository`. Give the stats holder its own table and use the same configuration on each instance sharing that table.

The holder's constructor supplies its flush interval and pending-ID limit. A new ID is rejected when the limit is reached, while an already pending ID can keep accumulating deltas. The worker publishes coalesced increments through Redis and writes update-only PostgreSQL batches. Failed or unconfirmed PostgreSQL batches are discarded. These batches use no commit receipts. On normal shutdown, Core gives the holder up to five seconds for a final flush.

On dedicated stats holders, `save`, `update`, and `delete` use Redis as the write authority and persist to PostgreSQL synchronously. Use `incrementBuffered` for active counters. Runtime indexes for stats holders use local storage. Define indexes for fields that are maintained by ordinary operations.

## Lifecycle

`start()` connects drivers, applies registered repository DDL and starts the holder refreshers. Construct holders before startup to register their schemas and refreshers.

`stop()` is idempotent. It closes admission to the write gate and waits up to five seconds for admitted operations before closing holders. Each holder gives its event and refetch workers a shared five-second deadline before interrupting them and cancelling queued tasks. Construct a new runtime for a new lifecycle.

`isReady()` checks driver connection state. The application owns startup failure cleanup.

## Tenants and packaging

Core derives TenantScope from DatabaseSettings.tenant. Entity and index namespaces use that tenant at context creation; write keys capture it too. Repository reads resolve their supplied scope per call.

Use one fixed tenant per Core instance. Changing the scope around an existing holder does not rebuild its namespace or captured write tenant. Shared-load keys include tenant, table and UUID. They resolve the active tenant at lookup time, while entity namespaces are captured when the holder is constructed. New tenanted SQL tables use a composite (tenant, id) primary key; old schemas require an explicit migration.

Depend on Core at compile scope when wiring refers to implementation classes. Core contains no service descriptor or automatic bean scanning; use the application's DI container.

## Installation and build

Compile dependencies: Database-Holder, Database-Local, Database-Postgres and Database-Redis. The parent also supplies SLF4J and provided Lombok. Test-only dependencies do not become part of the runtime.

```xml
<dependency>
    <groupId>me.trae.foundation.database</groupId>
    <artifactId>Database-Core</artifactId>
    <version>1.0-SNAPSHOT</version>
</dependency>
```

From the repository root, using JDK 25 and Maven:

```shell
mvn -pl Database/Database-Core -am install
```

See the [Database guide](../README.md) for generic examples and test commands. Return to [Foundation](../../README.md).
