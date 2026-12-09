<h1 align="center">Database-Engine</h1>

<p align="center">The orchestration layer for typed Holders, cache coherence, property indexes, and write recovery.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
</p>

Database-Engine turns the Database-API contracts into a working entity lifecycle. It selects authoritative storage, coordinates caches and indexes, and applies the concurrency and persistence guarantees supplied by each backend.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Storage orchestration](#storage-orchestration)
- [Coherence and concurrency](#coherence-and-concurrency)
- [Properties and indexes](#properties-and-indexes)
- [Recovery](#recovery)
- [Numerical mutations](#numerical-mutations)
- [Usage](#usage)
- [Benchmark results](#benchmark-results)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Class | Responsibility |
| --- | --- |
| [`DatabaseEngine`](src/main/java/me/trae/foundation/database/engine/DatabaseEngine.java) | Owns tenant identity and registers one Holder per entity class and namespace. |
| [`EntityHolder<E>`](src/main/java/me/trae/foundation/database/engine/holder/EntityHolder.java) | Implements entity mutations, reads, index lookup, cache population, and recovery. |
| [`StorageRegistry`](src/main/java/me/trae/foundation/database/engine/registry/StorageRegistry.java) | Discovers one `StorageProvider` per tier through `ServiceLoader`. |
| [`PropertyRegistry<E>`](src/main/java/me/trae/foundation/database/engine/registry/PropertyRegistry.java) | Validates static property declarations, constructs copies, and computes changes. |
| [`IndexRegistry<E>`](src/main/java/me/trae/foundation/database/engine/registry/IndexRegistry.java) | Coordinates LOCAL and REDIS group membership, unique ownership, rollback, and Redis reservation repair. |
| [`PinSnapshotRegistry`](src/main/java/me/trae/foundation/database/engine/registry/PinSnapshotRegistry.java) | Tracks pinnable snapshots by identity and retires registrations on invalidation or verified replacement. |

## Storage orchestration

| Operation | Ordering and behavior |
| --- | --- |
| Select authority | POSTGRES, then REDIS, then LOCAL, choosing the first assigned tier. |
| Read by ID | LOCAL, then REDIS, then POSTGRES, within the requested tiers. The fetch path populates earlier requested tiers after a hit. Distributed LOCAL hits also check Redis. |
| Find one by property | Check eligible tiers in read order and verify a returned entity against the queried value. |
| Find all by property | Query PostgreSQL once when it is requested and the property is persistent. Batch eligible `MEMORY` reconstruction and return copies without filling the caches. For cache index searches, combine matching entities by UUID and verify candidates. |
| Save, update, delete | Reserve new unique ownership where applicable, mutate the authoritative store, then reconcile assigned caches. Before a PostgreSQL insert, persistent update, or delete, evict cached entity state and publish invalidation when enabled. |

An ID lookup that misses all requested tiers can return empty after checking the authoritative tier. A cache-only miss raises an error when it cannot establish absence. Provider discovery happens at Engine construction. Register the Holder after initializing its remote providers.

## Coherence and concurrency

`STANDALONE` serves a LOCAL hit directly and opens no coherence subscription. `DISTRIBUTED` requires REDIS and tracks interest per entity across cache policies. Its point-read path acknowledges required subscriptions before reading. Active reads, cached entries, pins, and live pinnable snapshots retain interest. The cache expiration scheduler checks for unused subscriptions even when no LOCAL entry expires. An update invalidates LOCAL data and its indexes while preserving the pin. A deletion clears the pin too.

For PostgreSQL-backed bulk reads that can return pinnable snapshots, a temporary namespace subscription covers the period before the matching IDs are known. The Holder acknowledges the batched entity subscriptions before releasing the namespace subscription. A received bulk invalidation retires the affected snapshot registration. Pub/Sub can lose events during a disconnect. Distributed LOCAL ID hits check Redis, evict a detected stale entry, and continue through the requested tiers when Redis has no entity.

For eligible `MANUAL` and `HYBRID` caches, the Holder registers a verified Redis replacement by identity and retires earlier point and bulk registrations. A received invalidation can retire the read token before replacement registration, leaving the overlapping read's snapshot ineligible to install into LOCAL. The focused checks verified stale rejection, successful fresh pinning, and zero Redis commands or PostgreSQL checkouts during the pin attempts. [Snapshot replacement verification](../TEST.md#focused-snapshot-replacement-recheck).

Redis subscription commands and interest reference counts are serialized on the channel monitor. Pruning checks LOCAL and the snapshot registry in that order. Incoming point callbacks update LOCAL and the registry without acquiring the channel monitor. Bulk callbacks only retire bulk registrations. On graceful shutdown, the Engine flushes buffered mutations before closing registered Holders' coherence connections. [Targeted coherence verification](../TEST.md#targeted-redis-coherence).

`InFlight` coalesces overlapping ID fetches by ID and requested tiers. `KeyLock` serializes coordinated work per entity ID within a Holder. These operations acquire a Redis lease when REDIS is assigned. With POSTGRES also assigned, the advisory lock wraps the Redis operation. Tenant configuration is passed to the stores, indexes, and Redis namespace used by distributed coordination.

## Properties and indexes

The Engine reads accessible static property definitions and requires a one-argument `UUID` constructor on classes that implement `Entity`. The class owns its UUID and exposes it through `getId()`. The Engine copies supported arrays and nested collections recursively and uses converter round-trips for declared converted fields. Change detection compares nested contents and converter output. Reads return copies of registered state. PostgreSQL receives only changed persistent properties, and its revision guards reject conflicting modifications.

The typed collection factories provide component metadata for storage and condition validation. The Engine can detach supported custom objects via a Jackson round trip, including when they occur as collection elements or map keys or values. The mapping must recreate the detached application state. Use a property-level `ValueConverter` when the Java state requires a different representation. PostgreSQL query results can reuse freshly decoded JSONB objects in their detached snapshots. PostgreSQL uses the converter's stored type for converted properties. [Property contracts](../Database-API/README.md#entities-and-properties) · [PostgreSQL mappings](../Database-Postgres/README.md#property-mapping).

`IndexRegistry` coordinates unique and group cache indexes using converter-derived keys and content-based LOCAL binary keys. These are Engine-level guarantees layered over provider operations. PostgreSQL builds its own indexes from `IndexType`. `MEMORY` fields stay outside PostgreSQL and follow the same cache lifetime as other properties. Reconstruction favors live Redis data and checks valid LOCAL data as a standalone fallback. When neither source is eligible, the fields keep their entity defaults. Reconstruction does not refresh cache deadlines.

Explicit property and condition queries can search one cache without fetching entities from other tiers. LOCAL searches use currently visible entries and subscription invalidations. The existing cross-tier verification used by distributed ID reads remains on the ID path. If both caches are requested, the Engine evaluates the Redis version of overlapping UUIDs and uses LOCAL for the remaining UUIDs. PostgreSQL filters and orders persistent rows in one select when the requested query uses only persisted fields. The bulk retrieval path reconstructs available MEMORY fields and registers pinnable snapshots. Explicit POSTGRES-only queries omit cache reconstruction. [Tier capabilities](../INSTALLATION.md#queries).

## Recovery

When a persistent insert or update fails, the Engine attempts to release newly reserved unique values. When a recoverable Redis reservation conflict occurs, the Engine releases the requesting entity's operation, locks the recorded owner, and checks current data before conditionally releasing stale ownership. A `MEMORY` reservation follows its live cache value and can be released after expiration. Persistent properties retain their existing ownership guarantees when PostgreSQL relies on the Redis reservation for uniqueness.

LOCAL and Redis can expire independently. If Redis releases a temporary unique value while LOCAL still has a live owner, LOCAL keeps its index and skips caching the conflicting entity. The Redis and PostgreSQL operation can still succeed. Existing pins retain their normal LOCAL behavior.

When an update has no live Redis copy of a PostgreSQL-backed entity, the Engine reserves its unique `MEMORY` values in Redis before attempting a persistent write, even when those values are unchanged. If a different live entity owns the value, the update fails before writing PostgreSQL or reconciling the caches. Updates with a live Redis snapshot keep the unchanged-value fast path. [Focused reservation verification](../TEST.md#focused-memory-reservation-partial-commit-correction).

Mutation retries are bounded by the number of indexed properties. A prepared update carries the application's changes across recovery, and its snapshot and revision are checked before reuse. This preserves single execution of the mutation consumer even when the Engine retries reservation recovery. A changed snapshot or revision ends recovery with a conflict. In the crash test, PostgreSQL committed the updated entity before the writer halted. A second engine read the committed data, repopulated Redis, and reclaimed the stale unique value.

When both Redis and PostgreSQL participate, PostgreSQL can retry a connection-class failure once before entering the guarded supplier. The retry cannot replay an application mutation or a supplier that already started. A later Redis failure can still follow a successful PostgreSQL commit. [PostgreSQL recovery verification](../TEST.md#postgresql-recovery-and-lifecycle).

## Numerical mutations

Immediate numerical mutations delegate to the normal update path. Buffered submissions use a per-Holder registry that combines deltas by UUID and property. A direct or registered Holder joins the Engine scheduler during construction. Each flush applies one group of deltas for a drained entity through the ordinary update path. A failed drain retains its deltas and cause, and further submissions for that UUID wait behind the failure while other entities and Holders continue.

Use `getFailedBufferedMutations()` to inspect failures and `resolveBufferedMutationFailure(id, committed)` only after confirming the authoritative outcome. Boolean `false` restores confirmed uncommitted deltas into the pending state. Boolean `true` removes a confirmed committed failure without replaying it. The buffer is JVM-local and reads expose stored state. Shutdown closes buffered admission before the final drain. Leave drivers open until that drain and any required resolution finish. [Installation guide](../INSTALLATION.md#numerical-mutations) · [Round Seven fix verification](../TEST.md#round-seven-fix-verification).

Holder construction calls `Database.requireOpen()` under the same monitor that the Engine uses to close admission. The recheck verified both orderings: construction admitted first finishes registering, and shutdown admitted first rejects waiting construction before storage or Pub/Sub setup. All 105 Engine and cross-module cases also passed in the later Windows Unified run. The corrected lifecycle fixture closed Engines before their drivers and verified per-cycle scheduler and backend cleanup. [Unified lifecycle recheck](../TEST.md#u-01-shutdown-admission-recheck).

The reconstructed early-round suites verify CRUD, unique ownership, group membership, and `MEMORY` behavior for every valid tier and coherence combination under both tenant scopes. A cache-only ID miss raises when the request excludes the authoritative tier. The new suite checks that authoritative reads confirm rejected and deleted IDs are absent. [Reconstructed coverage](../TEST.md#reconstructed-results).

## Usage

The [distributed profile](../INSTALLATION.md#local-redis-and-postgres-distributed) opens the drivers and registers `AccountHolder` with `database`. While the drivers are open, create an entity with ordinary setters and make later changes inside `update()`.

```java
final Holder<Account> accounts = database.getHolder(Account.class);
final Account account = new Account(UUID.randomUUID());

account.setEmail("alice@example.com");
account.setDisplayName("Alice");
account.setReference(UUID.randomUUID());

accounts.save(account, () -> System.out.println("Account created"), Throwable::printStackTrace);

accounts.update(account, entity -> entity.setCoordinate(new Coordinate(100.0, 64.0, 200.0)), () -> System.out.println("Coordinate updated"), Throwable::printStackTrace);
```

Here `update()` uses the UUID to load the current authoritative snapshot after acquiring the applicable locks. The consumer changes a working copy. The Engine detects the delta, applies converters internally, checks the PostgreSQL revision, and reconciles indexes and caches. Use the success callback for actions that depend on the update completing. The working copy needs no caller rollback on failure. Application side effects in the consumer are outside the Engine's rollback scope, and a PostgreSQL commit can precede a reported Redis failure. See [entity operations](../INSTALLATION.md#entity-operations) for the callback contract.

## Benchmark results

Round-four distributed profiles used two engines over loopback, with eight pooled PostgreSQL connections in total. The following results are from the 1,000-worker phases.

| Workload | Operations/sec | P99 latency |
| --- | ---: | ---: |
| Warm ID read | 70,016 | 22.4 ms |
| Cold ID read | 871 | 1,991.7 ms |
| Redis index lookup | 1,753 | 646.2 ms |
| Indexed update | 371 | 2,664.1 ms |
| Create | 377 | 2,609.1 ms |
| Delete | 515 | 1,925.3 ms |

The [historical benchmark tables](../TEST.md#benchmark-results) show all worker counts and pool utilization.

In round five's controlled R3/R4 comparison, 1,000-worker median warm-read throughput was 85,099.91 and 90,074.70 ops/sec respectively. At one worker it was 2,161.37 and 1,951.16 ops/sec. The observed throughput ranges overlapped at both worker counts, and the historical slowdown did not reproduce. R4 allocated more per read at both worker counts. [Controlled benchmark, raw runs, and JFR evidence](../TEST.md#round-five-controlled-warm-read-comparison).

The earlier Windows recovery recheck measured a Unified warm-read median of 161,441.95 ops/sec at 1,000 workers. Its bounded Ultimate soak ran for 180.08 seconds at 499.76 ops/sec and reconciled 17,999 committed increments. In the later cache campaign, the 32-match group lookup used one PostgreSQL checkout instead of 33, and the 2,000-entity group lookup averaged 12.97 ms at one worker. [Earlier recovery measurements](../TEST.md#post-fix-performance) · [Cache campaign measurements](../TEST.md#windows-cache-and-bulk-retrieval-campaign).

## Installation and build

Use `me.trae.foundation.database:Database-Engine:1.0-SNAPSHOT`. It pulls in Database-API and Database-Concurrency. Add the LOCAL, REDIS, and POSTGRES libraries for the assigned tiers.

**Verified results.** 105/105 Engine and cross-module cases passed in the reported Windows post-fix Unified run. The historical Round Five result was 56/56 and 10/10, including 48 cross-module integration cases. Its four new tests verified that concurrent updates through a stale caller preserve both committed changes, rejected working copies stay invisible to peer readers, an update and delete coordinate through an advisory lock, and indexed mutations succeed after repeated backend connection interruptions. All prior Engine coverage passed. [Round-five integration tests](../TEST.md#round-five-integration-tests).

A separate three-minute workload independently reconciled 2,000 authoritative entities and all 1,401 acknowledged increments. Over 20 churn cycles the entity stores, indexes, and coordination entries returned to their asserted baselines. Ten initialization and shutdown cycles returned backend connections to their observer baselines. [Retention and lifecycle evidence](../TEST.md#round-five-retention-and-resource-lifecycle).

Return to the [Database guide](../README.md), follow the [central installation guide](../INSTALLATION.md), or review [tests and benchmarks](../TEST.md).
