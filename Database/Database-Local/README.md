<h1 align="center">Database-Local</h1>

<p align="center">Concurrent in-process storage, atomic unique ownership, and group membership indexes.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
</p>

Database-Local supplies the LOCAL tier for a standalone Holder or the first read tier in a multi-tier Holder. Each call to `LocalStorageProvider` creates a separate store or index. The provider is discovered by `ServiceLoader`.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Storage and indexes](#storage-and-indexes)
- [Memory characteristics](#memory-characteristics)
- [Usage](#usage)
- [Benchmark results](#benchmark-results)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Class | Responsibility |
| --- | --- |
| [`LocalStorageProvider`](src/main/java/me/trae/foundation/database/local/storage/LocalStorageProvider.java) | Creates independent stores and group indexes. |
| [`LocalStorage<Key, Value>`](src/main/java/me/trae/foundation/database/local/storage/LocalStorage.java) | Uses a `ConcurrentHashMap` for entity or key-value storage and conditional ownership. |
| [`LocalIndexStorage`](src/main/java/me/trae/foundation/database/local/storage/LocalIndexStorage.java) | Stores concurrent sets of entity IDs by group key. |

## Storage and indexes

Single-key map reads and index key lookups have average O(1) cost. Group reads also copy the matching membership set. Bulk operations iterate the supplied entries or keys. Bulk reads omit missing entries and coalesce duplicate keys. The concurrency guarantees of the maps apply to individual operations. The Engine coordinates changes spanning entity and index stores.

A unique index uses `saveIfAbsentOrEqual` to accept an unclaimed key or confirm its existing owner. `deleteIfEqual` releases the key only for that owner. Group updates use atomic map operations per key, removing empty groups and returning immutable membership snapshots to readers.

The Engine derives LOCAL index keys from the converter's serialized representation when present and snapshots `byte[]` index keys for content equality. `LocalStorage` uses the supplied key's Java equality and stores the supplied value references. Holder operations coordinate entity and index access and copy registered entity state across the public API boundary.

For LOCAL queries, the Holder uses existing indexes when equality predicates cover every OR branch. Other supported conditions run against active entries of the existing store without refreshing candidate deadlines. A single-result query selects the best match, and limited queries retain a bounded set of results. Only returned LOCAL entities are copied. JSON path predicates use the shared Jackson mapping and reuse a property's JSON tree when multiple paths inspect it on the same candidate. [JSON path semantics](../Database-API/README.md#conditions-and-queries) · [Query examples and tier capabilities](../INSTALLATION.md#queries).

## Memory characteristics

LOCAL state lives in the JVM heap for the lifetime of its store. Memory use depends on the cached entity copies, index keys, and group membership sets. Each Holder's stores are independent. `getAll()` returns an immutable map snapshot of the stored references.

The Engine applies sliding expiration to eligible `AUTOMATIC` and `HYBRID` LOCAL caches, including entities with `MEMORY` properties. `MANUAL` admits entries through explicit pinning, and a pinned `HYBRID` entry stays resident through inactivity. Expiration and invalidation remove the associated LOCAL index entries. In distributed mode, the Engine retains targeted Redis interest for cached entries, active reads, live pinnable snapshots, and pins. LOCAL pinning uses an existing interest and issues no backend commands. [Expiration and pinning evidence](../TEST.md#targeted-redis-coherence).

Round-five churn exercised LOCAL through the Engine. The LOCAL entity store and its unique and group index maps returned to zero after each of 20 create, read, update, and delete cycles. The assertions cover Holder-coordinated index cleanup across several maps. Direct `LocalStorage` calls provide their individual map operations. [Cleanup measurements](../TEST.md#repeated-entity-churn).

The post-fix Windows restart harness verified peer LOCAL repopulation and matching unique and group lookups across all three tiers. That workload uses Engine-coordinated cache and index behavior. [Restart and index checks](../TEST.md#postgresql-recovery-and-lifecycle).

## Numerical mutations

For LOCAL-only Holders, the stored counter and the Engine's pending buffered deltas live in JVM memory. The Engine applies a flush through normal entity and index updates in this provider. The state ends with the process, including work flushed to LOCAL. [Round Seven fix verification](../TEST.md#round-seven-fix-verification).

The Round Seven repeat reconciled all 100 million buffered submissions across 2,000 LOCAL entities after the final drain. The first attempt on the same workload lost 967 increments. [Per-entity reconciliation evidence](../Database-Engine/src/test/round7/recheck/csv/oracle.csv).

## Usage

This low-level example shows the LOCAL provider's conditional ownership operation on a standalone key-value store.

```java
final LocalStorageProvider provider = new LocalStorageProvider();
final Storage<String, UUID> owners = provider.create("account_owners", TenantScope.SHARED);
final UUID owner = UUID.randomUUID();

final boolean reserved = owners.saveIfAbsentOrEqual("alice@example.com", owner);
final Optional<UUID> current = owners.get("alice@example.com");
```

For typed entities, select `Tier.LOCAL` in the Holder. Use ordinary entity setters before `save()` and make subsequent changes in `update()`. The Holder maintains the indexes and supplies isolated entity copies. See the [LOCAL profile](../INSTALLATION.md#local-only).

## Benchmark results

Round four measured 128,000 warm Holder ID reads per worker count over a 2,000-entity dataset. These short in-process phases include Holder copying.

| Workers | Operations/sec | Mean (ms) | P99 (ms) | Errors |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 1,435,230 | 0.000656 | 0.002500 | 0 |
| 10 | 7,923,096 | 0.000400 | 0.000600 | 0 |
| 100 | 29,078,353 | 0.000193 | 0.000400 | 0 |
| 1,000 | 27,121,517 | 0.000189 | 0.000400 | 0 |

[Benchmark methodology and all metrics](../TEST.md#benchmark-results).

The unified recheck recorded a 29.32M reads/sec LOCAL burst and reconciled every entity in the 100-million-call buffered workload. LOCAL measurements cover in-process state. [Unified recheck](../TEST.md#current-workload-measurements).

The post-fix Windows Ultimate matrix also recorded 26.80 million LOCAL ID reads/sec at 1,000 workers with zero errors. Both figures are short-window measurements. [Post-fix campaign](../TEST.md#latest-verification).

## Installation and build

Use `me.trae.foundation.database:Database-Local:1.0-SNAPSHOT`. The module depends on Database-API. Add Database-Engine when using registered Holders and entity-copy and index coordination.

**Verified results.** 5/5 module tests passed in the reported Windows post-fix Unified run. Round Five assessed the module at 10/10. Coverage includes atomic unique ownership, group update races, bulk lookups, and provider discovery.

Return to the [Database guide](../README.md), follow the [central installation guide](../INSTALLATION.md), or review [tests and benchmarks](../TEST.md).
