<h1 align="center">Database-Redis</h1>

<p align="center">Redis-backed entity storage, atomic index ownership, token-fenced writes, and cross-instance invalidation.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://redis.io/"><img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white"></a>
</p>

Database-Redis supplies the REDIS tier and the Engine's distributed coordination backend. Redis can hold authoritative entity data or cache PostgreSQL entities. The provider ships a `ServiceLoader` descriptor and implements `DistributedStorageProvider`.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Storage and serialization](#storage-and-serialization)
- [Atomic index operations](#atomic-index-operations)
- [Leases and write fencing](#leases-and-write-fencing)
- [Pub/Sub and tenant namespaces](#pubsub-and-tenant-namespaces)
- [Driver lifecycle](#driver-lifecycle)
- [Usage](#usage)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Class | Responsibility |
| --- | --- |
| [`RedisDriver`](src/main/java/me/trae/foundation/database/redis/driver/RedisDriver.java) | Owns the Lettuce client, synchronous command connection, Pub/Sub connections, and thread-local lock context. |
| [`RedisStorageProvider`](src/main/java/me/trae/foundation/database/redis/storage/RedisStorageProvider.java) | Builds namespaced stores, establishes leases, and opens coherence channels. |
| [`RedisCoherenceChannel`](src/main/java/me/trae/foundation/database/redis/coherence/RedisCoherenceChannel.java) | Tracks entity subscriptions, temporary bulk listeners, and targeted update and deletion delivery. |
| [`RedisStorage`](src/main/java/me/trae/foundation/database/redis/storage/RedisStorage.java) | Stores keys and encoded values in namespaced Redis hashes. |
| [`RedisIndexStorage`](src/main/java/me/trae/foundation/database/redis/storage/RedisIndexStorage.java) | Uses Redis sets for group membership. |
| [`RedisEntityCodec`](src/main/java/me/trae/foundation/database/redis/codec/RedisEntityCodec.java) | Encodes the UUID exposed by `Entity.getId()` and declared properties, then reconstructs entities through their UUID constructor. |
| [`RedisScript`](src/main/java/me/trae/foundation/database/redis/script/RedisScript.java) | Caches the Lua digest, executes by SHA, and falls back to the script body after `NOSCRIPT`. |

## Storage and serialization

`RedisStorage` encodes hash fields with Kryo and URL-safe Base64. An unguarded bulk write uses one hash command, and bulk reads use `HMGET`. Guarded bulk changes apply the token check per entry.

PostgreSQL-backed Redis caches use sliding expiration for all entities, including those with `MEMORY` properties. A live Redis copy carries these values between JVMs. For bulk reconstruction, the Engine checks deadlines within the batched `HMGET` without refreshing them. Authoritative Redis storage retains its normal lifetime. The Windows campaign verified default expiry, backlog cleanup, and restart recovery under the earlier contract. [Cache and bulk retrieval evidence](../TEST.md#windows-cache-and-bulk-retrieval-campaign).

Entity storage encodes the UUID and declared properties in a deterministic property-name order. The entity-aware decoder reconstructs the entity through its UUID constructor. `RedisCodec` explicitly serializes UUIDs as two longs for Java 25 compatibility, so ordinary UUID properties need no converter. Other encoded values use Kryo's class-and-object serialization. Holder properties must also satisfy the Engine's copying rules. For declared converters such as [`CoordinateConverter`](../INSTALLATION.md#valueconverter), the entity codec converts the property to its stored type and reconstructs the application value internally. Null fields bypass conversion. The codec pools Kryo and I/O buffers and retains output buffers up to 64 KiB.

## Atomic index operations

The Engine derives index keys from registered properties and coordinates updates to entity and index stores. It stores unique ownership in `RedisStorage` and group membership in `RedisIndexStorage`. Conditional Lua scripts reserve a value if unclaimed or already held by the same owner, and delete it only if ownership matches. Redis set operations add or remove group members atomically. Inside a lease, the guarded script verifies the lock token before applying the mutation.

Redis queries use existing unique or group indexes when compatible equality predicates cover every OR branch. The Holder rechecks candidates from bounded `HMGET` batches. Other queries use `HSCAN` on the Holder's entity hash. Cursor scans check existing deadlines and suppress duplicate UUIDs without refreshing expiration. They traverse the hash and decode live entries, so their network and CPU costs grow with the cached dataset. The scan count is a hint and each returned page is consumed in full. Limited result collection retains only the best matching entities plus the UUIDs needed for deduplication. JSON path predicates use the shared Jackson mapping after decoding the existing Kryo payload. [JSON path semantics](../Database-API/README.md#conditions-and-queries) · [Tier capabilities](../INSTALLATION.md#queries).

## Leases and write fencing

[`RedisLockBackend`](src/main/java/me/trae/foundation/database/redis/lock/RedisLockBackend.java) acquires a lease with Redis `SET NX PX`. Renewal and release check ownership by token. The provider waits up to its acquisition budget, holds a 60-second lease, and schedules renewal every 20 seconds. The lease context is cleared and renewal is canceled when the operation exits.

Round five measured the previous executor, where canceled renewal tasks could remain queued until their delay elapsed. Its queue drained to zero after the final lifecycle cycle, and the campaign confirmed no leak. The current provider uses a four-thread daemon `ScheduledThreadPoolExecutor` with `setRemoveOnCancelPolicy(true)`, so canceled tasks are removed from its queue immediately. Lease timing, token checks, fencing, and cancellation follow the same code paths. The change landed after round five, and the unified campaign passed the focused removal check after success and failure. [Current executor source](src/main/java/me/trae/foundation/database/redis/storage/RedisStorageProvider.java#L35) · [Round-five lifecycle evidence](../TEST.md#redis-renewal-queue-after-round-five) · [Focused regression](../Database-Engine/src/test/round6/RoundSixIntegrityTest.java#L99).

A guarded write checks the current Redis token in the same script as the mutation. The Engine uses this path for entity and index writes and can repair stale reservations during a later conflicting mutation.

## Pub/Sub and tenant namespaces

`SHARED` uses the supplied namespace. `ISOLATED` qualifies it with `tenant:<tenant>:`. The namespace channel is `<namespace>:coherence:<redis-db>`. Entity channels append `:<uuid>`. A single Lua invocation publishes to both channels. Entity subscribers receive updates and deletions, while temporary namespace subscribers use the signal to protect in-flight bulk snapshots. Each message carries a sender UUID and entity UUID. Its originating channel ignores the message, and deletion messages carry an additional marker.

First interest uses a synchronous `SUBSCRIBE` acknowledgement. Subsequent reads reuse the channel registration while the Holder still needs it. Registration and removal batch entity channels in groups of at most 1,024. The cache expiration scheduler prunes subscriptions after their active references and retained LOCAL interests end. On reconnect, Lettuce restores subscriptions. Messages sent while disconnected can be missed, so distributed LOCAL ID reads still validate their data against Redis.

In the four-instance focused comparison, observed deliveries fell from four for a namespace broadcast to two per targeted event. Twenty warm reads issued no additional `SUBSCRIBE` commands. [Measured overhead and recovery checks](../TEST.md#targeted-redis-coherence) · [Mixed-version upgrade requirements](../INSTALLATION.md#holder-registration).

After that check returns a fresh replacement, pinning on an eligible Holder uses LOCAL operations. The focused verification counted zero Redis commands during the pin attempts and checked that a received invalidation retired an overlapping replacement read. [Snapshot replacement verification](../TEST.md#focused-snapshot-replacement-recheck).

## Driver lifecycle

Construct `RedisDriver` with `RedisSettings`, call `open()`, then initialize the discovered provider with the open driver. `close()` releases the command connection and shuts down the Lettuce client. Tests verified client reconnect, persisted Redis restart recovery, and subscription cleanup. Round five repeatedly disconnected the identified test Redis client and verified subsequent indexed mutations. All ten driver lifecycle cycles returned Redis connections to the observer baseline. [Interruption tests](../TEST.md#round-five-integration-tests) · [Lifecycle results](../TEST.md#repeated-resource-lifecycle). Redis-backed durability follows the deployment's persistence settings.

In the corrected post-fix Windows fixture, each Engine closes before its drivers. Across 100 cycles, the Redis client count and Pub/Sub channels returned to the observer baseline after each cycle and the renewal queue was empty. Bounded Ultimate also passed all three abrupt Redis restart cycles. [Recovery and lifecycle results](../TEST.md#postgresql-recovery-and-lifecycle).

## Numerical mutation traffic

The Engine accumulates buffered numerical submissions in JVM memory. During a flush, a distributed Holder uses the Redis lease, cache, index, and publication paths of a normal write. A submission is therefore a different unit from a Redis command or a persisted delta. [Round Seven command counts and recovery evidence](../TEST.md#round-seven-fix-verification).

The Round Seven repeat interrupted the disposable Redis backend with a pending numerical delta. The Engine retained the failed drain. After Redis recovered on the same endpoint, the test confirmed that PostgreSQL had yet to commit the delta, resolved it as uncommitted, and flushed it once. [Outage evidence](../Database-Engine/src/test/round7/recheck/csv/outages.csv).

## Usage

Use the [REDIS distributed profile](../INSTALLATION.md#redis-distributed) to open the driver and register `AccountHolder`. While the driver is open, query the Holder as usual. Here `database` is the Engine for that profile and `reference` is an account's native UUID property value.

```java
final Holder<Account> accounts = database.getHolder(Account.class);
final Set<Account> matching = accounts.findAllByProperty(AccountProperties.REFERENCE, reference);
```

The Holder uses the Redis group index because `REFERENCE` is tagged `INDEX_GROUP`. Generic stores obtained directly from the provider expose lower-level hash and set operations. The Holder adds entity copying and coordinates locks, indexes, and invalidation.

The unified campaign exercises real Redis restarts, connection interruption, expiration and fencing, canceled renewal task removal, and post-commit cache recovery. The shutdown recheck queries `PUBSUB NUMSUB` directly and confirms zero subscriptions after Engine-rejected Holder construction. [Unified verification](../TEST.md#unified-rounds-17-verification) · [Shutdown recheck](../TEST.md#u-01-shutdown-admission-recheck).

The reconstructed Round Two suite passed 14 named Redis integration paths covering coherence, lease renewal and expiry, tenant separation, restarts, and reservation recovery. The new converted-group test also checks stored Redis membership directly after null transitions, updates, and deletion. [Reconstructed cases](../TEST.md#reconstructed-results).

## Installation and build

Use `me.trae.foundation.database:Database-Redis:1.0-SNAPSHOT`. It depends on Database-API, Database-Concurrency, Lettuce 7.9.0.RELEASE, and Kryo 5.6.2. Add Database-Engine for Holders and cache orchestration.

**Verified results.** 11/11 module tests passed in the reported Windows post-fix Unified run. Round Five assessed the module at 10/10. Coverage includes binary entity round-trips, tenant namespaces, Lua ownership, Pub/Sub, lease expiry and renewal, reconnect, and shutdown cleanup.

Return to the [Database guide](../README.md), follow the [central installation guide](../INSTALLATION.md), or review [tests and benchmarks](../TEST.md).
