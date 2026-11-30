<h1 align="center">Database-Holder</h1>

<p align="center">DI holder beans, tracked writes, local retention, and remote changes.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
</p>

Database-Holder provides `EntityHolder<EntityType, RepositoryType>`. Each application holder owns a typed repository, a resolved tier set, runtime indexes, a version map and a local working set when LOCAL is enabled.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Creating a holder](#creating-a-holder)
- [Lookups and holding](#lookups-and-holding)
- [Writing entities](#writing-entities)
- [Remote events and refresh](#remote-events-and-refresh)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Type | Responsibility |
| --- | --- |
| EntityHolder | Holding, reads, writes, index updates and asynchronous reload |
| HolderContext | Resolved storage, repository, callbacks and timing |
| HolderContextFactory | Per-holder context creation and registration |
| EntityWriter | Changes, authority/persistence dispatch and versions |
| EventApplier | Remote consecutive-version application and gap detection |
| HoldRefresher | Refresh expiry for held Redis entities/indexes |

## Creating a holder

A container constructs holders as ordinary beans. Pass the repository, factory, holder tier set and declaration classes to the superclass. Package declarations/imports are omitted.

```java
public final class ExampleHolder extends EntityHolder<ExampleEntity, ExampleRepository> {

    public ExampleHolder(final ExampleRepository exampleRepository, final HolderContextFactory holderContextFactory) {
        super(ExampleEntity.class, exampleRepository, holderContextFactory, Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES), ExampleProperty.class, ExampleIndex.class);
    }
}
```

Declarations initialize before factory.create(repository, tiers). The constructor then registers the holder. getRepository() retains the concrete repository type. Core's factory intersects the requested tiers with database-level enabled tiers.

## Lookups and holding

get(id) checks resolved tiers; get(id, tiers) requests a specific set. getByProperty uses a matching unique index if one exists. On an index miss it skips the held scan and queries PostgreSQL when enabled, warming indexes from the result. Without a matching index it scans held entities before SQL.

getByIndex and getAllByIndex have no SQL fallback. Grouped results omit IDs whose entity lookup returns empty; this does not remove the stale index member. hold loads, inserts into Local when present, indexes and subscribes. holdAll queries every row and takes each. getHeld returns a list snapshot of Local values. Without LOCAL, holds is false and getHeld is empty, although take still creates index entries and a subscription. take initializes the writer version from the context version callback before indexing and subscribing.

`release` unindexes by UUID, removes any Local entry and unsubscribes. It clears a live tracked version and retains a delete marker. Holders without LOCAL still use UUID-based index and subscription cleanup.

## Writing entities

Ordinary Core holders load the entity and its tracked version from PostgreSQL on `hold(id)`. Dedicated stats holders use a Redis snapshot when available. With POSTGRES enabled, `holdAll` reads the repository, obtains versions for the loaded IDs and submits their subscriptions as one collection. With bounded LOCAL storage, Core wires eviction to release the ID.

`save` produces SET changes for persistent properties. `set` and `update` write one property. The writer uses 256 stripes, calls the authority before assigning a local property and uses the returned version to decide whether to apply the result. Ordinary Core holders with POSTGRES commit there before updating the held entity, indexes and any Redis cache.

With [PostgreSQL-first operation](../Database-Core/README.md#postgresql-first-operation), pass the property and its new value to `update` without editing the held entity first. The setter runs after PostgreSQL commits, then Core updates Redis and publishes the refresh notification. The optional success and error callbacks run on the calling thread.

The [buffered stats holder constructor](../README.md#buffered-gameplay-counters) enables `incrementBuffered(id, property, delta)` for registered persistent, unconverted `Long` properties. The row must be held. The caller gets an immediate local update when the delta is accepted. Pending deltas from a released row can still flush. A delete discards pending deltas when the holder observes it, and the SQL batch updates existing rows only.

Use unconverted `Long` properties for counters. `increment` and `decrement` return the new value. `decrementIfAtLeast(entity, property, delta, floor)` returns whether the authority accepted the debit. It accepts a result equal to the floor. A refusal keeps the Java property unchanged and produces no persistence write. In the Redis path, an accepted debit publishes and persists as a negative increment.

A plain `get` leaves tracking alone. On dedicated stats holders, hold and reload read the Redis hash version when available. If the hash is missing, Core can recover a locally held entity from PostgreSQL and retry the Redis write. Writes to entities that cannot be recovered produce a version conflict. A stats-holder delete marker rejects later writes on the deleted entity. A successful SAVE can recreate it.

`delete` calls the authority and releases the ID. `reindex` updates runtime keys. Use direct setters to construct values before a full save.

## Remote events and refresh

Core filters own-origin messages. The holder processes events per UUID and can process different UUIDs in parallel. On dedicated stats holders, the next version applies SET and INCREMENT changes and refreshes runtime index keys. Duplicate UPDATE versions are ignored. DELETE evicts the held object, unindexes the ID and leaves a delete marker before version checks for other write kinds.

On stats holders, a version gap, a failed event application or a SAVE at or below the tracked version queues a reload. The reload checks that the ID is still held and reads the Redis entity and version in one snapshot. On a miss, it attempts recovery and releases the ID if recovery finds no entity. It installs the result only if the tracked version has stayed the same.

`HoldRefresher` runs on a daemon scheduler. For stats holders it batches Redis entity expiry refreshes. `close()` stops the refresher and shuts down both event and refetch executors. Core closes its registered holders during shutdown.

In PostgreSQL-first mode, Redis events trigger a PostgreSQL refresh of the held object. The refresher also checks held entities against PostgreSQL to catch missed notifications. Redis entity keys retain their own expiry.

## Installation and build

Compile dependencies: Database-Batch, Database-Index and Database-Lookup. The parent also supplies SLF4J and provided Lombok. Test-only dependencies do not become part of the runtime.

```xml
<dependency>
    <groupId>me.trae.foundation.database</groupId>
    <artifactId>Database-Holder</artifactId>
    <version>1.0-SNAPSHOT</version>
</dependency>
```

From the repository root, using JDK 25 and Maven:

```shell
mvn -pl Database/Database-Holder -am install
```

See the [Database guide](../README.md) for generic examples and test commands. Return to [Foundation](../../README.md).
