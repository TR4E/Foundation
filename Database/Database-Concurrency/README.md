<h1 align="center">Database-Concurrency</h1>

<p align="center">Per-key locking, request coalescing, lease contracts, and admission control.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
</p>

Database-Concurrency provides synchronous entry points for coordinating work without making unrelated keys share a single lock. Database-Engine uses `KeyLock` and `InFlight`. Database-Redis implements the backend for `DistributedLock`.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Per-key locking](#per-key-locking)
- [In-flight requests](#in-flight-requests)
- [Distributed leases](#distributed-leases)
- [Backpressure](#backpressure)
- [Mutation accumulation](#mutation-accumulation)
- [Usage](#usage)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Class | Role |
| --- | --- |
| [`KeyLock<Key>`](src/main/java/me/trae/foundation/database/concurrency/KeyLock.java) | Serialize work per key with a bounded, interruptible lock acquisition. |
| [`InFlight<Key, Value>`](src/main/java/me/trae/foundation/database/concurrency/InFlight.java) | Coalesce overlapping work under the same key and share its result or failure. |
| [`DistributedLock`](src/main/java/me/trae/foundation/database/concurrency/DistributedLock.java) | Acquire a token-owned lease through a backend and expose renewal and release. |
| [`Backpressure`](src/main/java/me/trae/foundation/database/concurrency/Backpressure.java) | Admit up to a configured number of synchronous operations. |

## Per-key locking

`KeyLock` reference-counts holders and waiters around a reentrant lock. It releases the lock in a finally block and removes the map entry after its final reference is released. A contended acquisition can time out, while other keys continue independently.

## In-flight requests

The first caller runs the supplier. Followers wait on its shared completion up to their own timeout. A follower timeout leaves the leader running, and the leader executes the supplier inline. The entry is removed when the leader completes or fails. The Engine uses this for matching ID lookups that reach the fetch path, reducing duplicate backend work during a cache stampede.

Round-five Holder churn asserted that both per-key lock and in-flight maps returned to zero after each of 20 cycles. The Engine-level workload exercised the two primitives with reads, mutations, and deletions. The five module tests separately verify their standalone contracts. [Churn results](../TEST.md#repeated-entity-churn).

## Distributed leases

A `DistributedLock.Backend` implements token-based acquisition, renewal, and release. `tryAcquire` returns an optional `Lease` with a fresh UUID token. A lease can be renewed for a positive duration and closed with try-with-resources. The backend supplies expiration and token checks. The Redis provider schedules automatic renewal around Holder operations.

The Engine retains required coherence subscriptions around Holder reads, including reads that share an in-flight fetch. The Redis provider serializes subscription changes on its own channel monitor. [Engine coherence and locking](../Database-Engine/README.md#coherence-and-concurrency).

## Backpressure

`Backpressure` uses a semaphore to bound accepted operations. Work is rejected immediately with `RejectedExecutionException` when all permits are held. A finally block frees the permit on completion or failure. This is a standalone primitive for callers that need their own admission limit.

## Mutation accumulation

`MutationBuffer<K,V>` serializes a compute against other computes for the same key. A drain detaches a matching key at most once. If a producer reinserts it during the same traversal, the next drain can pick up the new value. The Engine registry owns numerical arithmetic, backend writes, retained failures, and manual resolution. [MutationBuffer source](src/main/java/me/trae/foundation/database/concurrency/MutationBuffer.java) · [Round Seven fix verification](../TEST.md#round-seven-fix-verification).

## Usage

Use a shared `InFlight` instance to coalesce work for a separate subsystem. These caller class members coalesce overlapping requests to load the same catalogue. Each caller supplies its synchronous loader.

```java
private final InFlight<UUID, String> catalogRequests = new InFlight<>();

public String loadCatalog(final UUID catalogId, final Supplier<String> loader) throws InterruptedException, TimeoutException {
    return this.catalogRequests.execute(catalogId, loader, 1_000L);
}
```

Import `InFlight` from `me.trae.foundation.database.concurrency`, `UUID` from `java.util`, `Supplier` from `java.util.function`, and `TimeoutException` from `java.util.concurrent`. Use the Holder directly for database lookups and mutations. The Engine already uses the concurrency primitives on those paths.

The post-fix Windows Unified replay reconciled all 100 million buffered calls across 2,000 entities. The corrected lifecycle fixture verifies that per-key lock and in-flight maps return to zero after each cycle. [Unified replay](../TEST.md#latest-verification) · [Lifecycle checks](../TEST.md#postgresql-recovery-and-lifecycle).

## Installation and build

Use `me.trae.foundation.database:Database-Concurrency:1.0-SNAPSHOT` for standalone primitives. It has no Database backend dependency.

**Verified results.** 5/5 module tests passed in the reported Windows post-fix Unified run. Round Five assessed the module at 10/10. The suite checks leader and follower behavior, timeout and failure handling, per-key exclusion, permit restoration, and key-entry cleanup after churn.

Return to the [Database guide](../README.md), follow the [central installation guide](../INSTALLATION.md), or review [tests and benchmarks](../TEST.md).
