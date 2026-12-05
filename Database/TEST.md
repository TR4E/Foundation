<h1 align="center">Database Testing</h1>

<p align="center">Five verification rounds covering regression tests, real backend interruptions, benchmarks, and resource lifecycle checks.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://www.postgresql.org/"><img alt="PostgreSQL 17" src="https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white"></a>
  <a href="https://redis.io/"><img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white"></a>
  <a href="#overall-results"><img alt="90 of 90 tests passed" src="https://img.shields.io/badge/Tests-90%2F90-44cc11"></a>
  <a href="#technical-quality-scores"><img alt="Verified technical score 100 out of 100" src="https://img.shields.io/badge/Verified%20score-100%2F100-44cc11"></a>
</p>

<p align="center"><strong>90/90 tests passed · Two consecutive 100/100 assessments · 4,764,721 measured calls without errors</strong></p>

Round five reran all 86 original cases, added four cross-module integration tests, and extended verification to controlled historical benchmarks, JFR profiling, and repeated resource cleanup. The combined suite passed without production changes during the campaign. [Full verification report](Database-Engine/src/test/round5/verification-report.md).

[Database guide](README.md) · [Installation](INSTALLATION.md) · [Verification evidence](#verification-evidence) · [Reproduce the results](#reproducing-tests)

## Contents

<details>
<summary>On this page</summary>

- [Overall results](#overall-results)
- [Module scores](#module-scores)
- [Technical quality scores](#technical-quality-scores)
- [Testing progression](#testing-progression)
- [Verified reliability](#verified-reliability)
  - [Round-five integration tests](#round-five-integration-tests)
- [Benchmark environment](#benchmark-environment)
- [Historical benchmark results](#benchmark-results)
- [Round-five controlled warm-read comparison](#round-five-controlled-warm-read-comparison)
- [Round-five retention and resource lifecycle](#round-five-retention-and-resource-lifecycle)
- [Reproducing tests](#reproducing-tests)
- [Verification evidence](#verification-evidence)
- [Production readiness](#production-readiness)

</details>

## Overall results

| Measure | Round five |
| --- | ---: |
| Overall verified technical score | **100/100 (10/10)** |
| Original cases passed | **86/86** |
| New integration cases passed | **4/4** |
| Final combined automated cases passed | **90/90** |
| Failed | 0 |
| Skipped | 0 |
| Blocked | 0 |
| Pass rate | **100%** |
| New confirmed production defects | 0 |
| Confirmed resource leaks within the tested duration | 0 |
| Confirmed throughput regressions | 0 |
| Production changes during the campaign | 0 |
| Wall time through final regression | 27 minutes 20 seconds |
| Release gate within tested scope | **Passed** |

The baseline run passed 42 Maven Surefire cases and 44 cross-module Engine integration cases, including 15 parameterized invocations. The final run passed the same 42 Surefire cases and 48 integration cases. Benchmark calls, sampled measurements, churn cycles, and lifecycle iterations are reported separately. [Baseline integration](Database-Engine/src/test/round5/baseline-integration.txt) · [Final integration](Database-Engine/src/test/round5/final-integration.txt) · [Final Surefire results](Database-Engine/src/test/round5/final-surefire.csv) · [Campaign audit](Database-Engine/src/test/round5/audit.txt).

## Module scores

| Module | Original cases | New cases | Passed | Verified score |
| --- | ---: | ---: | ---: | ---: |
| [Database-API](Database-API/README.md) | 4 | 0 | 4/4 | 10/10 |
| [Database-Local](Database-Local/README.md) | 5 | 0 | 5/5 | 10/10 |
| [Database-Redis](Database-Redis/README.md) | 11 | 0 | 11/11 | 10/10 |
| [Database-Postgres](Database-Postgres/README.md) | 9 | 0 | 9/9 | 10/10 |
| [Database-Concurrency](Database-Concurrency/README.md) | 5 | 0 | 5/5 | 10/10 |
| [Database-Engine](Database-Engine/README.md) | 52 | 4 | 56/56 | 10/10 |
| **Total** | **86** | **4** | **90/90** | **10/10** |

The Engine total includes eight Surefire cases and all 48 final cross-module integration cases. [Per-module results](Database-Engine/src/test/round5/test-results.csv).

## Technical quality scores

| Category | Score |
| --- | ---: |
| Functional correctness | 100/100 |
| Data integrity | 100/100 |
| Thread safety | 100/100 |
| Distributed concurrency | 100/100 |
| Cache consistency | 100/100 |
| Index correctness | 100/100 |
| Tenant isolation | 100/100 |
| Serialization and ValueConverters | 100/100 |
| Fault tolerance | 100/100 |
| Crash recovery | 100/100 |
| Resource management | 100/100 |
| **Overall verified technical score** | **100/100** |
| Production readiness release gate, assessed separately | **Passed** |

Each category scores the verified check groups it contains. The overall score is the equal-weight mean of the 11 technical categories, with production readiness assessed as a separate release gate. The 100/100 score means the framework met all checks in this rubric and passed the tested release gate. The benchmark section reports measured throughput separately. The verified scoring scope excludes absolute throughput limits, production-scale scalability, and multi-day stability.

## Testing progression

| Testing round | Passed | Total | Failed | Pass rate | Technical assessment |
| --- | ---: | ---: | ---: | ---: | ---: |
| Round 1 | 41 | 61 | 20 | 67.21% | — |
| Round 2 | 71 | 75 | 4 | 94.67% | 82/100 |
| Round 3 | 81 | 83 | 2 | 97.59% | 92/100 |
| Round 4 | 86 | 86 | 0 | 100% | 100/100 |
| **Round 5** | **90** | **90** | **0** | **100%** | **100/100** |

1. **Round one** established the baseline and reproduced Java 25 UUID serialization, UUID-constructor decoding, LOCAL binary index equality, duplicate-save `MEMORY` preservation, and nested-array change detection issues. A Redis serialization failure blocked 14 distributed scenarios before their assertions.
2. **Round two** verified those five fixes and exercised the blocked scenarios. Failpoints reproduced stale Redis ownership after a PostgreSQL commit and after an expired lease rejected a write. Property lookups also exposed converter-backed identity comparisons.
3. **Round three** verified those three fixes and exercised simultaneous recovery, valid owners, bounded retries, and callback execution. The added cases reproduced a LOCAL converter-backed unique-key mismatch and a false recovery conflict between independently reconstructed converter values.
4. **Round four** verified both remaining fixes and added targeted assertions for encoded byte-array equality, null transitions, actual changes, and a single recovered callback. The original failing assertions remained in the suite across the fixes.
5. **Round five** independently passed the 86-case regression baseline, then passed the combined 90-case suite. Controlled benchmarks, retention workloads, and repeated backend lifecycle checks broadened the evidence without requiring production changes. This was the second consecutive 100/100 assessment.

## Verified reliability

### Concurrency and ownership

| Scenario | Evidence |
| --- | --- |
| Concurrent mutations without lost updates | [`LocalContentionTest.sameKeyConcurrentUpdatesDoNotLoseIncrements`](Database-Engine/src/test/integration/LocalContentionTest.java#L71) verifies 800 increments on one LOCAL entity. [`DistributedEngineTest.concurrentEnginesDoNotLoseHotKeyIncrements`](Database-Engine/src/test/integration/DistributedEngineTest.java#L107) verifies 48 concurrent increments through three independent engines and checks both PostgreSQL and Redis. |
| Overlapping cache misses | [`EntityHolderLookupTest.overlappingCacheMissesLoadOnceAndEachCallerGetsACopy`](Database-Engine/src/test/java/me/trae/foundation/database/engine/holder/EntityHolderLookupTest.java#L40) verifies coalescing and mutable result isolation. |
| Storage tier combinations | [`TierMatrixTest.lifecycleKeepsEntityAndIndexesConsistent`](Database-Engine/src/test/integration/TierMatrixTest.java#L28) verifies CRUD and index consistency across seven tier combinations, with both coherence modes for the combinations that include Redis. |
| Distributed index contention | [`DistributedContentionTest.distinctEnginesReserveExactlyOneSharedUniqueOwner`](Database-Engine/src/test/integration/DistributedContentionTest.java#L31) checks one owner across engines. [`ReservationRecoveryConcurrencyTest`](Database-Engine/src/test/integration/ReservationRecoveryConcurrencyTest.java) verifies simultaneous stale-key claims and opposite-owner recoveries. |
| PostgreSQL revisions and advisory locks | [`PostgresEngineConcurrencyTest.independentlyConnectedEnginesRejectOneConcurrentRevision`](Database-Engine/src/test/integration/PostgresEngineConcurrencyTest.java#L30) checks the losing revision. [`PostgresDriverTest.advisoryLockExcludesOtherSessionsAndReleasesOnFailure`](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresDriverTest.java#L24) verifies lock ownership and release. |
| Tenant isolation | [`DistributedEngineTest.distributedTenantsCanReuseTheSameEntityAndUniqueValue`](Database-Engine/src/test/integration/DistributedEngineTest.java#L82), [`PostgresStorageTest`](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresStorageTest.java), and [`RedisStorageTest`](Database-Redis/src/test/java/me/trae/foundation/database/redis/RedisStorageTest.java) verify independent backend ownership. |

### Failure and recovery

| Scenario | Evidence |
| --- | --- |
| Automatic renewal and expiry | [`RedisRenewalTest.renewsLeaseWhileWorkIsStillRunningAndReleasesAfterCompletion`](Database-Redis/src/test/java/me/trae/foundation/database/redis/RedisRenewalTest.java#L24) observes renewal during active work. [`RedisLeaseTest.expiredLeaseRejectsGuardedWritesAndClearsThreadContext`](Database-Redis/src/test/java/me/trae/foundation/database/redis/RedisLeaseTest.java#L59) verifies fencing after expiration. |
| Process exit after PostgreSQL commit | [`InterruptedWriteTest.abandonedWriterDoesNotLeaveOldUniqueValueReserved`](Database-Engine/src/test/integration/InterruptedWriteTest.java#L34) halts the writer after the database commit. A separate engine reads the committed value, repopulates Redis, and reclaims the old unique key. |
| Rejected Redis entity write | [`RedisReservationRollbackTest.expiredLeaseBeforeRedisEntityWriteDoesNotStrandUniqueReservation`](Database-Engine/src/test/integration/RedisReservationRollbackTest.java#L29) expires the lease before the entity write and verifies that the reserved value can be reused. |
| Cross-instance cache invalidation and missed delivery | [`DistributedEngineTest.sharedTenantInvalidatesOtherEngineAndKeepsAllTiersConsistent`](Database-Engine/src/test/integration/DistributedEngineTest.java#L30) exercises peer invalidation. [`MissedInvalidationTest.warmLocalReadRefreshesAfterSubscriberMissesRealPublication`](Database-Engine/src/test/integration/MissedInvalidationTest.java#L25) deliberately misses a real Redis publication and verifies the next read. |
| Restart and reconnection | [`DockerBackendRestartTest`](Database-Engine/src/test/integration/DockerBackendRestartTest.java) restarts Redis and PostgreSQL. [`RedisReconnectTest`](Database-Redis/src/test/java/me/trae/foundation/database/redis/RedisReconnectTest.java) kills a client connection, and [`PostgresDriverTest`](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresDriverTest.java) verifies session replacement and pool exhaustion recovery. |
| Bounded retry and mutation consumer behavior | [`recurringStaleReservationStopsRetryingWithoutReplayingUserCallback`](Database-Engine/src/test/integration/ReservationRecoveryRetryTest.java#L37) reintroduces a stale reservation until the retry budget is reached. [`concurrentRevisionDuringRecoveryWinsAndApplicationCallbackRunsOnce`](Database-Engine/src/test/integration/ReservationRecoveryRetryTest.java#L88) verifies that a competing committed revision wins and the application mutation consumer runs once. |
| Resource lifecycle cleanup | [`ResourceRetentionTest`](Database-Concurrency/src/test/java/me/trae/foundation/database/concurrency/ResourceRetentionTest.java), [`PostgresResourceLifecycleTest`](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresResourceLifecycleTest.java), and [`RedisResourceLifecycleTest`](Database-Redis/src/test/java/me/trae/foundation/database/redis/RedisResourceLifecycleTest.java) verify release of per-key entries, PostgreSQL sessions, Redis connections, and subscriptions. |

### Value semantics

| Scenario | Evidence |
| --- | --- |
| Converter-backed lookup and uniqueness | [`ConvertedLookupTest`](Database-Engine/src/test/integration/ConvertedLookupTest.java) verifies lookup by stored equality on PostgreSQL and Redis. [`localUniqueIndexUsesTheSameConverterEqualityAsLookups`](Database-Engine/src/test/integration/ConvertedReservationRecoveryTest.java#L60) verifies LOCAL uniqueness. [`unchangedConvertedSnapshotAllowsRecoveryWithoutReplayingUpdate`](Database-Engine/src/test/integration/ConvertedReservationRecoveryTest.java#L25) checks recovery with equivalent reconstructed values. |
| Binary converter equality and null fields | [`BinaryConverterRegressionTest`](Database-Engine/src/test/integration/BinaryConverterRegressionTest.java) verifies fresh byte arrays with matching content, null transitions, index release, and a single committed change after recovery. |
| Recursive comparison and copying | [`PropertyRegistryTest`](Database-Engine/src/test/java/me/trae/foundation/database/engine/registry/PropertyRegistryTest.java) verifies nested array copying and change detection. |
| `MEMORY` preservation | [`PersistentCacheTest.duplicateSaveKeepsExistingMemoryProperty`](Database-Engine/src/test/integration/PersistentCacheTest.java#L23) covers a rejected duplicate save. [`MemoryReservationRecoveryTest`](Database-Engine/src/test/integration/MemoryReservationRecoveryTest.java) checks that an active owner keeps its reservation even when its Redis payload is missing. |

These cases exercise Holder-level guarantees. The recovery tests verify behavior after interrupted writes and expired leases, including an authoritative PostgreSQL commit followed by an interrupted Redis update. The two backends commit independently. See [entity operations](INSTALLATION.md#entity-operations) for the application's callback and mutation responsibilities.

### Round-five integration tests

| Test in `RoundFiveIntegrityTest` | Verified behavior |
| --- | --- |
| [`staleCallerCannotOverwriteConcurrentChangesToDifferentProperties`](Database-Engine/src/test/round5/RoundFiveIntegrityTest.java#L32) | Two Engines update separate properties using the same stale caller object. Each mutation works from current authoritative state. All 24 updates survive, producing revision 25 and the expected Redis and PostgreSQL index results. The original caller keeps its original values. |
| [`rejectedConsumerNeverExposesItsWorkingCopyToWarmPeerReads`](Database-Engine/src/test/round5/RoundFiveIntegrityTest.java#L88) | A suspended consumer changes persistent and `MEMORY` properties on its isolated working copy, then throws. Warm peer reads continue to return committed state. Redis and PostgreSQL retain their committed values within each tier's contract, and a later indexed update succeeds using the rejected value. |
| [`deleteFollowingAnInFlightUpdateRemovesTheCommittedEntityAndIndexes`](Database-Engine/src/test/round5/RoundFiveIntegrityTest.java#L158) | A delete waits on the update's PostgreSQL advisory lock. The update commits first and the delete then removes the entity and its indexes. A replacement can reserve the released unique value. |
| [`repeatedConnectionInterruptionsAllowLaterIndexedMutations`](Database-Engine/src/test/round5/RoundFiveIntegrityTest.java#L220) | Three cycles terminate the exact Redis client and PostgreSQL session on disposable backends. Each cycle checks reconnection, the prior authoritative count, a successful new mutation, and index results in both tiers. |

## Benchmark environment

### Round-four setup

| Component | Round-four configuration |
| --- | --- |
| Host | Intel Core i7-9700K at 3.60 GHz, 8 cores and 8 logical processors, approximately 64 GiB RAM, Windows 10 Pro build 19045 |
| Containers | Docker Desktop Engine 29.9.3, allocated 4 CPUs and 7.76 GiB RAM |
| Java | Oracle JDK 25.0.5.0.3+1-LTS-2 on the host |
| JVM flags | `-Xms256m -Xmx1g -XX:+UseG1GC` |
| PostgreSQL | 17.11, four Hikari connections per engine, up to eight over two engines and a three-second connection timeout |
| Redis | 7.4.12, AOF enabled with one-second fsync |
| Network | Host loopback to disposable containers |
| Workers | 1, 10, 100, and 1,000 Java virtual threads |

These measurements come from a constrained local development environment. The harness uses fixed-work bursts with one outstanding operation per worker. Phase time excludes seeding, warm-up, thread startup, post-phase assertions, and teardown. Cold distributed reads start with empty LOCAL and Redis entity caches after PostgreSQL seeding. They use the database and filesystem caches left by seeding.

Read and update workloads start with 2,000 entities per worker count. Direct bulk calls process eight entities per call. Throughput counts successful calls, latency includes all attempts, and percentiles use nearest rank. Heap and pool statistics are sampled approximately every 5 ms. See the [full benchmark environment](Database-Engine/src/test/benchmark-environment.txt).

### Round-five comparison and retention

| Component | Round-five configuration |
| --- | --- |
| Host | Intel Core i7-9700K at 3.60 GHz, eight physical cores and eight logical processors, 64 GB RAM with 63.92 GiB visible, Windows 10 Pro build 19045 |
| Docker Desktop | Linux engine 29.9.3, four CPUs, 7.76 GiB allocated |
| Java | Oracle JDK 25.0.5.0.3+1-LTS-2 with `-Xms256m -Xmx1g -XX:+UseG1GC` |
| Backends | PostgreSQL 17.11 and Redis 7.4.12, with Redis AOF and one-second fsync |
| Pool and transport | Four PostgreSQL connections per Engine, eight over two Engines, host loopback |
| Campaign resource guardrails | Minimum sampled free host memory 39.77 GiB. No resource safeguard terminated a workload. |

The comparison and retention runs used disposable containers on the same development PC. Peak JVM figures come from sampling over the workload windows. [Recorded environment and workload budgets](Database-Engine/src/test/round5/environment.txt) · [Host and container samples](Database-Engine/src/test/round5/resource-usage.csv).

## Benchmark results

### Original round-four matrix

| Round-four summary | Result |
| --- | ---: |
| Completed benchmark operations | **580,000** |
| Phases | **48** |
| Operation errors | **0 (0%)** |
| Measured phase time | **132.60 seconds** |
| Peak sampled JVM heap | **164.38 MiB** |
| Peak sampled JVM non-heap | **85.58 MiB** |
| PostgreSQL connections used during distributed warm reads | **0** |

### Distributed workloads at 1,000 workers

| Workload | Operations/sec | P99 latency |
| --- | ---: | ---: |
| Distributed warm ID read | 70,016 | 22.4 ms |
| Distributed cold ID read | 871 | 1,991.7 ms |
| Distributed Redis index lookup | 1,753 | 646.2 ms |
| Distributed indexed update | 371 | 2,664.1 ms |
| Distributed create | 377 | 2,609.1 ms |
| Distributed delete | 515 | 1,925.3 ms |

Cold distributed ID reads averaged **7.95 of 8 PostgreSQL connections active** with **992 peak sampled waiters** at 1,000 workers. Indexed updates averaged **7.91 of 8** with the same peak waiter count. This identifies PostgreSQL pool saturation as an observed bottleneck for those phases at the configured connection count. Distributed warm ID reads checked Redis and used no PostgreSQL connections.

### Throughput at every worker count

Bulk rows count batches per second. Every other row counts operations per second.

| Workload | 1 worker | 10 workers | 100 workers | 1,000 workers |
| --- | ---: | ---: | ---: | ---: |
| LOCAL warm ID read | 1,435,230 | 7,923,096 | 29,078,353 | 27,121,517 |
| PostgreSQL ID read | 1,367 | 3,780 | 5,878 | 6,538 |
| Distributed cold ID read | 121 | 782 | 711 | 871 |
| Distributed warm ID read | 2,060 | 15,320 | 52,801 | 70,016 |
| Distributed Redis index lookup | 252 | 1,651 | 1,798 | 1,753 |
| Distributed indexed update | 57 | 358 | 383 | 371 |
| Distributed create | 54 | 354 | 369 | 377 |
| Distributed delete | 73 | 404 | 437 | 515 |
| PostgreSQL bulk insert | 150 | 830 | 985 | 980 |
| PostgreSQL bulk delete | 195 | 990 | 974 | 988 |
| Redis bulk insert | 1,801 | 10,979 | 28,041 | 31,963 |
| Redis bulk delete | 2,013 | 15,009 | 47,158 | 79,474 |

### Latency, memory, and pool utilization

Pool columns show sampled average active, peak active, and maximum total connections. All rows recorded a **0% error rate**. Expand a workload group for the full round-four measurements.

<details>
<summary>LOCAL and PostgreSQL ID reads</summary>

| Workload | Workers | Calls/sec | Mean ms | P50 ms | P95 ms | P99 ms | Max ms | Heap peak MiB | Non-heap peak MiB | Pool avg / peak / max total | Peak waiters |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| LOCAL warm ID read | 1 | 1,435,230.19 | 0.000656 | 0.000500 | 0.001600 | 0.002500 | 0.21 | 156.58 | 72.80 | 0.00 / 0 / 0 | 0 |
| LOCAL warm ID read | 10 | 7,923,096.45 | 0.000400 | 0.000300 | 0.000400 | 0.000600 | 4.49 | 160.60 | 79.84 | 0.00 / 0 / 0 | 0 |
| LOCAL warm ID read | 100 | 29,078,352.53 | 0.000193 | 0.000200 | 0.000200 | 0.000400 | 0.39 | 74.91 | 82.17 | 0.00 / 0 / 0 | 0 |
| LOCAL warm ID read | 1,000 | 27,121,517.11 | 0.000189 | 0.000200 | 0.000200 | 0.000400 | 0.14 | 95.03 | 83.12 | 0.00 / 0 / 0 | 0 |
| PostgreSQL ID read | 1 | 1,366.62 | 0.73 | 0.69 | 1.10 | 1.31 | 3.08 | 62.47 | 75.19 | 0.86 / 1 / 4 | 0 |
| PostgreSQL ID read | 10 | 3,779.55 | 2.58 | 1.46 | 8.32 | 14.21 | 23.15 | 115.39 | 80.60 | 3.81 / 4 / 4 | 7 |
| PostgreSQL ID read | 100 | 5,878.23 | 15.21 | 15.13 | 34.62 | 55.53 | 76.06 | 123.91 | 82.36 | 3.74 / 4 / 4 | 97 |
| PostgreSQL ID read | 1,000 | 6,538.17 | 108.89 | 125.16 | 211.26 | 272.71 | 296.28 | 147.03 | 83.21 | 3.59 / 4 / 4 | 997 |

</details>

<details>
<summary>Distributed reads and index lookups</summary>

| Workload | Workers | Calls/sec | Mean ms | P50 ms | P95 ms | P99 ms | Max ms | Heap peak MiB | Non-heap peak MiB | Pool avg / peak / max total | Peak waiters |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Distributed cold ID read | 1 | 120.86 | 8.27 | 7.71 | 11.05 | 15.37 | 78.36 | 159.47 | 78.25 | 1.00 / 1 / 8 | 0 |
| Distributed cold ID read | 10 | 781.60 | 12.61 | 11.52 | 20.51 | 28.93 | 44.30 | 160.39 | 81.70 | 7.88 / 8 / 8 | 3 |
| Distributed cold ID read | 100 | 711.26 | 123.96 | 124.07 | 309.08 | 520.75 | 815.59 | 159.91 | 82.71 | 7.88 / 8 / 8 | 92 |
| Distributed cold ID read | 1,000 | 871.27 | 739.93 | 839.09 | 1,689.47 | 1,991.72 | 2,246.38 | 157.01 | 83.50 | 7.95 / 8 / 8 | 992 |
| Distributed warm ID read | 1 | 2,059.62 | 0.49 | 0.45 | 0.73 | 0.98 | 2.97 | 103.09 | 78.45 | 0.00 / 0 / 8 | 0 |
| Distributed warm ID read | 10 | 15,320.21 | 0.65 | 0.60 | 0.93 | 1.62 | 3.76 | 140.60 | 81.82 | 0.00 / 0 / 8 | 0 |
| Distributed warm ID read | 100 | 52,800.82 | 1.81 | 1.59 | 3.18 | 5.15 | 5.34 | 150.41 | 82.85 | 0.00 / 0 / 8 | 0 |
| Distributed warm ID read | 1,000 | 70,015.88 | 13.24 | 13.41 | 21.65 | 22.38 | 22.50 | 45.85 | 83.68 | 0.00 / 0 / 8 | 0 |
| Distributed Redis index lookup | 1 | 251.71 | 3.97 | 3.66 | 5.67 | 7.73 | 73.13 | 159.09 | 78.72 | 0.86 / 1 / 8 | 0 |
| Distributed Redis index lookup | 10 | 1,651.28 | 6.02 | 5.32 | 8.48 | 25.82 | 72.14 | 159.60 | 81.89 | 7.69 / 8 / 8 | 2 |
| Distributed Redis index lookup | 100 | 1,798.15 | 53.94 | 52.16 | 78.69 | 109.51 | 136.86 | 159.41 | 82.98 | 7.89 / 8 / 8 | 92 |
| Distributed Redis index lookup | 1,000 | 1,752.89 | 445.35 | 496.61 | 619.83 | 646.22 | 1,123.16 | 117.85 | 83.83 | 7.85 / 8 / 8 | 992 |

</details>

<details>
<summary>Distributed mutations</summary>

| Workload | Workers | Calls/sec | Mean ms | P50 ms | P95 ms | P99 ms | Max ms | Heap peak MiB | Non-heap peak MiB | Pool avg / peak / max total | Peak waiters |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Distributed indexed update | 1 | 56.98 | 17.55 | 16.15 | 26.54 | 34.11 | 88.84 | 145.60 | 79.77 | 1.00 / 1 / 8 | 0 |
| Distributed indexed update | 10 | 358.24 | 27.18 | 24.88 | 43.87 | 57.48 | 77.61 | 159.17 | 82.07 | 7.81 / 8 / 8 | 2 |
| Distributed indexed update | 100 | 383.03 | 209.12 | 178.09 | 693.64 | 938.32 | 1,531.17 | 159.10 | 83.09 | 7.89 / 8 / 8 | 92 |
| Distributed indexed update | 1,000 | 371.45 | 1,358.71 | 1,369.07 | 2,556.85 | 2,664.07 | 2,690.83 | 163.85 | 83.97 | 7.91 / 8 / 8 | 992 |
| Distributed create | 1 | 54.49 | 18.35 | 16.61 | 28.01 | 37.34 | 101.26 | 158.42 | 75.73 | 1.00 / 1 / 8 | 0 |
| Distributed create | 10 | 354.19 | 27.40 | 24.77 | 43.72 | 59.13 | 108.09 | 124.47 | 82.50 | 7.70 / 8 / 8 | 6 |
| Distributed create | 100 | 369.42 | 230.63 | 240.57 | 513.66 | 750.04 | 1,438.10 | 159.49 | 83.88 | 7.78 / 8 / 8 | 97 |
| Distributed create | 1,000 | 376.90 | 1,377.00 | 1,419.10 | 2,514.88 | 2,609.10 | 2,651.85 | 159.63 | 85.04 | 7.83 / 8 / 8 | 997 |
| Distributed delete | 1 | 73.42 | 13.62 | 12.71 | 19.36 | 29.30 | 47.75 | 141.63 | 77.28 | 1.00 / 1 / 8 | 0 |
| Distributed delete | 10 | 403.91 | 23.99 | 22.53 | 37.05 | 46.92 | 57.53 | 159.47 | 82.85 | 7.74 / 8 / 8 | 2 |
| Distributed delete | 100 | 436.70 | 186.26 | 120.08 | 614.50 | 1,023.70 | 1,647.84 | 109.44 | 84.15 | 7.84 / 8 / 8 | 92 |
| Distributed delete | 1,000 | 514.55 | 980.54 | 971.73 | 1,848.91 | 1,925.33 | 1,942.21 | 164.38 | 85.08 | 7.92 / 8 / 8 | 992 |

</details>

<details>
<summary>PostgreSQL and Redis bulk operations</summary>

| Workload | Workers | Calls/sec | Mean ms | P50 ms | P95 ms | P99 ms | Max ms | Heap peak MiB | Non-heap peak MiB | Pool avg / peak / max total | Peak waiters |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| PostgreSQL bulk insert | 1 | 150.21 | 6.66 | 5.89 | 10.73 | 21.49 | 64.71 | 159.63 | 79.15 | 0.98 / 1 / 8 | 0 |
| PostgreSQL bulk insert | 10 | 830.04 | 11.92 | 9.76 | 24.23 | 31.82 | 48.20 | 159.42 | 83.15 | 7.61 / 8 / 8 | 8 |
| PostgreSQL bulk insert | 100 | 985.48 | 84.33 | 83.58 | 251.87 | 362.58 | 551.88 | 158.44 | 84.44 | 7.50 / 8 / 8 | 98 |
| PostgreSQL bulk insert | 1,000 | 979.57 | 535.32 | 538.00 | 956.03 | 999.95 | 1,020.78 | 138.38 | 85.34 | 7.51 / 8 / 8 | 998 |
| PostgreSQL bulk delete | 1 | 195.14 | 5.12 | 4.22 | 9.89 | 20.06 | 25.07 | 118.63 | 80.66 | 0.98 / 1 / 8 | 0 |
| PostgreSQL bulk delete | 10 | 990.18 | 9.81 | 7.04 | 22.91 | 27.99 | 41.07 | 35.49 | 83.19 | 7.73 / 8 / 8 | 2 |
| PostgreSQL bulk delete | 100 | 974.35 | 86.76 | 82.99 | 236.26 | 391.45 | 571.02 | 86.63 | 84.53 | 7.80 / 8 / 8 | 92 |
| PostgreSQL bulk delete | 1,000 | 987.97 | 536.31 | 548.55 | 972.70 | 1,003.97 | 1,010.31 | 157.38 | 85.37 | 7.92 / 8 / 8 | 992 |
| Redis bulk insert | 1 | 1,800.96 | 0.55 | 0.51 | 0.77 | 0.94 | 15.79 | 142.63 | 80.91 | 0.00 / 0 / 0 | 0 |
| Redis bulk insert | 10 | 10,979.39 | 0.90 | 0.83 | 1.47 | 1.89 | 2.62 | 57.49 | 83.31 | 0.00 / 0 / 0 | 0 |
| Redis bulk insert | 100 | 28,040.74 | 3.31 | 2.94 | 6.76 | 7.30 | 8.15 | 110.63 | 84.64 | 0.00 / 0 / 0 | 0 |
| Redis bulk insert | 1,000 | 31,963.28 | 16.83 | 16.67 | 18.89 | 20.70 | 21.28 | 164.38 | 85.58 | 0.00 / 0 / 0 | 0 |
| Redis bulk delete | 1 | 2,012.96 | 0.50 | 0.47 | 0.69 | 0.93 | 1.53 | 148.63 | 80.99 | 0.00 / 0 / 0 | 0 |
| Redis bulk delete | 10 | 15,009.43 | 0.65 | 0.61 | 0.90 | 1.86 | 3.17 | 64.49 | 83.32 | 0.00 / 0 / 0 | 0 |
| Redis bulk delete | 100 | 47,158.24 | 1.95 | 1.87 | 3.58 | 3.75 | 3.78 | 118.63 | 84.69 | 0.00 / 0 / 0 | 0 |
| Redis bulk delete | 1,000 | 79,474.20 | 7.97 | 7.95 | 9.34 | 9.98 | 11.34 | 50.77 | 85.58 | 0.00 / 0 / 0 | 0 |

</details>

### Historical peak and round-to-round variability

| Distributed warm ID read at 1,000 workers | Operations/sec | P99 latency |
| --- | ---: | ---: |
| Round two | 124,160 | 13.2 ms |
| Round three, historical peak | **136,632** | 12.05 ms |
| Round four, original short phase | **70,016** | 22.4 ms |

Round four's 1,000-worker warm phase measured about 57 ms for 4,000 calls. Round three measured about 29 ms for the same calls. The measured change was **−48.8% throughput** and **+85.8% P99 latency** in that phase. Cold-read throughput increased **4.0%**, while indexed-update throughput decreased **5.9%** at the same worker count. These are observed changes in short runs. Attribution to production changes requires further evidence.

| Artifact | Contents |
| --- | --- |
| [Round-four reads and indexed updates](Database-Engine/src/test/benchmark-results.csv) | Round-four LOCAL, PostgreSQL, and distributed read and update metrics |
| [Round-four mutations and bulk calls](Database-Engine/src/test/benchmark-mutations.csv) | Round-four create, delete, and bulk metrics |
| [Round three to round four comparison](Database-Engine/src/test/benchmark-comparison-round4.csv) | Per-phase absolute and percentage changes for latency, rate, memory, pool counters, and errors |
| [Round-three reads](Database-Engine/src/test/benchmark-results-round3.csv) and [mutations](Database-Engine/src/test/benchmark-mutations-round3.csv) | Archived round-three data |
| [Round-two reads](Database-Engine/src/test/benchmark-results-round2.csv) and [mutations](Database-Engine/src/test/benchmark-mutations-round2.csv) | Archived round-two data |
| [Round two to round three comparison](Database-Engine/src/test/benchmark-comparison-round3.csv) | Saved earlier comparison |

## Round-five controlled warm-read comparison

The historical drop from 136,632 to 70,016 ops/sec at 1,000 workers came from two 4,000-call bursts, approximately 29 ms for R3 and 57 ms for R4. Their P99s were 12.05 ms and 22.4 ms. Both recorded zero errors. The short windows left throughput sensitive to run-to-run variation, so round five used repeated, interleaved measurements under the same setup.

| Revision | Commit |
| --- | --- |
| R3 | `92fd3c8ef2c410570f6cc5dab98c8108364141c8` |
| R4 | `e717c6655f330a7ffee816ae45ed7398e8c292fb` |
| Round-five baseline, matching R4 production sources | `343183b5aa4101470bb851f816f9266d848d628d` |

The harness isolated R3 and R4 with archive snapshots and a classpath overlay for R3's two changed registries. Both revisions used the same JVM options, backend containers, two Engine instances, and 2,000-entity fixture with a converter-backed `code` property. It seeded PostgreSQL, primed the two distributed Holders, and routed reads by UUID parity. Each recorded run used a fresh JVM and namespace. The order alternated R3 then R4 for each pair, with five measured runs per revision at each of 1 and 1,000 virtual workers.

Each JVM discarded a warm-up of up to two seconds or 100,000 calls. The recorded window ran for five seconds or 750,000 calls, then drained in-flight work. No measured run reached the call cap. Across 20 measured runs, the workload completed **4,764,721 calls in 100.10 seconds with zero errors**, plus **887,850 separately recorded warm-up calls**. Seeding and priming were outside both totals. Every measured warm read issued one Redis `HGET`. Sampled PostgreSQL active and waiting connections were zero across the measured windows. The eight configured pool slots describe capacity. [Benchmark harness](Database-Engine/src/test/round5/RoundFiveWarmReads.java) · [Method and analysis](Database-Engine/src/test/round5/benchmark-analysis.md) · [Raw CSV](Database-Engine/src/test/round5/benchmark-warm-reads-raw.csv).

### All 20 measured runs

CPU time is JVM process CPU time per completed call. Allocation is the change in the JVM-wide allocated-byte counter divided by completed calls. The table preserves execution order and every run.

<details>
<summary>Expand individual measured runs</summary>

| Order | Revision | Workers | Pair | Ops/sec | P99 ms | Bytes/call | CPU µs/call | GC ms | Errors |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | R3 | 1 | 1 | 2,300.14 | 0.797 | 3,554.48 | 173.90 | 0 | 0 |
| 2 | R4 | 1 | 1 | 2,328.65 | 0.853 | 4,231.03 | 207.99 | 0 | 0 |
| 3 | R3 | 1 | 2 | 2,161.37 | 0.959 | 3,571.60 | 209.64 | 0 | 0 |
| 4 | R4 | 1 | 2 | 1,951.16 | 1.289 | 4,238.03 | 254.65 | 0 | 0 |
| 5 | R3 | 1 | 3 | 2,162.30 | 0.996 | 3,567.47 | 300.59 | 0 | 0 |
| 6 | R4 | 1 | 3 | 1,798.93 | 1.298 | 4,178.25 | 328.31 | 0 | 0 |
| 7 | R3 | 1 | 4 | 1,708.92 | 1.795 | 3,598.63 | 486.40 | 0 | 0 |
| 8 | R4 | 1 | 4 | 1,984.85 | 0.933 | 4,241.56 | 297.54 | 0 | 0 |
| 9 | R3 | 1 | 5 | 1,887.55 | 1.098 | 3,574.15 | 302.96 | 0 | 0 |
| 10 | R4 | 1 | 5 | 1,854.64 | 1.339 | 4,253.36 | 365.61 | 0 | 0 |
| 11 | R3 | 1,000 | 1 | 92,060.67 | 47.732 | 4,085.51 | 23.22 | 44 | 0 |
| 12 | R4 | 1,000 | 1 | 113,091.26 | 27.569 | 4,560.76 | 21.53 | 43 | 0 |
| 13 | R3 | 1,000 | 2 | 78,991.54 | 40.253 | 3,733.78 | 28.55 | 29 | 0 |
| 14 | R4 | 1,000 | 2 | 113,408.78 | 20.816 | 4,503.56 | 24.21 | 47 | 0 |
| 15 | R3 | 1,000 | 3 | 105,921.24 | 26.760 | 4,346.01 | 23.97 | 43 | 0 |
| 16 | R4 | 1,000 | 3 | 82,693.78 | 39.304 | 4,965.29 | 25.17 | 39 | 0 |
| 17 | R3 | 1,000 | 4 | 84,442.81 | 43.412 | 3,923.30 | 29.06 | 36 | 0 |
| 18 | R4 | 1,000 | 4 | 90,074.70 | 32.603 | 4,904.82 | 25.12 | 45 | 0 |
| 19 | R3 | 1,000 | 5 | 85,099.91 | 35.343 | 4,213.66 | 28.58 | 45 | 0 |
| 20 | R4 | 1,000 | 5 | 85,151.45 | 43.213 | 5,101.17 | 27.40 | 45 | 0 |

</details>

### Comparative results

| Workers | R3 median ops/sec | R4 median ops/sec | R4 change | R3 median P99 | R4 median P99 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 2,161.37 | 1,951.16 | −9.73% | 0.996 ms | 1.289 ms |
| 1,000 | 85,099.91 | 90,074.70 | +5.85% | 40.253 ms | 32.603 ms |

The throughput ranges overlapped at both worker counts. At one worker, the R3 range was 1,708.92–2,300.14 ops/sec and the R4 range was 1,798.93–2,328.65 ops/sec. The lower R4 median and higher median P99 suggest a possible smaller cost for individual reads. The mean throughput was 2.96% lower and the pairs varied in both directions. At 1,000 workers, R3 ranged from 78,991.54 to 105,921.24 ops/sec, and R4 ranged from 82,693.78 to 113,408.78 ops/sec.

The original R3 burst was above the entire newer R3 range at 1,000 workers. The original R4 burst was below the newer R4 range. Short-window variability is a plausible contributor to the historical difference. The historical **48.8% slowdown did not reproduce**, and the available runs established no throughput regression. The faster R4 median at 1,000 workers describes this sampled workload. [Distribution statistics](Database-Engine/src/test/round5/benchmark-warm-reads-summary.csv) · [Paired results](Database-Engine/src/test/round5/benchmark-round3-round4-comparison.csv).

### JFR and allocation

| Workers | R3 median bytes/call | R4 median bytes/call | R3 median CPU µs/call | R4 median CPU µs/call | Median GC time R3 → R4 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 3,572 | 4,238 | 300.59 | 297.54 | 0 → 0 ms |
| 1,000 | 4,086 | 4,905 | 28.55 | 25.12 | 43 → 45 ms |

Allocation rose approximately **19–20%**. R4 compares serialized values when the Redis payload and local copy contain independently decoded converter-backed values. At 1,000 workers, 947 R4 allocation samples included `PropertyRegistry.matchesValue`, and `CodeConverter.serialize` appeared in 1,372 R4 allocation samples versus 492 in R3. The converter comparison is a probable contributor to additional allocation. The verified equality semantics remain in place, and the data leave the causes of individual throughput differences open. [Comparison source](Database-Engine/src/main/java/me/trae/foundation/database/engine/registry/PropertyRegistry.java#L328) · [JFR event summary](Database-Engine/src/test/round5/profiling/jfr-event-summary.csv).

At 1,000 workers, the recordings had 25 versus 22 monitor-enter events above 5 ms, 4,669 versus 4,766 parks above 10 ms, and 64 versus 70 socket writes above 5 ms. Socket reads above 5 ms numbered zero versus one. These are event counts across JVM threads at the configured thresholds. JVM allocation and CPU counters include background threads and recording overhead. JFR allocation events are samples, and async Redis I/O and scheduler activity limit per-call attribution. Both revisions used the same profiling settings. Recording overhead was not separately isolated. [Recordings](Database-Engine/src/test/round5/profiling).

Peak sampled benchmark heap was **181.65 MiB** and peak sampled non-heap was **79.89 MiB**. The earlier round-four matrix recorded **164.38 MiB** and **85.58 MiB**, respectively, across a different set of phases. [Round-five samples](Database-Engine/src/test/round5/benchmark-warm-reads-raw.csv) · [Original matrix](#benchmark-results).

## Round-five retention and resource lifecycle

### Steady-state memory retention

Ten virtual workers ran for about three minutes against a fixed population of 2,000 entities. The workload completed 88,413 reads and 1,401 acknowledged updates, totaling **89,814 calls**. Independent PostgreSQL queries verified **2,000 rows and all 1,401 committed increments**. The test applied a 90,000-call ceiling and measured SQL state directly after the run. [Retention implementation](Database-Engine/src/test/round5/RoundFiveRetention.java) · [Authoritative result](Database-Engine/src/test/round5/retention-result.txt).

| Measurement | Result |
| --- | ---: |
| Retained heap after initial checkpoint GC | 16.045 MiB |
| Retained heap after final checkpoint GC | 16.221 MiB |
| Retained heap change | +0.176 MiB |
| Peak sampled steady-state heap | 166.30 MiB |
| Heap immediately before final checkpoint GC | 141.79 MiB |
| Committed heap at sampled checkpoints | 256 MiB |
| Peak sampled steady-state non-heap | 79.28 MiB |

The five-second active heap samples ranged from 23.79 to 166.30 MiB, with three natural collections during the active window. Used heap includes recent allocations, while committed heap is memory available to the JVM. Full GC was requested at the initial and final checkpoints to compare retained heap outside the active workload. These checkpoints and the intermediate samples establish short-duration evidence within a bounded entity population. Multi-day heap behavior remains unverified. [All memory samples](Database-Engine/src/test/round5/memory-retention.csv).

### Repeated entity churn

Each of **20 cycles** created, read, updated, and deleted 100 entities. All three tier stores returned to zero. LOCAL unique and group indexes, per-key locks, and in-flight requests also returned to zero. Redis returned to its dedicated database key-count baseline after every cycle, and property lookups verified deleted memberships. These assertions directly check the structures that own entity and coordination state.

| Cycle after checkpoint GC | Retained heap |
| ---: | ---: |
| 0 | 15.723 MiB |
| 5 | 16.048 MiB |
| 10 | 16.071 MiB |
| 15 | 16.078 MiB |
| 20 | 16.081 MiB |

Most of the measured increase occurred early. The difference between cycles 10 and 20 was about 10.23 KiB. [Churn assertions](Database-Engine/src/test/round5/RoundFiveRetention.java#L186) · [Cycle checkpoints](Database-Engine/src/test/round5/memory-retention.csv).

### Repeated resource lifecycle

All **ten** Engine and driver initialization and shutdown cycles returned to **one observer Redis client and four observer PostgreSQL sessions**. The lifecycle test sampled total Redis connections, including the connections made while Holders were open. The separate Redis lifecycle regression checks subscription cleanup. Platform threads returned to 23 after each shutdown and fell to 21 after final drain. The shared Redis executor used four daemon threads until JVM exit. The renewal queue reached zero approximately 20.1 seconds after the last shutdown. The repeated map cleanup assertions are recorded separately in the entity churn workload. [Lifecycle observations](Database-Engine/src/test/round5/lifecycle-retention.csv) · [Redis connection and subscription test](Database-Redis/src/test/java/me/trae/foundation/database/redis/RedisResourceLifecycleTest.java).

### Redis renewal queue after round five

Round five measured the earlier executor, whose canceled delayed tasks could remain in the queue until their scheduled delay elapsed. The queue drained to zero, and the observation was classified as temporary retention with no confirmed resource leak in the campaign.

The later change in `0e367f4` constructs a `ScheduledThreadPoolExecutor` and enables `setRemoveOnCancelPolicy(true)`. Canceled renewals are removed from the queue immediately. The provider still uses four daemon workers, the same 60-second lease and 20-second renewal interval, and the same acquisition, cancellation, token validation, and fencing paths. Round five's 90 cases and resource measurements predate the change. Focused post-change verification of immediate queue removal remains pending. [Current executor](Database-Redis/src/main/java/me/trae/foundation/database/redis/storage/RedisStorageProvider.java#L35) · [Round-five defect assessment](Database-Engine/src/test/round5/confirmed-defects.md).

## Reproducing tests

Run the commands from the Foundation repository root with JDK 25 on `JAVA_HOME`. The [Docker runner](Database-Engine/src/test/run-database-docker.ps1) expects `postgres:17-alpine` and `redis:7-alpine` to be available locally.

```powershell
docker pull postgres:17-alpine
docker pull redis:7-alpine
powershell.exe -NoProfile -ExecutionPolicy Bypass -File Database/Database-Engine/src/test/run-database-docker.ps1
```

The runner starts disposable PostgreSQL and Redis containers on loopback ports `25432` and `26379`, runs Maven and the Engine integration launcher, and removes the containers on exit. It uses fixed host ports so the restart cases can reconnect to the same endpoints. Override the bindings with `-PostgresPort` and `-RedisPort`, or pass `-Offline` when Maven artifacts are already cached.

To run the suites separately against disposable backends you already started, set these environment variables before running Maven and the launcher. The restart cases act on the named containers.

| Variable | Purpose |
| --- | --- |
| `FOUNDATION_TEST_POSTGRES_PORT`, `FOUNDATION_TEST_REDIS_PORT` | Enable backend suites and select the mapped loopback ports. |
| `FOUNDATION_TEST_POSTGRES_USER`, `FOUNDATION_TEST_POSTGRES_PASSWORD`, `FOUNDATION_TEST_POSTGRES_DATABASE` | PostgreSQL credentials and database name. |
| `FOUNDATION_TEST_REDIS_USERNAME`, `FOUNDATION_TEST_REDIS_PASSWORD` | Redis authentication when enabled. |
| `FOUNDATION_TEST_POSTGRES_CONTAINER`, `FOUNDATION_TEST_REDIS_CONTAINER` | Container names used by the restart tests. |
| `JAVA_HOME` | JDK 25 used by Maven and the Java launcher. |

```powershell
mvn -f Database/pom.xml -fae test
powershell.exe -NoProfile -ExecutionPolicy Bypass -File Database/Database-Engine/src/test/run-engine-integration.ps1
```

The [Engine launcher](Database-Engine/src/test/run-engine-integration.ps1) assembles its cross-module classpath from Surefire reports under each module's `target/surefire-reports`. Run Maven first to produce those reports. The combined Docker runner handles both steps and configures the backend variables.

### Benchmarks and comparison

Use the same disposable setup in a separate checkout and add `-Benchmarks` to run both original benchmark harnesses. The runner writes `benchmark-results.csv` and `benchmark-mutations.csv` under `Database/Database-Engine/src/test`, replacing those paths in that checkout. Preserve the published evidence and use the separate checkout for reruns.

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File Database/Database-Engine/src/test/run-database-docker.ps1 -Offline -Benchmarks
```

With the Maven reports and disposable backends already available, `run-engine-integration.ps1` also supports `-Benchmark` and `-MutationBenchmark`. Pass `-JavaOptions @('-Xms256m', '-Xmx1g', '-XX:+UseG1GC')` when invoking it from PowerShell to match the benchmark JVM settings.

The checked-in [comparison script](Database-Engine/src/test/compare-database-benchmarks.ps1) defaults to round-two baseline files and a round-three output. The following invocation adapts those filenames and metric labels in memory to compare round three with the current CSVs.

```powershell
$benchmarkDirectory = (Resolve-Path 'Database/Database-Engine/src/test').Path
$comparison = Get-Content -Raw (Join-Path $benchmarkDirectory 'compare-database-benchmarks.ps1')
$comparison = $comparison.Replace('$PSScriptRoot', '$benchmarkDirectory').Replace('$file-round2.csv', '$file-round3.csv')
$comparison = $comparison.Replace('round2 = $oldValue', 'round3 = $oldValue').Replace('round3 = $newValue', 'round4 = $newValue')
$comparison = $comparison.Replace('benchmark-comparison-round3.csv', 'benchmark-comparison-round4.csv')
& ([ScriptBlock]::Create($comparison))
```

The script checks workload, worker count, and attempt count before comparing each row. Percentage change uses the previous value as the baseline. A zero baseline leaves the percentage blank and retains the absolute delta.

### Round-five campaign

Use the pre-optimization baseline revision `343183b5aa4101470bb851f816f9266d848d628d` in a separate checkout. Copy the campaign's Java and PowerShell sources into a fresh `Database/Database-Engine/src/test/round5-reproduction` directory in that checkout. The initializer checks that the production sources and build inputs match R4 before building the historical overlay. Keep the captured evidence directory for reference. Download the Docker images and cache Maven dependencies before invoking the offline regression runner. [Reproduction guide](Database-Engine/src/test/round5/reproduction.md) · [Initializer](Database-Engine/src/test/round5/Initialize-RoundFive.ps1).

```powershell
$round = 'Database/Database-Engine/src/test/round5-reproduction'
$jdk = $env:JAVA_HOME
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Initialize-RoundFive.ps1"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Run-Regression.ps1" -Phase Baseline -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Invoke-Workloads.ps1" -Phase Compare -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Invoke-Workloads.ps1" -Phase Retention -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Run-Regression.ps1" -Phase Final -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Summarize-RoundFive.ps1"
& "$jdk/bin/java.exe" -Xmx256m "$round/SummarizeRoundFiveJfr.java" "$round/profiling" | Set-Content -Encoding ascii "$round/profiling/jfr-event-summary.csv"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Initialize-RoundFive.ps1" -Cleanup
```

`Baseline` runs the original 86 cases. `Final` adds the four integration tests for a combined 90. `Compare` runs the paired warm-read workloads and writes JFR recordings. `Retention` runs steady state, entity churn, and the resource lifecycle workload. The scripts write evidence in the fresh directory, separate from the published run. [Regression runner](Database-Engine/src/test/round5/Run-Regression.ps1) · [Workload runner](Database-Engine/src/test/round5/Invoke-Workloads.ps1) · [JFR summarizer](Database-Engine/src/test/round5/SummarizeRoundFiveJfr.java).

## Verification evidence

| Evidence | Files |
| --- | --- |
| Automated results | [Test results by module](Database-Engine/src/test/round5/test-results.csv), [baseline Surefire](Database-Engine/src/test/round5/baseline-surefire.csv), [baseline integration](Database-Engine/src/test/round5/baseline-integration.txt), [final Surefire](Database-Engine/src/test/round5/final-surefire.csv), [final integration](Database-Engine/src/test/round5/final-integration.txt) |
| Historical rounds | [Testing progression](#testing-progression), [round-two read results](Database-Engine/src/test/benchmark-results-round2.csv), [round-three read results](Database-Engine/src/test/benchmark-results-round3.csv), [round-four read results](Database-Engine/src/test/benchmark-results.csv), [original benchmark matrix and comparison files](#benchmark-results) |
| Raw controlled benchmarks | [Per-run metrics including warm-ups](Database-Engine/src/test/round5/benchmark-warm-reads-raw.csv), [distribution statistics](Database-Engine/src/test/round5/benchmark-warm-reads-summary.csv), [R3/R4 paired differences](Database-Engine/src/test/round5/benchmark-round3-round4-comparison.csv) |
| Comparative analysis and JFR | [Comparison analysis](Database-Engine/src/test/round5/benchmark-analysis.md), [all recordings](Database-Engine/src/test/round5/profiling), [sample R3 recording](Database-Engine/src/test/round5/profiling/warm-1000-1-R3.jfr), [paired R4 recording](Database-Engine/src/test/round5/profiling/warm-1000-1-R4.jfr), [JFR event and stack analysis](Database-Engine/src/test/round5/profiling/jfr-event-summary.csv) |
| Memory and lifecycle | [Memory and churn samples](Database-Engine/src/test/round5/memory-retention.csv), [lifecycle measurements](Database-Engine/src/test/round5/lifecycle-retention.csv), [authoritative state check](Database-Engine/src/test/round5/retention-result.txt), [host and Docker utilization](Database-Engine/src/test/round5/resource-usage.csv) |
| Test and workload source | [Round-five integration tests](Database-Engine/src/test/round5/RoundFiveIntegrityTest.java), [controlled benchmark](Database-Engine/src/test/round5/RoundFiveWarmReads.java), [retention and lifecycle workloads](Database-Engine/src/test/round5/RoundFiveRetention.java), [test coverage summary](Database-Engine/src/test/round5/test-coverage-summary.md) |
| Reproduction and environment | [Round-five reproduction](Database-Engine/src/test/round5/reproduction.md), [round-five environment and deadlines](Database-Engine/src/test/round5/environment.txt), [round-four environment](Database-Engine/src/test/benchmark-environment.txt) |
| Final reports | [Verification report](Database-Engine/src/test/round5/verification-report.md), [defect assessment](Database-Engine/src/test/round5/confirmed-defects.md), [Git and resource audit](Database-Engine/src/test/round5/audit.txt) |

## Production readiness

The round-five release gate passed for the tested revision and scope. The framework is ready for application-level integration under those criteria. Tests cover real backend interruptions, concurrent mutations, tenant isolation, crash and lease scenarios, and bounded cleanup. Focused verification of the later Redis executor optimization remains pending.

### Planned OVH verification

The planned campaign will use dedicated Linux infrastructure to measure sustained higher-throughput workloads, longer memory retention, larger datasets, higher operation counts, multiple independent JVMs, and production-like connection pools. Native Linux profiling and long-duration resource monitoring will support capacity measurements under defined configurations. Multi-machine workloads are planned where the infrastructure permits.

Multi-day production stability, maximum sustainable throughput, large-scale multi-machine behavior, and large-scale network partitions remain unverified. PostgreSQL and Redis replica failover, cluster-aware consistency, and horizontal sharding sit outside the measured framework scope. The development-PC runs provide a reproducible baseline for the future campaign.

Return to the [Database guide](README.md) or follow [installation and configuration](INSTALLATION.md).
