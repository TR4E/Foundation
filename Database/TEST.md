<h1 align="center">Database Testing</h1>

<p align="center">Regression tests, real backend interruptions, benchmarks, and resource lifecycle checks through Round Seven.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://www.postgresql.org/"><img alt="PostgreSQL 17" src="https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white"></a>
  <a href="https://redis.io/"><img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white"></a>
</p>

<p align="center"><strong>Targeted Redis coherence · 100/100 across 16 focused checks · Historical Unified 700/700 · Historical Windows and native Ubuntu Ultimate 100/100</strong></p>

[Database guide](README.md) · [Installation](INSTALLATION.md) · [Verification evidence](#verification-evidence) · [Reproduce the results](#reproducing-tests)

## Contents

<details>
<summary>On this page</summary>

- [Latest verification](#latest-verification)
  - [Focused query verification](#focused-query-verification)
  - [Focused PostgreSQL property storage](#focused-postgresql-property-storage)
  - [Targeted Redis coherence](#targeted-redis-coherence)
  - [Focused snapshot replacement recheck](#focused-snapshot-replacement-recheck)
  - [Windows cache and bulk retrieval campaign](#windows-cache-and-bulk-retrieval-campaign)
  - [Earlier Windows recovery recheck](#earlier-windows-recovery-recheck)
  - [PostgreSQL recovery and lifecycle](#postgresql-recovery-and-lifecycle)
  - [Post-fix performance](#post-fix-performance)
- [Historical round-five results](#overall-results)
- [Module scores](#module-scores)
- [Technical quality scores](#technical-quality-scores)
- [Testing progression](#testing-progression)
- [Verified reliability](#verified-reliability)
  - [Round-five integration tests](#round-five-integration-tests)
- [Benchmark environment](#benchmark-environment)
- [Historical benchmark results](#benchmark-results)
- [Round-five controlled warm-read comparison](#round-five-controlled-warm-read-comparison)
- [Round-five retention and resource lifecycle](#round-five-retention-and-resource-lifecycle)
- [Round-seven numerical mutations](#round-seven-numerical-mutations)
- [Round Seven fix verification](#round-seven-fix-verification)
- [Unified Rounds 1–7 verification](#unified-rounds-17-verification)
- [Unified Rounds 1–7 recheck](#unified-rounds-17-recheck)
- [Current campaign readiness](#current-campaign-readiness)
- [Reconstructed Round One and Round Two verification](#reconstructed-round-one-and-round-two-verification)
- [Current unified scoring](#current-unified-scoring)
- [Shared runner verification](#shared-runner-verification)
- [Reproducing tests](#reproducing-tests)
- [Verification evidence](#verification-evidence)
- [Production readiness](#production-readiness)

</details>

## Latest verification

### Focused query verification

**8/8 distinct tests passed** sequentially on Java 25 with disposable PostgreSQL 17 and Redis 7. [PostgreSQL cases](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresQueryTest.java) · [Holder integration cases](Database-Engine/src/test/integration/EntityQueryIntegrationTest.java).

| Case | Result |
| --- | --- |
| PostgreSQL scalar queries | Passed scalar ranges and inclusion, temporal comparison, literal strings and injection-shaped operands, AND and OR groups, sort and limit, and tenant isolation. |
| PostgreSQL collections | Passed native array membership and exact list equality, order-independent set and map equality, null members, and same-entry map matching. |
| PostgreSQL JSONB paths | Passed custom object equality, bound nested paths, scalar type checks, and distinct missing, JSON null, and SQL NULL behavior. |
| PostgreSQL compatibility | Passed converted equality and legacy exact lookup. Opaque collection equality and ordering on converted values were rejected. |
| LOCAL Holder | Passed typed conditions, validation, existing exact indexes, sorting, a single-result limit, and detached results. |
| Redis Holder | Passed indexed equality, entity ID ordering, a single-result limit, and rejection of unsupported conditions. The group query used one `HMGET` and zero `HGET` calls. |
| Mixed-tier Holder | Returned a PostgreSQL-only row alongside cached rows, reconstructed MEMORY values with one PostgreSQL checkout and one Redis `HMGET`, and returned a pinnable snapshot. |
| JSONB through the Holder | Returned detached mutable JSONB values and rejected an unregistered descriptor. |

The final PostgreSQL test run reported **2.230 seconds** for four tests. The first Holder run reported **3.303 seconds** for four tests, and a follow-up ran three directly affected Holder cases in **3.240 seconds**. Maven used a 512 MiB heap cap and test JVMs used a 1 GiB cap. Each disposable backend was capped at one CPU and 256 MiB. Historical campaign results and scores retain their original revision scope.

#### Map equality and API compatibility correction

Three targeted test invocations passed sequentially. The existing PostgreSQL collection case passed in **1.377 seconds**. The two Holder cases passed in **2.170 seconds** under the same resource caps. [PostgreSQL collection case](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresQueryTest.java) · [Holder correction cases](Database-Engine/src/test/integration/EntityQueryIntegrationTest.java).

- LOCAL and PostgreSQL returned the same IDs for decimal-key maps with reordered entries, scale-equivalent keys, repeated equivalent pairs, different pair multiplicities, and SQL NULL. The PostgreSQL equality query used one connection checkout.
- Record operands with mutable components and serializable operands stayed detached after mutations to both the originals and the copies returned from `getOperands()`. Unsupported operands and a mismatched single-element `contains` condition were rejected.
- Java 25 compiled valid typed calls and a typed null. It rejected mismatched operands for `containsAll`, `containsAny`, `containsKey`, `containsValue`, and `containsEntry`. Both bare-null Holder calls were ambiguous. The existing single-element `contains` call with a mismatched element compiled and was rejected by property metadata validation.

The earlier mixed-tier checkout, Redis batching, and snapshot results remain the verification evidence for those paths.

#### Final query API verification

Java 25 compiled all six legacy exact-value calls with bare `null`, covering one-result and all-results lookups with default tiers, a single tier, and a tier set. It compiled correctly typed calls to the renamed condition methods and rejected an integer element for `List<String>`, a string element for `Set<UUID>`, and the string-only `contains` factory on a list property.

Two directly affected PostgreSQL cases passed in **1.634 seconds**. Five directly affected Holder cases passed in **3.680 seconds**. The mixed-tier case again measured one PostgreSQL checkout, one Redis `HMGET`, and zero Redis `HGET` calls while returning an uncached authoritative row and a pinnable snapshot. Verification was sequential under the existing resource caps. [PostgreSQL query tests](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresQueryTest.java) · [Holder query tests](Database-Engine/src/test/integration/EntityQueryIntegrationTest.java).

#### Multi-tier query and lookup correction

**13 distinct focused cases passed** sequentially. Four PostgreSQL cases passed in **1.931 seconds**. Seven Holder cases passed initially in **3.974 seconds**, two additional Holder cases passed during a three-case follow-up in **3.795 seconds**, and the two Holder index cases passed after the indexed OR change in **1.930 seconds**. Java 25 accepted all six legacy bare-null signatures and rejected mismatched condition types, a different entity type in a nested group, and the obsolete no-argument query factory.

| Verification | Observed result |
| --- | --- |
| LOCAL and Redis under PostgreSQL authority | Both returned the requested cache contents. The combined cache query suppressed a stale LOCAL duplicate when Redis held a different version. |
| Redis cursor and index execution | A 160-match query spanned multiple hash cursor pages and returned each UUID once. An overlapping indexed OR query returned two UUIDs and performed zero `HSCAN` calls. The indexed group used one `HMGET` and zero `HGET` calls. |
| Expiration and JSON paths | LOCAL omitted an expired entry while PostgreSQL still returned it. Redis omitted an expired hash entry that was still physically present and evaluated the remaining record path. |
| Native PostgreSQL and mixed-tier retrieval | SQL retained tenant isolation, native sorting and limits, array and JSONB matching, and map multiplicity. The three-row mixed-tier lookup used one PostgreSQL checkout, one Redis `HMGET`, and zero Redis `HGET` calls. It returned a PostgreSQL-only row and a pinnable result. |

Each disposable backend was capped at one CPU and 256 MiB. Maven used a 512 MiB heap cap, and test JVMs used a 1 GiB heap cap. These focused checks retain their own scope alongside the historical results. [PostgreSQL query cases](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresQueryTest.java) · [Holder cases](Database-Engine/src/test/integration/EntityQueryIntegrationTest.java).

#### JSON path and LOCAL coherence follow-up

The PostgreSQL parity case passed in **1.450 seconds**. It compared PostgreSQL results with the Java predicate for nested records and maps, collections and arrays, byte and character arrays, numeric comparisons, offset-sensitive equality, explicit nulls, and missing paths. At the time, the shared behavior covered record paths. The shared mapper follow-up below covers Jackson bean and serializer mappings.

Four Holder cases passed sequentially in **3.591 seconds**. The new LOCAL case read pinned state with zero PostgreSQL checkouts and zero Redis `HGET`, `HMGET`, or `HSCAN` calls. A second Holder deleted the entity, the LOCAL result disappeared, and the previous snapshot was rejected for pinning. The affected regressions retained the mixed-tier **one checkout, one `HMGET`, zero `HGET`** result and the indexed Redis fast path. The previous 13 focused cases remain recorded above.

#### Shared Jackson mapping follow-up

Six directly affected cases passed sequentially. Three PostgreSQL cases passed in **1.807 seconds**, covering JSON path parity for structured values, explicit JSON null versus missing and SQL null, and existing native array and JSONB equality. The existing Holder checks for detached PostgreSQL records and Redis paths with expiration both passed. The new cross-tier Holder case passed in a **3.064-second** JUnit run with disposable PostgreSQL and Redis. It checked annotated bean names, a custom serializer and deserializer, nested typed map entries, converter-backed JSON, null and missing paths, and isolation after mutating saved and returned beans. It also verified that ordinary predicates skipped JSON conversion and that repeated paths reused the bean's serialized tree. The previous backend operation counts remain historical evidence. [PostgreSQL cases](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresQueryTest.java) · [Holder cases](Database-Engine/src/test/integration/EntityQueryIntegrationTest.java).

### Focused MEMORY expiration correction

Ten focused cases passed sequentially against disposable PostgreSQL 17 and Redis 7. Under the corrected contract, a `MEMORY` property uses the Holder's normal cache deadlines. The earlier indefinite-retention expectations remain historical evidence for the superseded contract.

| Case | Verified result |
| --- | --- |
| LOCAL and Redis expiration | LOCAL expired first and a live Redis copy supplied MEMORY. Expired Redis payloads were ignored by cached predicates, bulk reconstruction, and mutation snapshots before physical cleanup. PostgreSQL reconstruction supplied the default. |
| LOCAL policies | Equivalent Holders with and without MEMORY followed the same cache admission and expiry rules without Redis. AUTOMATIC, MANUAL, and HYBRID worked with their existing pinning and unpinning behavior. |
| Authoritative caches | LOCAL and Redis kept MEMORY searchable under their existing authoritative lifetimes. |
| Temporary ownership | LOCAL and Redis rejected duplicates with live owners and allowed expired owners to release their keys. Redis expiry cleaned group membership. When Redis released a unique value before LOCAL, LOCAL retained the pinned owner and Redis accepted the new owner. |
| Persistent ownership | A Redis reservation for a persistent property remained in force after its cache payload expired when PostgreSQL had no corresponding unique index. |
| Independent JVM | The peer read and updated MEMORY through Redis. The parent received invalidation, retained its pin, and read the new value. PostgreSQL had no MEMORY column and the row's `xmin` and revision were unchanged. |
| Mixed-tier query | One PostgreSQL checkout, one Redis `HMGET`, and zero Redis `HGET` calls. The query retained authoritative results and returned a pinnable snapshot. |

Maven used a 512 MiB heap cap. The parent test JVM used 1 GiB, the peer used 192 MiB, and each backend was capped at one CPU and 256 MiB. The disposable backends were stopped after the checks. [Cache policy and index cases](Database-Engine/src/test/cache/CacheConfigurationTest.java) · [Cross-JVM case](Database-Engine/src/test/cache/CacheCoherenceTest.java) · [Redis reservation cases](Database-Engine/src/test/integration/MemoryReservationRecoveryTest.java) · [Mixed-tier query](Database-Engine/src/test/integration/EntityQueryIntegrationTest.java).

### Focused MEMORY reservation partial-commit correction

Before the correction, a STANDALONE Holder reconstructed a pinned entity's unique `MEMORY` value from LOCAL after Redis expiration. Another entity had already acquired the same value in Redis. The update invoked its failure callback after PostgreSQL changed the row and advanced its revision from **1 to 2**. The attempted update also evicted the LOCAL copy and added the new Redis group membership.

Seven cases passed sequentially after the correction. Both persistent and MEMORY-only updates rejected a competing live reservation with one failure callback and zero success callbacks. The tests compared the full PostgreSQL row, including `xmin` and revision, and confirmed the competing owner, pinned LOCAL value, and index memberships were preserved. An uncontested expired reservation was reacquired, and a live reservation kept its existing fast path. Changed values recovered an expired competing reservation with one invocation of the update consumer, with and without a persistent change. A PostgreSQL constraint failure rolled back the newly acquired MEMORY and persistent reservations and preserved the original persistent owner.

The two successful unchanged-value updates each used **one PostgreSQL checkout** and **one Redis `HMGET`**. The live snapshot used seven Redis `HGET` calls. The expired snapshot used ten, including the existing expired-payload lookup and the two `HGET` calls in the pre-commit reservation path. The checks used a 512 MiB Maven heap, a 1 GiB test JVM heap, and disposable PostgreSQL 17 and Redis 7 backends capped at one CPU and 256 MiB each. [Focused cases](Database-Engine/src/test/cache/CacheConfigurationTest.java).

### Focused PostgreSQL property storage

All **4/4** focused tests passed sequentially on Java 25 against a disposable PostgreSQL 17 instance. [PostgresPropertyStorageTest](Database-Postgres/src/test/java/me/trae/foundation/database/postgres/PostgresPropertyStorageTest.java).

| Scope | Verified result |
| --- | --- |
| Property factories | `createList`, `createSet`, and `createMap` expose the declared collection types and component metadata. |
| Native arrays | Scalar lists and sets round-trip through PostgreSQL, including null elements, empty lists, and SQL null on update. |
| JSONB | Custom records, typed lists, sets, and maps round-trip. Coverage includes object keys, precise decimal values, and nullable values. |
| BYTEA and schema compatibility | Legacy Kryo collections and raw bytes remain readable after schema initialization rejects an incompatible typed declaration. |

This run covered property storage and schema compatibility. Historical verification and benchmark results below retain their original scope.

### Targeted Redis coherence

The initial Windows focused run passed **13/13** sequential checks on Java 25 with disposable PostgreSQL and Redis in **26.469 seconds**, including test compilation, backend setup, and cleanup. A separate **19.609-second** follow-up passed the **three outstanding checks**. All 55 production fingerprints matched. Neither run repeated Unified, Ultimate, or native Ubuntu verification.

| Scope | Verified result |
| --- | --- |
| Four-instance routing | PROXY-01 and HUB-01 received all Player1 invalidations. PROXY-02 and HUB-02 received zero Player1 messages. HUB-02 held Player2 and could update and delete Player1 without a LOCAL copy of that account. Update preserved the peer's pin, deletion cleared it, and an interested publisher ignored its own event. |
| Scope and cache policy | `AUTOMATIC`, `MANUAL`, and `HYBRID` shared targeted routing. A Holder without LOCAL published successfully, an unpinned MANUAL Holder stayed uncached, and a STANDALONE Holder opened no coherence subscription. Namespace, tenant, and Redis database channel names kept their interests separate. |
| Snapshot and bulk safety | A point read waited for subscription acknowledgement. Received invalidations retired overlapping point, bulk, and replacement snapshots. Pinning the fresh replacement issued zero Redis commands and checked out zero PostgreSQL connections. Pruning retained active reads and live or pinned snapshots. A competing read re-established an interest after pruning. |
| Lifecycle and recovery | One scheduled expiration pass pruned an unused interest. A targeted Pub/Sub disconnect restored all 12 entity subscriptions. Injected lost subscribe and unsubscribe acknowledgements were recoverable. Engine shutdown flushed a buffered mutation before closing coherence and cleared the tested interest map. |

The same four Pub/Sub connections recorded **four deliveries per namespace broadcast** and **two deliveries per targeted event**, a **50% reduction** in this topology. Each PostgreSQL-backed update or deletion published two events, so the targeted path delivered **four messages per mutation**. Redis still publishes a namespace signal for active bulk readers. Fan-out depends on the actual subscribers at publish time. [Routing checks](Database-Engine/src/test/cache/TargetedRoutingTest.java).

| Bounded measurement | Result |
| --- | --- |
| Cold Holder read with subscription establishment | **6.41 ms**, one additional `SUBSCRIBE`. |
| Warm Holder reads that reused the subscription | **5.08 ms mean** across 20 calls, zero additional `SUBSCRIBE` commands. |
| Explicit prune of one unused interest | **1.25 ms**, one `UNSUBSCRIBE`. |
| Bulk read of 12 rows | **12.59 ms**, one PostgreSQL checkout, one namespace `SUBSCRIBE`, one batched entity `SUBSCRIBE`, and one namespace `UNSUBSCRIBE`. |
| JVM samples around the point and prune probe | **187.50 ms** of process CPU time. Used heap rose from **46.99 MiB to 47.99 MiB** between samples. |

Read timings include backend work and provide a short-run observation. The CPU and heap samples include the surrounding test activity. The initial assessment awarded **94/100**. [Interest checks](Database-Engine/src/test/cache/TargetedInterestTest.java) · [Acknowledgement and pruning checks](Database-Engine/src/test/cache/TargetedSubscriptionFailureTest.java) · [Bulk handover regression](Database-Engine/src/test/cache/BulkSnapshotTest.java).

The follow-up preserved those 94 points and earned the remaining six for a cumulative **100/100**. Routing earned 25/25, policy compatibility 15/15, snapshot and concurrency 25/25, lifecycle and recovery 20/20, and performance and resources 15/15. No production defect was confirmed.

- **Pinning and pruning.** Both operations were blocked at the same LOCAL monitor before the test released it. They completed without deadlock and retained the required subscription, with zero Redis commands and zero PostgreSQL checkouts during the overlap. A subsequent invalidation retired the snapshot and made it ineligible to repopulate LOCAL.
- **Lifecycle.** One startup and shutdown cycle measured Redis clients at **1 → 3 → 1** and associated Lettuce and Database threads at **4 → 9 → 4**. The exact baseline client and associated thread identities returned, and the subject subscription count returned to zero. Total JVM threads were **13 → 20 → 16**. The three extra JVM threads were outside the associated thread set.
- **Matched performance.** Each window published **384** alternating update and deletion events across four equally configured instances using the actual legacy and targeted publisher paths. Each variant received a 48-event warm-up per window, and the second pair reversed the run order.

| Pair | Path | Deliveries | Wall time | JVM CPU | Used heap start → sampled peak |
| ---: | --- | ---: | ---: | ---: | ---: |
| 1 | Legacy broadcast | 1,536 | 403.45 ms | 1,125.00 ms | 12.81 → 20.81 MiB |
| 1 | Targeted | 768 | 285.23 ms | 500.00 ms | 13.54 → 19.54 MiB |
| 2 | Targeted | 768 | 283.37 ms | 484.38 ms | 13.67 → 19.67 MiB |
| 2 | Legacy broadcast | 1,536 | 273.50 ms | 515.63 ms | 14.21 → 20.21 MiB |

Targeted delivery halved notifications in both pairs and used less sampled JVM CPU. Used heap rose 6 MiB in each targeted window, versus 8 MiB and 6 MiB for legacy. Targeted took longer in the second pair. These short windows measure invalidation delivery and cannot establish sustained throughput or retained heap.

The previous revision's recorded results remain **Unified 700/700**, **Windows Ultimate 100/100**, and **native Ubuntu Ultimate 100/100**. The previously reported eight-hour Ubuntu soak completed **14,400,000** successful operations with zero failures, within **14,490,047** successful Ultimate workload calls with zero failures. Those native Ubuntu figures are historical and the native archive was unavailable for this focused review.

### Focused snapshot replacement recheck

All **4/4** checks passed sequentially on Windows with Java 25 and disposable PostgreSQL 17.11 and Redis 7.4.12 backends. The focused run took **13.766 seconds**, including test compilation, backend setup, and cleanup. All 53 production source and resource fingerprints matched before and after the run.

| Check | Verified result |
| --- | --- |
| [`redisSnapshotDiscoveredAfterMissedInvalidationCanBePinned`](Database-Engine/src/test/cache/CacheCoherenceTest.java#L97) | Rejected stale `10` and pinned fresh `42`. LOCAL contained `42`. The pin attempts issued zero Redis commands and checked out zero PostgreSQL connections. |
| [`pointLookupOverlappingReceivedInvalidationCannotRegisterItsRetiredSnapshot`](Database-Engine/src/test/cache/CacheCoherenceTest.java#L142) | A received invalidation prevented the overlapping read from registering its retired snapshot. The next verified snapshot could be pinned. |
| [`replacementReadOverlappingReceivedInvalidationCannotRegisterItsRetiredSnapshot`](Database-Engine/src/test/cache/CacheCoherenceTest.java#L181) | The peer missed the first notification and received the second while the Redis replacement was in flight. The retired token could neither register nor pin `42`. The next verified snapshot, `84`, could be pinned. |
| [`rememberReplacementRetiresPreviousPointAndBulkRegistrations`](Database-Engine/src/test/cache/PinSnapshotRegistryTest.java#L29) | Replacement retired previous point and bulk registrations and registered the fresh copy by identity. A retired token could neither replace nor invalidate the current registration, and ending the retired read preserved it. |

The fresh-snapshot pinning defect is resolved in these checks. There are **no outstanding confirmed production defects**. A zero-I/O pin depends on the Holder's local state and observed invalidations. A peer that misses a notification learns about the changed value when a later read checks Redis. This recheck ran only the four listed cases. The full Unified and Ultimate campaigns predate the final pinning fix. Native Ubuntu verification of the final fix remains pending explicit authorization.

### Windows cache and bulk retrieval campaign

The historical Windows campaign preceded the final snapshot replacement fix. Both runners exited `1` because the separate cache suite passed **23/24** cases and reproduced the fresh-snapshot pinning defect that the focused recheck later resolved. Their historical rubric scores stand as recorded.

| Campaign or scope | Recorded result |
| --- | --- |
| Unified Rounds 1–7 | **700/700**, with 100/100 in each round. **139/139** historical cases and **16/16** reconstruction cases passed. The original 48 benchmark phases completed **580,000** calls with zero errors. |
| Ultimate, bounded Windows campaign | **100/100**, with **11/11** historical categories passed. The **180.095-second** mixed soak completed **90,000** calls with zero errors and reconciled **18,000** committed increments across **2,000** durable entities. P99 was **96.47 ms** at **499.74 ops/sec**. |
| Numerical reconciliation | **117,301,440** submissions reconciled across 36 phases, including every submission in the 100-million-call workload across 2,000 entities. |
| Cache expiration and retention | All **66** configurations passed. Scheduled eviction was observed at **306.56 seconds** for LOCAL and **606.67 seconds** for Redis. The 1,025-entry backlog drained in **5.63 seconds**. Five registry retention waves each returned from 2,000 tracked IDs to zero. |
| Lifecycle and backend recovery | All **100** Ultimate lifecycle cycles passed. Redis clients, PostgreSQL sessions, and both scheduler counts returned to baseline. The renewal queue emptied. All three abrupt restart cycles per backend passed. |

The bulk `findAllByProperty()` path reduced PostgreSQL checkouts from **33 to one** for 32 matches. Groups of 100, 1,000, 2,000, and 2,500 each used one PostgreSQL checkout and one Redis `HMGET` to reconstruct `MEMORY` values, with zero per-entity `HGET`s. PostgreSQL-backed group reads leave eligible caches untouched. Point reads still populate them. [Checkout regression](Database-Engine/src/test/cache/RedisCacheTest.java) · [Bulk reconstruction tests](Database-Engine/src/test/cache/BulkSnapshotTest.java).

| Workers | Successful 2,000-entity lookups | Lookups/sec | Mean latency | P99 latency |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 385 | 76.50 | 12.97 ms | 25.17 ms |
| 10 | 789 | 155.66 | 63.33 ms | 184.55 ms |
| 100 | 871 | 166.38 | 575.63 ms | 1,342.18 ms |

Each group measurement completed without errors in a window of about five seconds. The earlier matched one-worker measurement completed a single call at **18.13 seconds**, and the earlier ten-worker run timed out. The Unified warm-read replay measured a median of **133,173.98 ops/sec** over five 1,000-worker runs. The Ultimate soak sampled **56.44 MiB** peak heap and **85.33 MiB** peak non-heap, with post-GC heap checkpoints of **16.66 MiB** and **18.42 MiB**. These measurements apply to the recorded workloads and quotas.

The local Windows archives are `foundation-db-20261207t155430z-4cda7f65.tar.gz` (Unified) and `foundation-db-20261207t164010z-31ee1879.tar.gz` (Ultimate). They contain the source fingerprints, score reports, checkout counts, benchmark CSVs, and phase logs. The focused `four-focused-tests.log` and `audit.txt` are separate from those campaigns.

### Earlier Windows recovery recheck

The Windows post-fix campaign used JDK 25.0.5.0.3 and Docker Desktop with disposable PostgreSQL 17.11 and Redis 7.4.12 backends. Its production source fingerprints matched across the focused, Unified, bounded Ultimate, and performance comparison runs. The figures below are transcribed from the previous verified Windows report. The four raw archives from that recheck are unavailable in this checkout.

The Windows archive names were `foundation-db-20261206t090622z-64aa8979.tar.gz` (focused), `foundation-db-20261206t095248z-7e7a2cad.tar.gz` (Unified), `foundation-db-20261206t091130z-a87597ea.tar.gz` (bounded Ultimate), and `foundation-db-20261206t103644z-ba003ff8.tar.gz` (performance comparison).

| Campaign | Result |
| --- | --- |
| Windows focused recovery recheck | 90/90 baseline tests, 50/50 abrupt PostgreSQL restarts, and 100/100 lifecycle cycles passed. |
| Windows Unified Rounds 1–7 | 139/139 unique tests and 16 separate reconstruction tests passed. Zero failed, skipped, or aborted automated cases. **665.15/700**, exit 1, release gate incomplete. |
| Windows bounded Ultimate | 90/90 baseline tests and 5/5 Round Six additions passed. **100/100**, exit 0, all 11 scored categories passed. The 180.08-second soak reconciled 17,999 committed increments across 2,000 durable entities. |
| Native Ubuntu Unified, earlier recheck | Post-fix results unavailable for archive review. |
| Native Ubuntu three-hour Ultimate, earlier recheck | Archive unavailable. Score, elapsed duration, operation counts, reconciliation, and release verdict are unverified here. |

| Round | Windows Unified score |
| --- | ---: |
| One | 91.67/100 |
| Two | 91.67/100 |
| Three | 95.45/100 |
| Four | 95.45/100 |
| Five | 90.91/100 |
| Six | 100/100 |
| Seven | 100/100 |
| **Combined** | **665.15/700** |

The 48-phase Windows Unified matrix attempted 580,000 calls. The 1,000-worker create phase recorded 141 rejections. The captured cause was a HikariCP checkout timeout at the configured three-second limit while its four connections were active. Pool sampling across both Engines showed a peak of 996 waiters. PostgreSQL row-count and cleanup assertions passed. The shared zero-error requirement reduced the scores for Rounds One through Five. Round Seven reconciled **117,301,440 submissions** across 36 phases, including **100 million calls** reconciled across 2,000 entities. The historical-source preservation report did not affect the current score. No new production defect was confirmed.

### PostgreSQL recovery and lifecycle

After an abrupt PostgreSQL restart, a stale pooled connection could fail while acquiring the session advisory lock. `PostgresStorage.execute(UUID, Supplier<Value>)` evicts the connection on a failed lock acquisition and retries once for SQLSTATE class `08` if the supplier has yet to start. Once the supplier begins, failures propagate without replay, including an ambiguous commit outcome. Unrelated SQLSTATEs follow the original failure path. This retry applies to the advisory-lock operation. Ordinary queries and pool checkout deadlines keep their own behavior. [Storage implementation](Database-Postgres/src/main/java/me/trae/foundation/database/postgres/storage/PostgresStorage.java#L170) · [Retry boundaries](Database-Engine/src/test/round6/RoundSixPostgresRetryChecks.java).

Across 50 abrupt restarts, the first public read and write after verified readiness each succeeded with one retry through separate pools. The harness checked PostgreSQL rows and revisions, Redis entity and index state, LOCAL repopulation, and removal of old unique and group entries. All 50 writes committed once. Advisory locks, pooled borrows, and thread-local contexts cleared. The bounded Ultimate campaign also passed three PostgreSQL and three Redis abrupt restarts. [Restart and index harness](Database-Engine/src/test/round6/RoundSixPostgresRecovery.java).

The corrected fixture closes each Engine, including the observer, before its drivers. The focused and bounded Ultimate runs each completed 100 cycles. After each cycle, the focused run reported one observer Redis client, four observer PostgreSQL sessions, one observer buffer scheduler, baseline Pub/Sub channels, and an empty lease-renewal queue. Platform threads started at 16, peaked at 21, and finished at 20. Entity, LOCAL index, per-key lock, and in-flight entries returned to their asserted baselines. [Lifecycle fixture](Database-Engine/src/test/round6/RoundSixLifecycle.java).

### Post-fix performance

| Workload | Windows result |
| --- | --- |
| Unified distributed warm ID reads, 1,000 workers | Median 161,441.95 ops/sec and median P99 14.153 ms over five measured windows. |
| Ultimate original 48-phase matrix | 580,000 calls, zero errors. At 1,000 workers, LOCAL ID reads reached 26,799,547.76 ops/sec, PostgreSQL ID reads reached 6,626.90 ops/sec with P99 262.43 ms, and distributed indexed updates reached 390.82 ops/sec with P99 2,523.84 ms. |
| Ultimate mixed soak, 10 workers, 2,000 entities | 89,996 successful calls, zero errors, 499.76 ops/sec, and P99 96.47 ms. Post-GC heap checkpoints were 17,324,512 and 19,097,784 bytes. |
| Matched indexed updates, five runs per variant | Median 152.18 ops/sec with the retry wrapper removed in a test build and 144.83 ops/sec with it enabled, a 4.8% decrease. The ranges overlapped and all ten runs completed without errors. |

The matched updates used four workers, 100 entities, and approximately five seconds per run. A separate create-burst diagnostic reproduced pool checkout timeouts with both variants. These measurements did not establish a regression attributable to the retry. Warm-read windows, burst stress, and the rate-limited soak measure different paths and should be compared only with equivalent phases.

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

The baseline run passed 42 Maven Surefire cases and 44 cross-module Engine integration cases, including 15 parameterized invocations. The final run passed the same 42 Surefire cases and 48 integration cases. Benchmark calls, sampled measurements, churn cycles, and lifecycle iterations are reported separately. [Round Five verification report](Database-Engine/src/test/round5/etc/verification-report.md) · [module test totals](Database-Engine/src/test/round5/csv/test-results.csv) · [Final Surefire results](Database-Engine/src/test/round5/csv/final-surefire.csv).

## Module scores

The table records the historical Round Five assessment. The later Windows Unified run passed the same standalone module counts for API, LOCAL, Redis, PostgreSQL, and Concurrency, plus 105/105 Engine and cross-module cases, for 139 unique cases.

| Module | Original cases | New cases | Passed | Verified score |
| --- | ---: | ---: | ---: | ---: |
| [Database-API](Database-API/README.md) | 4 | 0 | 4/4 | 10/10 |
| [Database-Local](Database-Local/README.md) | 5 | 0 | 5/5 | 10/10 |
| [Database-Redis](Database-Redis/README.md) | 11 | 0 | 11/11 | 10/10 |
| [Database-Postgres](Database-Postgres/README.md) | 9 | 0 | 9/9 | 10/10 |
| [Database-Concurrency](Database-Concurrency/README.md) | 5 | 0 | 5/5 | 10/10 |
| [Database-Engine](Database-Engine/README.md) | 52 | 4 | 56/56 | 10/10 |
| **Total** | **86** | **4** | **90/90** | **10/10** |

The Engine total includes eight Surefire cases and all 48 final cross-module integration cases. [Per-module results](Database-Engine/src/test/round5/csv/test-results.csv).

## Technical quality scores

This is the historical Round Five rubric and result. The post-fix Windows campaign scores appear in [Latest verification](#latest-verification).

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
| `MEMORY` preservation | [`PersistentCacheTest.duplicateSaveKeepsExistingMemoryProperty`](Database-Engine/src/test/integration/PersistentCacheTest.java#L23) covers a rejected duplicate save. The historical `MemoryReservationRecoveryTest` checked that an active owner kept its reservation even when its Redis payload was missing. The [MEMORY expiration correction](#focused-memory-expiration-correction) supersedes that expectation. |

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

Read and update workloads start with 2,000 entities per worker count. Direct bulk calls process eight entities per call. Throughput counts successful calls, latency includes all attempts, and percentiles use nearest rank. Heap and pool statistics are sampled approximately every 5 ms. See the [round-four setup](#round-four-setup).

### Round-five comparison and retention

| Component | Round-five configuration |
| --- | --- |
| Host | Intel Core i7-9700K at 3.60 GHz, eight physical cores and eight logical processors, 64 GB RAM with 63.92 GiB visible, Windows 10 Pro build 19045 |
| Docker Desktop | Linux engine 29.9.3, four CPUs, 7.76 GiB allocated |
| Java | Oracle JDK 25.0.5.0.3+1-LTS-2 with `-Xms256m -Xmx1g -XX:+UseG1GC` |
| Backends | PostgreSQL 17.11 and Redis 7.4.12, with Redis AOF and one-second fsync |
| Pool and transport | Four PostgreSQL connections per Engine, eight over two Engines, host loopback |
| Campaign resource guardrails | Minimum sampled free host memory 39.77 GiB. No resource safeguard terminated a workload. |

The comparison and retention runs used disposable containers on the same development PC. Peak JVM figures come from sampling over the workload windows. [round-five reproduction](Database-Engine/src/test/round5/etc/reproduction.md) · [Host and container samples](Database-Engine/src/test/round5/csv/resource-usage.csv).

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
| [Round-four reads and indexed updates](Database-Engine/src/test/round4/csv/benchmark-results.csv) | Round-four LOCAL, PostgreSQL, and distributed read and update metrics |
| [Round-four mutations and bulk calls](Database-Engine/src/test/round4/csv/benchmark-mutations.csv) | Round-four create, delete, and bulk metrics |
| [Round three to round four comparison](Database-Engine/src/test/round4/csv/benchmark-comparison-round4.csv) | Per-phase absolute and percentage changes for latency, rate, memory, pool counters, and errors |
| [Round-three reads](Database-Engine/src/test/round3/csv/benchmark-results-round3.csv) and [mutations](Database-Engine/src/test/round3/csv/benchmark-mutations-round3.csv) | Archived round-three data |
| [Round-two reads](Database-Engine/src/test/round2/csv/benchmark-results-round2.csv) and [mutations](Database-Engine/src/test/round2/csv/benchmark-mutations-round2.csv) | Archived round-two data |
| [Round two to round three comparison](Database-Engine/src/test/round3/csv/benchmark-comparison-round3.csv) | Saved earlier comparison |

## Round-five controlled warm-read comparison

The historical drop from 136,632 to 70,016 ops/sec at 1,000 workers came from two 4,000-call bursts, approximately 29 ms for R3 and 57 ms for R4. Their P99s were 12.05 ms and 22.4 ms. Both recorded zero errors. The short windows left throughput sensitive to run-to-run variation, so round five used repeated, interleaved measurements under the same setup.

| Revision | Commit |
| --- | --- |
| R3 | `92fd3c8ef2c410570f6cc5dab98c8108364141c8` |
| R4 | `e717c6655f330a7ffee816ae45ed7398e8c292fb` |
| Round-five baseline, matching R4 production sources | `343183b5aa4101470bb851f816f9266d848d628d` |

The harness isolated R3 and R4 with archive snapshots and a classpath overlay for R3's two changed registries. Both revisions used the same JVM options, backend containers, two Engine instances, and 2,000-entity fixture with a converter-backed `code` property. It seeded PostgreSQL, primed the two distributed Holders, and routed reads by UUID parity. Each recorded run used a fresh JVM and namespace. The order alternated R3 then R4 for each pair, with five measured runs per revision at each of 1 and 1,000 virtual workers.

Each JVM discarded a warm-up of up to two seconds or 100,000 calls. The recorded window ran for five seconds or 750,000 calls, then drained in-flight work. No measured run reached the call cap. Across 20 measured runs, the workload completed **4,764,721 calls in 100.10 seconds with zero errors**, plus **887,850 separately recorded warm-up calls**. Seeding and priming were outside both totals. Every measured warm read issued one Redis `HGET`. Sampled PostgreSQL active and waiting connections were zero across the measured windows. The eight configured pool slots describe capacity. [Benchmark harness](Database-Engine/src/test/round5/RoundFiveWarmReads.java) · [Method and analysis](Database-Engine/src/test/round5/etc/benchmark-analysis.md) · [Raw CSV](Database-Engine/src/test/round5/csv/benchmark-warm-reads-raw.csv).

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

The original R3 burst was above the entire newer R3 range at 1,000 workers. The original R4 burst was below the newer R4 range. Short-window variability is a plausible contributor to the historical difference. The historical **48.8% slowdown did not reproduce**, and the available runs established no throughput regression. The faster R4 median at 1,000 workers describes this sampled workload. [Distribution statistics](Database-Engine/src/test/round5/csv/benchmark-warm-reads-summary.csv) · [Paired results](Database-Engine/src/test/round5/csv/benchmark-round3-round4-comparison.csv).

### JFR and allocation

| Workers | R3 median bytes/call | R4 median bytes/call | R3 median CPU µs/call | R4 median CPU µs/call | Median GC time R3 → R4 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 3,572 | 4,238 | 300.59 | 297.54 | 0 → 0 ms |
| 1,000 | 4,086 | 4,905 | 28.55 | 25.12 | 43 → 45 ms |

Allocation rose approximately **19–20%**. R4 compares serialized values when the Redis payload and local copy contain independently decoded converter-backed values. At 1,000 workers, 947 R4 allocation samples included `PropertyRegistry.matchesValue`, and `CodeConverter.serialize` appeared in 1,372 R4 allocation samples versus 492 in R3. The converter comparison is a probable contributor to additional allocation. The verified equality semantics remain in place, and the data leave the causes of individual throughput differences open. [Comparison source](Database-Engine/src/main/java/me/trae/foundation/database/engine/registry/PropertyRegistry.java#L328) · [JFR event summary](Database-Engine/src/test/round5/csv/profiling/jfr-event-summary.csv).

At 1,000 workers, the recordings had 25 versus 22 monitor-enter events above 5 ms, 4,669 versus 4,766 parks above 10 ms, and 64 versus 70 socket writes above 5 ms. Socket reads above 5 ms numbered zero versus one. These are event counts across JVM threads at the configured thresholds. JVM allocation and CPU counters include background threads and recording overhead. JFR allocation events are samples, and async Redis I/O and scheduler activity limit per-call attribution. Both revisions used the same profiling settings. Recording overhead was not separately isolated. The published profiling evidence contains derived event counts. [JFR event and stack analysis](Database-Engine/src/test/round5/csv/profiling/jfr-event-summary.csv).

Peak sampled benchmark heap was **181.65 MiB** and peak sampled non-heap was **79.89 MiB**. The earlier round-four matrix recorded **164.38 MiB** and **85.58 MiB**, respectively, across a different set of phases. [Round-five samples](Database-Engine/src/test/round5/csv/benchmark-warm-reads-raw.csv) · [Original matrix](#benchmark-results).

## Round-five retention and resource lifecycle

### Steady-state memory retention

Ten virtual workers ran for about three minutes against a fixed population of 2,000 entities. The workload completed 88,413 reads and 1,401 acknowledged updates, totaling **89,814 calls**. Independent PostgreSQL queries verified **2,000 rows and all 1,401 committed increments**. The test applied a 90,000-call ceiling and measured SQL state directly after the run. [Retention implementation](Database-Engine/src/test/round5/RoundFiveRetention.java) · [retention report](Database-Engine/src/test/round5/etc/verification-report.md).

| Measurement | Result |
| --- | ---: |
| Retained heap after initial checkpoint GC | 16.045 MiB |
| Retained heap after final checkpoint GC | 16.221 MiB |
| Retained heap change | +0.176 MiB |
| Peak sampled steady-state heap | 166.30 MiB |
| Heap immediately before final checkpoint GC | 141.79 MiB |
| Committed heap at sampled checkpoints | 256 MiB |
| Peak sampled steady-state non-heap | 79.28 MiB |

The five-second active heap samples ranged from 23.79 to 166.30 MiB, with three natural collections during the active window. Used heap includes recent allocations, while committed heap is memory available to the JVM. Full GC was requested at the initial and final checkpoints to compare retained heap outside the active workload. These checkpoints and the intermediate samples establish short-duration evidence within a bounded entity population. Multi-day heap behavior remains unverified. [All memory samples](Database-Engine/src/test/round5/csv/memory-retention.csv).

### Repeated entity churn

Each of **20 cycles** created, read, updated, and deleted 100 entities. All three tier stores returned to zero. LOCAL unique and group indexes, per-key locks, and in-flight requests also returned to zero. Redis returned to its dedicated database key-count baseline after every cycle, and property lookups verified deleted memberships. These assertions directly check the structures that own entity and coordination state.

| Cycle after checkpoint GC | Retained heap |
| ---: | ---: |
| 0 | 15.723 MiB |
| 5 | 16.048 MiB |
| 10 | 16.071 MiB |
| 15 | 16.078 MiB |
| 20 | 16.081 MiB |

Most of the measured increase occurred early. The difference between cycles 10 and 20 was about 10.23 KiB. [Churn assertions](Database-Engine/src/test/round5/RoundFiveRetention.java#L186) · [Cycle checkpoints](Database-Engine/src/test/round5/csv/memory-retention.csv).

### Repeated resource lifecycle

All **ten** Engine and driver initialization and shutdown cycles returned to **one observer Redis client and four observer PostgreSQL sessions**. The lifecycle test sampled total Redis connections, including the connections made while Holders were open. The separate Redis lifecycle regression checks subscription cleanup. Platform threads returned to 23 after each shutdown and fell to 21 after final drain. The shared Redis executor used four daemon threads until JVM exit. The renewal queue reached zero approximately 20.1 seconds after the last shutdown. The repeated map cleanup assertions are recorded separately in the entity churn workload. [Lifecycle observations](Database-Engine/src/test/round5/csv/lifecycle-retention.csv) · [Redis connection and subscription test](Database-Redis/src/test/java/me/trae/foundation/database/redis/RedisResourceLifecycleTest.java).

### Redis renewal queue after round five

Round five measured the earlier executor, whose canceled delayed tasks could remain in the queue until their scheduled delay elapsed. The queue drained to zero, and the observation was classified as temporary retention with no confirmed resource leak in the campaign.

The later change in `0e367f4` constructs a `ScheduledThreadPoolExecutor` and enables `setRemoveOnCancelPolicy(true)`. Canceled renewals are removed from the queue immediately. The provider still uses four daemon workers, the same 60-second lease and 20-second renewal interval, and the same acquisition, cancellation, token validation, and fencing paths. Round five's 90 cases and resource measurements predate the change. The unified campaign passed the later check for immediate queue removal after success and failure. [Current executor](Database-Redis/src/main/java/me/trae/foundation/database/redis/storage/RedisStorageProvider.java#L35) · [Round-five defect assessment](Database-Engine/src/test/round5/etc/confirmed-defects.md) · [Focused regression](Database-Engine/src/test/round6/RoundSixIntegrityTest.java#L99).

## Round-seven numerical mutations

### Correctness and release gate

**The numerical mutation release gate failed.** The original **90/90** cases and the **5/5** Round Six cases passed. Round Seven ran **41** additional cases. **38 passed, 3 failed, 0 skipped, and 0 aborted**. The failures below remain active as regression assertions. Measurements used Oracle JDK 25.0.5.0.3 on Windows 10, an eight-core Intel Core i7-9700K, and disposable PostgreSQL 17.11 and Redis 7.4.12 Docker Desktop backends. The test JVM used G1, a 256 MiB initial heap, a 1 GiB maximum heap, and four visible processors. Each backend had one CPU and 512 MiB assigned locally.

| Confirmed defect | Impact and reproduction |
| --- | --- |
| **Critical — Accepted deltas disappear during an overlapping drain** | `MutationBuffer.drain()` traverses a changing map and can encounter a reinserted key twice. At line 23 the second `drainedMap.put` overwrites the first detached generation. The latch-controlled test starts with key 0 at 1 and colliding key 16 at 2, reinserts key 0 with 3 while the iterator is on key 16, then drains twice. The actual maps were `{0=3, 16=2}` and `{}`. The sum for key 0 was 3 where 4 was accepted. The Holder workload reproduced unreported losses with 100 producers, 2,000 LOCAL entities, and one million buffered increments. Three reduced runs lost 718, 259, and 784 increments respectively. [Production source](Database-Concurrency/src/main/java/me/trae/foundation/database/concurrency/MutationBuffer.java#L17) · [Failing regression](Database-Engine/src/test/round7/NumericalConcurrencyTest.java). |
| **High — A closed Holder accepts buffered work** | Save a LOCAL counter, queue a delta, close its Engine, and submit another increment or decrement on the retained Holder. The close flushed the first delta and terminated the scheduler. The later calls returned normally and created pending entries with no scheduler left to drain them. [Increment and decrement entry points](Database-Engine/src/main/java/me/trae/foundation/database/engine/holder/EntityHolder.java#L307) · [Engine close](Database-Engine/src/main/java/me/trae/foundation/database/engine/DatabaseEngine.java#L103) · [Failing regression](Database-Engine/src/test/round7/NumericalRecoveryTest.java). |
| **High — An unregistered immediate descriptor can change a stored counter** | Pass a descriptor with an unregistered name whose accessors alias the registered count. Buffered submission rejected it. Immediate increment reported success, writing 13 over 10 in PostgreSQL and Redis. Both immediate methods use the same unvalidated accessor pattern. [Immediate mutation entry points](Database-Engine/src/main/java/me/trae/foundation/database/engine/holder/EntityHolder.java#L297) · [Failing regression](Database-Engine/src/test/round7/NumericalValuesTest.java). |
| **Medium — Ordinary Holder registration still succeeds after shutdown** | Construct a Holder without registering it, close the Engine, then pass that Holder to `registerHolder`. The call succeeds although new buffered registration and new Holder construction are rejected. [Holder registration](Database-Engine/src/main/java/me/trae/foundation/database/engine/DatabaseEngine.java#L64) · [Failing regression](Database-Engine/src/test/round7/NumericalRecoveryTest.java). |

Recommended changes are to detach each key at most once per drain and preserve any later generation, validate the registered descriptor before applying either immediate mutation, and serialize admission with the Engine closing transition. Recheck both registration paths and final flush once admission is closed.

The numerical matrix covered **22** tier, coherence, and tenant combinations. It checked the four supported number types, zero and signed amounts, integer bounds, non-finite values, nulls, missing entities, converted unique values, group indexes, `MEMORY`, coalesced floating-point rounding, stale callers, and mixed ordinary, immediate and buffered operations. The active-drain defect occurs despite successful results in bounded cases such as single-hot-key accumulation. An independently launched JVM committed its buffered delta on graceful close. A separate process halted with pending work and its pending delta was lost, which is a limit of in-memory buffering. [Numerical value tests](Database-Engine/src/test/round7/NumericalValuesTest.java) · [Concurrency tests](Database-Engine/src/test/round7/NumericalConcurrencyTest.java).

Real backend tests covered Redis client and PostgreSQL session termination, lock acquisition timeout, lease expiry, optimistic revision conflicts, a PostgreSQL check rejection before commit, and a converted unique conflict. Test-controlled failpoints before cache reconciliation and during final publication distinguished a committed PostgreSQL change from a rejected write. Verified uncommitted deltas were restored with `false`. Verified committed deltas were released with `true`, preserving later submissions without double application. Other entities and Holders continued flushing. A deliberately thrown runtime exception in a scheduled callback did not stop the next scheduled run. [Backend checks](Database-Engine/src/test/round7/NumericalBackendTest.java) · [Recovery checks](Database-Engine/src/test/round7/NumericalRecoveryTest.java).

### Controlled numerical benchmarks

The table shows selected fixed-operation runs with ten virtual workers and 24 entities on the LOCAL, Redis, and PostgreSQL configuration. Buffered submission and authoritative completion are timed separately. CPU and allocation estimates use process-wide JVM counters. Latency percentiles come from bounded buckets. The maximum is observed directly. These bursts do not establish sustained production capacity.

| Operation | API calls/sec | P99 API latency | Allocated bytes/API call | Reconciled calls/sec through final drain | PostgreSQL updates |
| --- | ---: | ---: | ---: | ---: | ---: |
| Ordinary update | 90.32 | 285.21 ms | 130,972 | 90.17 | 240 |
| Immediate increment | 115.91 | 159.38 ms | 133,847 | 115.65 | 240 |
| Immediate decrement | 138.27 | 121.63 ms | 133,461 | 137.87 | 240 |
| Buffered increment | 2,927,109 | 3.20 µs | 71.92 | 147,913 | 24 |
| Buffered decrement | 3,195,664 | 3.97 µs | 71.76 | 158,488 | 24 |
| Buffered mixed | 3,109,956 | 3.58 µs | 71.85 | 147,409 | 24 |
| Buffered increment with active drain, successful repeat | 3,210,623 | 3.33 µs | 73.80 | 85,064 | 48 |

The three deferred buffered runs each accepted and reconciled 100,000 calls using 24 PostgreSQL updates, or **4,166.7 accepted calls per changed row**. The observed Redis command set registered zero commands during submission, then 912 commands across the drain. The 240-call immediate increment run recorded 9,120 commands in the same selected set. For this workload the sampled coalescing and command reduction both reflect per-entity updates. There is no native multi-entity backend batch. The original active-drain sample at ten workers accepted 100,000 calls with zero submission errors and failed final reconciliation. Its successful repeat is preserved alongside that result and the reproduction samples. Never infer persisted work from accepted throughput during an unreconciled run.

The 100,000-virtual-worker test was a fixed-work LOCAL hot-key burst with one call per worker and 100,000 accepted and reconciled calls. It measured 89,986 API calls/sec and a 2.30 µs P99 at the call boundary, excluding worker startup. The random multi-entity workloads exposed the dropped-delta defect. [Benchmark harness](Database-Engine/src/test/round7/NumericalBenchmark.java).

The 10-million-call skewed workload reconciled. The 100-million-call run accepted every call in 12.51 seconds with no submission exceptions, but the final total was **967 increments short** across four LOCAL entities with zero pending or retained failure entries after the drain. Across the numerical benchmark set, 117,301,440 API calls returned successfully and 13,201,440 were in fully reconciled runs. Workload-level reconciliation credits zero calls to a failed run. The detailed oracle records actual totals where available. These counts exclude the application simulations, soak, warm-ups, and fixtures. [Per-run latency and allocation](Database-Engine/src/test/round7/csv/local-benchmark-results.csv) · [Persistence and command counts](Database-Engine/src/test/round7/csv/local-persistence.csv) · [Oracle results](Database-Engine/src/test/round7/csv/local-oracle.csv) · [JFR event counts](Database-Engine/src/test/round7/csv/local-jfr-events.csv).

### Simulations, recovery, and retention

| Scenario | Local evidence |
| --- | --- |
| Minecraft-style LOCAL calls | 200, 1,000, and 10,000 simulated players each submitted one stat update per 50 ms for 20 ticks. Calling-thread P99 per tick across the full simulated population was 3.73 ms, 7.61 ms, and 17.01 ms respectively. All six normal and burst workloads reconciled. This did not include a Minecraft server, networking, or game logic. |
| Website-style counters | The two-Engine distributed sample reconciled 400 calls across 200 logical users. The 10,000- and 100,000-user LOCAL samples reconciled 20,000 and 200,000 calls. They exercised independent and shared counters with occasional immediate writes. The one-million-user simulation was capped by the local dataset budget. |
| Actual backend outages | Each owned container was killed and started on its original port. A flush during each outage retained a delta of 3. After confirming the prior PostgreSQL state, replay recovered both stores to 13 after Redis and 16 after PostgreSQL. Fault-to-recovery elapsed 6.04 and 5.88 seconds respectively. |
| Steady-state memory | The distributed soak reconciled 36,000 submissions over 181.36 seconds including final reconciliation, with a fixed 128 entities and ten producers. After-GC heap was 14.66 MiB initially and 14.92 MiB finally. Final pending entries and retained failures were both zero. |
| Engine and driver lifecycle | 100 LOCAL and ten distributed cycles flushed on close. PostgreSQL and Redis returned to four sessions and one client while the observer remained open. The renewal queue returned to zero. The scheduler-recovery test observed a committed automatic flush after 921 ms. |
| Entity churn | Twenty distributed cycles created, buffered, flushed, and deleted eight entities each. PostgreSQL rows, matching Redis index entries, per-key locks, in-flight entries, pending mutations, failures, and renewal tasks returned to their expected empty state. |

The simulations measure logical population and call latency. Network clients, application server saturation, and multi-day resource retention remain outside these measurements. [Simulation CSV](Database-Engine/src/test/round7/csv/local-simulations.csv) · [Outage CSV](Database-Engine/src/test/round7/csv/local-outages.csv) · [Soak checkpoints](Database-Engine/src/test/round7/csv/local-soak.csv) · [Lifecycle checkpoints](Database-Engine/src/test/round7/csv/local-lifecycle.csv) · [Churn checks](Database-Engine/src/test/round7/csv/local-churn.csv).

### Numerical technical assessment

**70/100** under ten equally weighted criteria for the new mutation system. Each criterion earns ten points when its required checks pass. The failed eligibility, concurrency accounting, and shutdown admission criteria each lose ten points. The other seven passed. The release gate evaluates data loss separately and **failed**. This Round Seven rubric has a different scope from historical framework scores. [Numerical scores](Database-Engine/src/test/round7/csv/local-scores.csv) · [Case results](Database-Engine/src/test/round7/csv/local-test-results.csv) · [Campaign phase statuses](Database-Engine/src/test/round7/csv/local-plan.csv).

## Round Seven fix verification

The original 70/100 assessment and failing evidence above describe the first Round Seven attempt. The repeat used the updated Database working tree, Java 25.0.5.0.3, PostgreSQL 17.11, and Redis 7.4.12 on the same Windows host. Backend quotas, JVM flags, operation counts, worker counts, and key distributions matched the first attempt. The effective production snapshot is identified by per-file hashes because the checked-out commit alone does not identify the updated working tree. [Production source fingerprints](Database-Engine/src/test/round7/recheck/csv/source-fingerprints.csv).

### Regression and fix results

All **136 tests passed**, with **0 failed, skipped, or aborted**. This covers the original 90 tests, five Round Six tests, and 41 Round Seven tests. The old assertions remain in place. The test harness accommodates the updated registration signature and checks both immediate mutation directions and admission while close is in progress.

| Original defect | Repeat result |
| --- | --- |
| Lost buffered deltas | The controlled colliding-key test preserved both generations. The original multi-key workload with 100 million submissions reconciled every entity and returned zero pending or failed entries after the final drain. |
| Unregistered immediate property | Both increment and decrement reported one failure callback, and PostgreSQL and Redis still held the original value. |
| Buffered submissions after shutdown | Both submission methods rejected work while close was paused in its final flush and after close returned. The previously accepted delta persisted. |
| Holder registration after shutdown | Registration was rejected during the final flush and after close. |

[Case results](Database-Engine/src/test/round7/recheck/csv/test-results.csv) · [Regression totals](Database-Engine/src/test/round7/recheck/csv/automated-results.csv) · [Oracle evidence](Database-Engine/src/test/round7/recheck/csv/oracle.csv).

### Benchmark comparison

The original 100-million-call LOCAL workload accepted work at **7.995 million calls/sec** and missed 967 increments. The repeat accepted work at **5.316 million calls/sec** and exactly matched the expected sum of **100,022,000** across all 2,000 entities, including initial values and warm-up. This was **33.5% lower submission throughput**. P99 rose from **1.92 µs** to **2.43 µs**, and the observed maximum rose from **0.582 s** to **2.163 s**. Allocated bytes per call rose from **74.80** to **132.67**. The repeat finished its final drain in **18.82 seconds**. These are real workload measurements with both production fixes present.

| Distributed workload at ten workers | Original API calls/sec | Repeat API calls/sec | Repeat P99 | Repeat reconciled calls/sec |
| --- | ---: | ---: | ---: | ---: |
| Ordinary update | 90.32 | 126.07 | 243.27 ms | 125.81 |
| Immediate increment | 115.91 | 143.75 | 251.66 ms | 143.33 |
| Immediate decrement | 138.27 | 93.19 | 603.98 ms | 93.03 |
| Buffered increment | 2,927,109 | 1,375,590 | 5.89 µs | 149,973 |
| Buffered decrement | 3,195,664 | 1,173,395 | 6.66 µs | 142,759 |
| Buffered mixed | 3,109,956 | 1,171,306 | 6.66 µs | 138,780 |
| Buffered increment during an active drain | 2,733,816 | 1,436,460 | 5.38 µs | 74,982 |

The original ten-worker active-drain benchmark failed reconciliation. Its throughput describes API returns only. The repeat reconciled all **36** matched numerical benchmark phases and **117,301,440** measured submissions. Deferred buffered workloads again used 24 PostgreSQL updates per 100,000 verified calls, about **4,167 calls per changed row**. The selected Redis command counters and PostgreSQL update counters stayed at zero during deferred submission. Short immediate phases varied in both directions across the two campaigns. [Matched benchmark comparison](Database-Engine/src/test/round7/recheck/csv/benchmark-comparison.csv) · [Full latency and allocation](Database-Engine/src/test/round7/recheck/csv/benchmark-results.csv) · [Persistence and commands](Database-Engine/src/test/round7/recheck/csv/persistence.csv).

### Isolated admission lock measurement

The admission benchmark holds the current registry, validation, accumulator, JVM, and input constant. In a scratch directory it builds a control that removes only the read-lock acquire and release around admission. Each sample validates the final count per key. Runs alternate variant order, with five fresh JVMs per variant and configuration. The benchmark covers a hot key and disjoint keys at 1, 10, and 100 workers. It measures admission cost without backend work or an active drain. [Benchmark source](Database-Engine/src/test/round7/LifecycleAdmissionBenchmark.java) · [Control generation and driver](Database-Engine/src/test/round7/py/admission-comparison.py).

| Keys | Workers | Control median calls/sec | Production median calls/sec | Change |
| --- | ---: | ---: | ---: | ---: |
| Hot | 1 | 20.31M | 15.99M | −21.29% |
| Hot | 10 | 13.69M | 5.14M | −62.47% |
| Hot | 100 | 10.98M | 4.66M | −57.53% |
| Disjoint | 1 | 20.39M | 16.04M | −21.31% |
| Disjoint | 10 | 51.21M | 6.53M | −87.25% |
| Disjoint | 100 | 18.45M | 6.43M | −65.18% |

The admission lock had a measurable cost in every tested configuration. The largest reduction was in ten-worker submissions to disjoint keys, where the producers shared the registry lock and otherwise worked on distinct accumulator entries. Backend flush costs are outside this isolated measurement. [All 60 measurements](Database-Engine/src/test/round7/recheck/csv/admission-lock.csv) · [Median and range comparison](Database-Engine/src/test/round7/recheck/csv/admission-lock-summary.csv).

### Recovery, retention, and release gate

| Check | Repeat result |
| --- | --- |
| Backend recovery | Redis and PostgreSQL each rejected the attempted drain during the outage. Both reused the same bound port after restart. Explicitly resolving each confirmed uncommitted delta returned PostgreSQL and Redis to the exact expected totals. |
| Steady-state soak | 36,000 submissions over 181.56 seconds, with 128 entities and ten producers. Both stores matched the independent total of 19,280. The retained-heap checkpoints were 14.66 MiB and 14.90 MiB. The final buffer and failure map were empty. |
| Lifecycle and churn | 100 LOCAL cycles, ten distributed cycles, and 20 distributed entity churn cycles passed. Redis returned to one observer client, PostgreSQL to four sessions, and lease renewal tasks to zero. |
| Application simulations | Six Minecraft-style normal and burst runs reconciled. The 10,000-player LOCAL run measured 18.77 ms calling-thread P99 per 50 ms tick. The two-Engine 200-user simulation and the 10,000- and 100,000-user LOCAL website simulations reconciled. The one-million-user case remained capped. |

The repeat earned **100/100** under the same ten equally weighted numerical criteria, up from **70/100**. The restored categories were immediate property eligibility, concurrent mutation accounting, and shutdown admission. The numerical production release gate **passed within the tested scope**. Throughput is reported separately from correctness. The in-memory buffer still requires a flush for persistence and explicit resolution when the commit outcome is ambiguous. [Scores](Database-Engine/src/test/round7/recheck/csv/scores.csv) · [Outages](Database-Engine/src/test/round7/recheck/csv/outages.csv) · [Soak](Database-Engine/src/test/round7/recheck/csv/soak.csv) · [Lifecycle](Database-Engine/src/test/round7/recheck/csv/lifecycle.csv) · [Churn](Database-Engine/src/test/round7/recheck/csv/churn.csv) · [Simulations](Database-Engine/src/test/round7/recheck/csv/simulations.csv).

## Unified Rounds 1–7 verification

The first unified campaign applied the surviving historical workloads to one fingerprinted production snapshot. The 136 existing cases and one new resource case were counted once. Focused historic replays and repeated defect probes provided evidence for individual rounds without increasing the unique case count. The later recheck appears below.

| Round | Current evidence set |
| --- | --- |
| One | Native Redis UUIDs, UUID-constructor decoding, LOCAL binary keys, duplicate-save MEMORY preservation, and nested change detection. |
| Two | Post-commit crash, expired lease reservation rollback, and converter-backed lookup equality. |
| Three | Exact 83-case archive selection. Stale-owner recovery, simultaneous ownership changes, bounded retries, and converter-backed index and snapshot equality. |
| Four | Exact 86-case archive selection, including the three added binary converter cases, and the original 48-phase matrix. |
| Five | 90 cases, current sustained warm reads, centralized authoritative verification, steady-state retention, churn, and lifecycle. |
| Six | Five additional model cases, historical local stress workloads, multiple JVMs, backend fault recovery, and driver cleanup. |
| Seven | 41 numerical cases, 36 matched benchmarks, the 100-million-call reconciliation, isolated admission cost, fault recovery, and numerical retention. |

For Rounds One through Six, each of the eleven published technical categories has equal weight. For Rounds One and Two, the functionality category awards half credit for the contemporary trigger replay and reserves half for the unavailable original roster. Archived R3 and R4 test sources match the current test sources after line-ending normalization. Round Seven retains its ten-category numerical rubric. The shared resource probe applies to the resource-management category or to Round Seven's shutdown-admission category. Performance comparisons and the production release gate remain separate. [historical case results](Database-Engine/src/test/unified/evidence/csv/unified-historical-cases.csv) · [Archive roster verification](Database-Engine/src/test/unified/evidence/csv/unified-roster-match.csv).

### Current-revision workloads

| Workload | Measured result |
| --- | --- |
| Original 48-phase matrix | All 580,000 operations completed without errors. The 1,000-worker LOCAL ID burst reached 27.41M reads/sec. The corresponding distributed warm burst reached 107,367 reads/sec and the cold phase reached 712 reads/sec. |
| Sustained distributed warm reads | Ten current-revision runs completed without errors. At 1,000 workers the median was 117,771 reads/sec, with individual runs from 85,404 to 126,629. At one worker the median was 2,100 reads/sec. |
| PostgreSQL pressure | The 1,000-worker distributed cold read saturated all eight pooled connections and recorded 992 peak waiters. This is an observed pool bottleneck under the tested configuration. |
| Numerical contention | All 100 million submissions reconciled to the expected sum of 100,022,000 across 2,000 LOCAL entities, including seed and warm-up. Measured submission throughput was 5.126M/sec, P99 was 2.176 µs, and final drainage completed in 19.512 seconds. There were no pending or retained failures after drainage. |
| Round Five retention | 1,400 acknowledged updates exactly matched the authoritative count across 2,000 PostgreSQL entities. All 20 churn cycles completed. The steady-state after-GC heap moved from 16,826,992 to 17,220,464 bytes. The churn checkpoints moved from 16,618,528 to 16,837,664 bytes. |
| Round Six recovery | PostgreSQL and Redis abrupt-stop recovery passed. The Redis loopback proxy added 15 ms in each forwarding direction and measured 33 ms ping and 6.00 seconds for disconnect and subsequent recovery. |

The run used Java 25.0.5.0.3 on Windows 10 with the i7-9700K host, PostgreSQL 17.11 and Redis 7.4.12. The disposable backends used one CPU and 512 MiB each. Legacy benchmark JVMs used the host processor count. The numerical JVM exposed four processors. Older archived throughput figures remain observational context where the resource settings differ. [Original matrix replay](Database-Engine/src/test/unified/evidence/csv/unified-legacy-benchmarks.csv) · [Sustained run evidence](Database-Engine/src/test/unified/evidence/csv/unified-warm-current.csv) · [Numerical oracles](Database-Engine/src/test/unified/evidence/csv/numerical-oracle.csv) · [Round Five retention](Database-Engine/src/test/unified/evidence/csv/r5-memory-retention.csv).

The archived R3 implementation reproduced the converted LOCAL index mismatch and the false revision conflict against an equivalent converted snapshot. The archived R4 implementation passed the same fixture. The historical warm calibration runs on the archived implementations are separate from current-revision scores and test counts. [archived control phases](Database-Engine/src/test/unified/evidence/csv/local-phases.csv).

The archived revisions completed 20 alternating five-second measurements and 6,067,502 calls with zero errors. Median R3 and R4 warm reads were 1,958 and 2,022 reads/sec at one worker and 117,289 and 119,644 reads/sec at 1,000 workers. The throughput ranges overlapped in both configurations. The original 48.8% slowdown did not reproduce. These measurements do not isolate the cause of the earlier variation. [Execution order and revisions](Database-Engine/src/test/unified/evidence/csv/calibration-order.csv) · [Raw measurements](Database-Engine/src/test/unified/evidence/csv/historical-warm-calibration.csv) · [Rate summary](Database-Engine/src/test/unified/evidence/csv/warm-rate-summary.csv).

### Scores and release verdict

| Round | Historical score | Current verified score | Passed | Failed | Confirmed defects | Verdict |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| One | Unrecorded | 86.36/100 | 5 focused | 1 | 1 | Blocked |
| Two | 82/100 | 86.36/100 | 4 focused | 1 | 1 | Blocked |
| Three | 92/100 | 90.91/100 | 83 | 1 | 1 | Blocked |
| Four | 100/100 | 90.91/100 | 86 | 1 | 1 | Blocked |
| Five | 100/100 | 90.91/100 | 90 | 1 | 1 | Blocked |
| Six | No final score in the local smoke report | 90.91/100 | 95 | 1 | 1 | Blocked |
| Seven | 70/100, then 100/100 | 90.00/100 | 136 | 1 | 1 | Blocked |
| **Combined** | | **626.36/700** | **136 unique** | **1 unique** | **1 unique** | **Blocked** |

The first unified run passed all 136 existing tests. The new resource test failed twice and counted as one unique case. There were zero skipped or aborted unique cases. U-01 removed the resource-management category from Rounds One through Six and the shutdown-admission criterion from Round Seven. Rounds One and Two also lost half the functional category for unavailable original rosters. [Counts by suite](Database-Engine/src/test/unified/evidence/csv/unified-test-counts.csv) · [Scores](Database-Engine/src/test/unified/evidence/csv/unified-round-scores.csv) · [Every scoring gate](Database-Engine/src/test/unified/evidence/csv/unified-score-gates.csv).

### U-01 — Backend resources allocated by rejected Holder construction

**Medium.** Three direct DISTRIBUTED Holder construction attempts on a closed Engine all threw `IllegalStateException`. The same attempts still created one PostgreSQL table and opened three Redis subscriptions. The dedicated namespace began with zero matching tables and subscriptions. A repeat on a new namespace produced the same result.

In that snapshot, the `EntityHolder` constructor called the storage providers and opened the Redis channel before its final `registerBufferedMutation` call performed the closed-state check. PostgreSQL initialized the schema synchronously, and Redis subscribed before the check. Correct admission required checking before these allocations under the same monitor used for shutdown and holding it until registration finished. [Original test](Database-Engine/src/test/unified/UnifiedShutdownResourceTest.java) · [historical resource case results](Database-Engine/src/test/unified/evidence/csv/unified-historical-cases.csv) · [U-01 recheck](#u-01-shutdown-admission-recheck).

### Numerical, recovery, and retention results

All 36 matched phases returned and reconciled 117,301,440 numerical submissions. At ten workers, deferred buffered increment accepted **1.23M submissions/sec** and reconciled **140,008/sec** through PostgreSQL and Redis. It used 24 PostgreSQL updates and 912 selected Redis commands for 100,000 calls. The selected backend counters stayed at zero during submission. The scheduler test observed a committed automatic flush after 916 ms.

The 60 isolated samples confirmed admission-lock contention on the same production source. Against the no-read-lock control, median throughput fell **20.79%** with one worker on a hot key, **60.01%** with ten workers on a hot key, and **86.84%** with ten workers on disjoint keys. These figures apply to the isolated admission path. The full 100-million-call workload varied from 5.32M/sec in the previous repeat to 5.13M/sec here on the same source. [Full numerical results](Database-Engine/src/test/unified/evidence/csv/numerical-benchmark-results.csv) · [Backend counters and reconciliation](Database-Engine/src/test/unified/evidence/csv/numerical-persistence.csv) · [Admission controls](Database-Engine/src/test/unified/evidence/csv/numerical-admission-lock-summary.csv).

Both numerical outage cases retained their uncommitted deltas, verified the prior PostgreSQL value and replayed after recovery. The three-minute numerical soak reconciled 36,000 submissions and ended with zero pending and retained failures. After-GC heap moved from 15,431,096 to 15,693,008 bytes. The numerical lifecycle suite passed 110 cycles and 20 distributed churn cycles. Round Five's legacy lifecycle fixture closes drivers and checks backend connections. The numerical lifecycle suite also verifies Engine shutdown. [Numerical outages](Database-Engine/src/test/unified/evidence/csv/numerical-outages.csv) · [Soak checkpoints](Database-Engine/src/test/unified/evidence/csv/numerical-soak.csv) · [Lifecycle](Database-Engine/src/test/unified/evidence/csv/numerical-lifecycle.csv) · [Entity churn](Database-Engine/src/test/unified/evidence/csv/numerical-churn.csv).

The application simulations covered 200, 1,000 and 10,000 Minecraft-style logical players; the two-Engine 200-user website scenario; and LOCAL 10,000- and 100,000-user website scenarios. The one-million-user workload remained capped. These are synthetic workloads. Multi-machine behavior and multi-day stability remain unverified. [Simulation measurements](Database-Engine/src/test/unified/evidence/csv/numerical-simulations.csv).

## Unified Rounds 1–7 recheck

All **137 existing cases and two new cases passed** on one production snapshot, with zero failures, skips, or aborts. The tested release gate passed. The combined assessment rose **64.54 points**, from **626.36/700** to **690.90/700**. No remaining production defect was confirmed within the executed scope. The source fingerprint inventory identifies the working-tree snapshot, including the U-01 fix. [Unified recheck scores](Database-Engine/src/test/unified/recheck/csv/unified-round-scores.csv) · [Current production fingerprints](Database-Engine/src/test/unified/recheck/csv/source-fingerprints.csv) · [Counts by suite](Database-Engine/src/test/unified/recheck/csv/unified-test-counts.csv).

| Round | First unified score | Recheck score | Recheck status |
| --- | ---: | ---: | --- |
| One | 86.36/100 | 95.45/100 | Documented checks passed. Original roster unavailable. |
| Two | 86.36/100 | 95.45/100 | Documented checks passed. Original roster unavailable. |
| Three | 90.91/100 | 100/100 | Exact historic case selection and shared shutdown checks passed. |
| Four | 90.91/100 | 100/100 | Exact historic case selection and shared shutdown checks passed. |
| Five | 90.91/100 | 100/100 | Regression, sustained warm reads, retention, and lifecycle passed. |
| Six | 90.91/100 | 100/100 | Recorded local benchmark and recovery scope passed. |
| Seven | 90.00/100 | 100/100 | All ten numerical criteria passed. |
| **Combined** | **626.36/700** | **690.90/700** | **Local release gate passed** |

That historical calculation retained eleven equally weighted categories for Rounds One through Six and the ten-category numerical rubric for Round Seven. The three shared shutdown cases restored the earlier resource and shutdown deductions. Round One and Two each reserved half of their functional category for the unavailable original rosters under that rubric. Searches covered local Git history, reflogs, unreachable commits, and the retained archives. The reconstruction maps documented requirements to assertions executed in this run and uses no invented case IDs. The two recovered historical selections contain 83 and 86 original cases respectively. [Historical scoring gates](Database-Engine/src/test/unified/recheck/csv/unified-score-gates.csv) · [Reconstructed requirements](Database-Engine/src/test/unified/recheck/csv/reconstructed-requirements.csv) · [Source-level roster matches](Database-Engine/src/test/unified/recheck/csv/unified-roster-match.csv).

### U-01 shutdown admission recheck

After the production fix, the original U-01 regression passed twice against PostgreSQL and Redis. Each run made three rejected construction attempts and found zero new PostgreSQL tables and zero Redis subscriptions. Two additional tests forced both orderings. Each case ran twice.

| Ordering | Deterministic checkpoint | Observed outcome |
| --- | --- | --- |
| Construction first | Pause inside Redis subscription setup and verify that close waits on the exact Engine monitor. | Construction finishes registration. The test observes one table and one subscription from the accepted Holder. Shutdown then completes. |
| Shutdown first | Pause the Engine's close callback and verify that the constructor waits on the same monitor. | Shutdown closes admission. Waiting construction throws. Independent SQL and Redis checks find zero tables and zero subscriptions before and after rejection. |

Only the timing hook is supplied by the test. The assertions use a real PostgreSQL table lookup and the Redis subscription count. [Constructor admission](Database-Engine/src/main/java/me/trae/foundation/database/engine/holder/EntityHolder.java#L84) · [Engine shutdown](Database-Engine/src/main/java/me/trae/foundation/database/engine/DatabaseEngine.java#L111) · [Ordering tests](Database-Engine/src/test/unified/UnifiedHolderShutdownOrderingTest.java).

### Current workload measurements

The 48 fixed-work phases completed 580,000 calls with zero errors. The 1,000-worker LOCAL burst measured **29.32M reads/sec**. The distributed warm burst measured **97,727 reads/sec**, down from 107,367 in the first unified campaign. Over five sustained windows at the same worker count, median throughput was **128,373 reads/sec**, up from 117,771. Median P99 was **19.16 ms**, down from 21.46 ms. These two timing windows measure different conditions. The cold phase reached 765 reads/sec and again sampled eight active PostgreSQL connections and 992 waiting requests. [Fixed-work matrix and prior comparisons](Database-Engine/src/test/unified/recheck/csv/legacy-comparison.csv) · [Sustained samples](Database-Engine/src/test/unified/recheck/csv/unified-warm-current.csv).

All 36 numerical phases reconciled **117,301,440 submissions**. The 100-million-call phase matched all 2,000 entities and measured **5.318M submissions/sec**, compared with 5.126M in the first unified campaign. Its P99 submission latency was **2.304 µs** and sampled allocation was **130.81 bytes/call**. At ten workers, distributed buffered increment accepted **1.390M calls/sec** and reconciled **155,261 calls/sec** through final drainage. It used 24 PostgreSQL updates and 912 selected Redis commands for 100,000 submissions. Those counters stayed at zero during submission. The isolated admission-control comparison still measured contention at ten workers, with a 61.29% median throughput reduction for one hot key and 87.15% for disjoint keys. The control omits the read lock only in the isolated benchmark. [Numerical rates and latency](Database-Engine/src/test/unified/recheck/csv/numerical-benchmark-results.csv) · [Authoritative reconciliation](Database-Engine/src/test/unified/recheck/csv/numerical-oracle.csv) · [Backend counters](Database-Engine/src/test/unified/recheck/csv/numerical-persistence.csv) · [Admission comparison](Database-Engine/src/test/unified/recheck/csv/numerical-admission-lock-summary.csv).

The current-snapshot benchmarks recorded **121,191,687 calls** with zero errors before the separate admission controls. The archived comparison recorded another **6,393,042 successful calls** in 20 alternating measurement windows. At 1,000 workers, archived R3 and R4 median rates were 130,344 and 128,379 reads/sec. At one worker they were 2,123 and 2,124 reads/sec. The throughput ranges overlapped at both worker counts. Both original converter failures reproduced on archived R3, and all eight cases in the same fixture passed on archived R4. [Historical calibration](Database-Engine/src/test/unified/recheck/csv/historical-warm-calibration.csv) · [recheck control phase timings](Database-Engine/src/test/unified/recheck/csv/local-phases.csv) · [JFR event counts](Database-Engine/src/test/unified/recheck/csv/jfr-events.csv).

### Recovery, retention, and cleanup

The Round Five steady-state workload independently reconciled all 1,401 acknowledged PostgreSQL updates across 2,000 entities. Retained heap moved from 16,752,776 to 17,113,056 bytes at its after-GC checkpoints. All 20 churn cycles restored entity, index, lock, and in-flight counts. Ten driver lifecycle cycles returned to four observer PostgreSQL sessions and one observer Redis client, and the renewal queue ended empty. [Round Five measurements](Database-Engine/src/test/unified/recheck/csv/r5-memory-retention.csv) · [Driver cycles](Database-Engine/src/test/unified/recheck/csv/r5-lifecycle-retention.csv).

The 181-second numerical soak reconciled 36,000 calls with zero pending entries and retained failures. Its after-GC checkpoints moved from 15,248,240 to 15,513,416 bytes. All 110 lifecycle checks and 20 distributed churn cycles completed. Abrupt PostgreSQL and Redis restarts and the Redis proxy delay and disconnect recovered. During the numerical outages, PostgreSQL confirmed that both rejected deltas remained uncommitted. Each delta was restored once after recovery, and both stores agreed after replay. [Numerical soak](Database-Engine/src/test/unified/recheck/csv/numerical-soak.csv) · [Lifecycle and churn](Database-Engine/src/test/unified/recheck/csv/numerical-lifecycle.csv) · [recovery test source](Database-Engine/src/test/round6/RoundSixFaults.java) · [Numerical outages](Database-Engine/src/test/unified/recheck/csv/numerical-outages.csv).

## Reconstructed Round One and Round Two verification

This campaign evaluates replacement suites against the surviving Round One and Two requirements. The historical results remain **41/61** and **71/75**, with Round Two scored at **82/100**. The prior unified recheck remains **690.90/700**. Both original rosters and the historical identities of the 14 blocked Redis scenarios remain unavailable. The replacement scores below belong to a separate assessment. [Historical progression](#testing-progression) · [reconstructed requirements](Database-Engine/src/test/unified/recheck/csv/reconstructed-requirements.csv).

### Replacement criteria

Each reconstructed round has 12 equally weighted criteria. Eleven cover functional correctness, data integrity, thread safety, distributed concurrency, cache consistency, index correctness, tenant isolation, serialization and converters, fault tolerance, crash recovery, and resource management. The additional criterion covers performance and stress. Each earns credit only when every required assertion and workload meets its stated condition. The two rounds use separate requirements and scores. One execution can supply evidence to both when they require the same guarantee.

Round One requires the five documented defect triggers, CRUD and bulk behavior, all valid tier and coherence combinations under both tenant scopes, locking and index contention, interrupted writes, failure recovery, and resource cleanup. Round Two repeats those defect triggers and checks post-commit reservation recovery, expired-lease rollback, and converted lookup equality. Its 14 explicitly named replacement Redis paths cover coherence, tenant isolation, contention, expiry and renewal, restart, and interrupted writes. These are current test cases selected for the documented behavior. The matching count does not identify the original blocked cases. [Executable criteria](Database-Engine/src/test/unified/csv/round-one-two-criteria.csv) · [Replacement Redis cases](Database-Engine/src/test/unified/round-one-two/csv/redis-replacement-paths.csv).

The stress criterion requires the same 48 workload and worker-count pairs as the archived Round Two matrix, 580,000 attempted calls, zero operation errors, and agreement between acknowledged and committed indexed updates. It also requires four sustained warm windows with successful calls matched to Redis commands, the mixed workload's independent database and index checks, and the bounded retention checkpoints. The rubric does not set a throughput threshold. A diagnostic repeat remains separate from the scored first matrix. [Score verification](Database-Engine/src/test/unified/py/score-round-one-two.py).

### Reconstructed results

| Round | Historical result | Historical technical score | Prior unified score | Reconstructed score |
| --- | --- | ---: | ---: | ---: |
| One | 41/61 | Unrecorded | 95.45/100 | **91.67/100** |
| Two | 71/75 | 82/100 | 95.45/100 | **91.67/100** |

Both suites met **11 of 12 criteria**. All **106 automated cases passed**, comprising 42 module cases, 48 existing Engine cases, and 16 additional invocations. There were zero failed, skipped, or aborted cases. The four new test classes add 11 shared-scope configurations to the 11 existing isolated configurations, three converter-backed group checks, one mixed contention case, and one deterministic PostgreSQL pool exhaustion case. All 14 reconstructed Redis paths, all five Round One defect triggers, and all four Round Two regression invocations passed. The tested production fingerprints match the 690.90/700 unified snapshot. No new production defect was confirmed. [Per-case results](Database-Engine/src/test/unified/round-one-two/csv/test-cases.csv) · [Criterion outcomes](Database-Engine/src/test/unified/round-one-two/csv/criterion-results.csv) · [Tested production fingerprint](Database-Engine/src/test/unified/round-one-two/csv/source-fingerprints.csv).

The mixed workload used two independent Engines and 16 workers. Its 960 work units included hot-key updates, disjoint indexed updates, concurrent reads, and create/read/delete cycles. PostgreSQL and Redis each matched the expected 240 hot-key updates, 240 disjoint updates, and 25 retained entities. Transient rows and index memberships were cleared. Under deliberate pool exhaustion, the Holder invoked its failure callback once, skipped the mutation consumer, and left PostgreSQL and Redis index state unchanged. After returning the connections, the next indexed update committed and reconciled. [Mixed workload](Database-Engine/src/test/unified/round-one-two/csv/mixed-contention.csv) · [Pool pressure case](Database-Engine/src/test/unified/UnifiedLegacyPoolPressureTest.java).

### Performance and resource observations

| Observation | First measured run | Diagnostic repeat |
| --- | ---: | ---: |
| Distributed indexed updates at 1,000 workers | 887/1,000 acknowledged and committed | 1,000/1,000 acknowledged and committed |
| Indexed update P99 | 3,009.52 ms | 2,608.51 ms |
| PostgreSQL active connections / peak waiters during indexed updates | 8 / 992 | 8 / 992 |
| Distributed warm burst at 1,000 workers | 150,581 reads/sec | 102,957 reads/sec |

The first matrix completed 579,887 of 580,000 calls successfully. All 113 failures occurred in the 1,000-worker indexed-update phase. Its timing and waiters are consistent with pool saturation. The original benchmark captured the outer update exception, so its exact underlying cause remains unverified. A separate deterministic exhaustion test reproduced HikariCP's connection timeout and verified clean rejection and recovery. The 24-phase diagnostic repeat completed all 556,000 calls without errors. The scored matrix retains its first-run result, and both scores therefore withhold the stress criterion. The two runs do not establish a throughput regression. [First matrix](Database-Engine/src/test/unified/round-one-two/csv/fixed-matrix.csv) · [Diagnostic repeat](Database-Engine/src/test/unified/round-one-two/csv/fixed-matrix-diagnostic-replay.csv) · [Archived Round Two comparison](Database-Engine/src/test/unified/round-one-two/csv/round-two-comparison.csv).

The four sustained warm-read windows completed 1,337,196 calls with zero errors. At 1,000 workers the two runs measured 122,408 to 140,382 reads/sec. The three-minute retention run independently reconciled all 1,401 PostgreSQL updates across 2,000 entities. After-GC heap moved from 16,838,392 to 17,148,816 bytes. All 20 churn cycles cleared entity and index entries, and all 10 driver lifecycle cycles restored the observer connection counts and ended with zero queued renewals. [Sustained samples](Database-Engine/src/test/unified/round-one-two/csv/warm-reads.csv) · [Retention checkpoints](Database-Engine/src/test/unified/round-one-two/csv/inputs/retention/memory-retention.csv) · [Driver lifecycle](Database-Engine/src/test/unified/round-one-two/csv/inputs/retention/lifecycle-retention.csv).

## Shared runner verification

The shared campaign ran on Windows with Java 25 and disposable PostgreSQL 17.11 and Redis 7.4.12 containers. All **139 unified cases** and **16 additional Round One and Two reconstruction cases** passed. The unified historical-roster assessment remained **690.90/700**. The two replacement suites each met **12/12 criteria (100/100)** in this run. The original Round One and Two case rosters remain unavailable. [Unified counts](Database-Engine/src/test/unified/refactor/csv/unified-test-counts.csv) · [Unified scores](Database-Engine/src/test/unified/refactor/csv/unified-round-scores.csv) · [Reconstruction results](Database-Engine/src/test/unified/refactor/csv/reconstruction-scores.csv).

| Workload | Measured result |
| --- | ---: |
| Original fixed-work matrix | 48 phases, 580,000 operations |
| Separate read-matrix diagnostic | 24 phases, 556,000 operations |
| Controlled warm reads | 30 runs, 10,083,204 calls including 20 historical calibration runs |
| Round Six workloads | 16 historical replay samples, 26 additional reduced-budget samples |
| Round Seven numerical benchmarks | 36 phases, 117,301,440 fully reconciled submissions |
| Isolated admission comparison | 60 samples, 36,000,000 verified submissions |
| Round Seven distributed soak | 36,000 reconciled submissions |

The workloads above completed with zero operation errors. The 100-million-call numerical phase is included in the Round Seven benchmark total. It reconciled across 2,000 entities at **5,244,623 submissions/sec**. The current snapshot’s 1,000-worker sustained warm-read median was **142,122 operations/sec**. These are Windows measurements at the recorded worker counts, data sizes and quotas. [Warm-read metrics](Database-Engine/src/test/unified/refactor/csv/warm-read-summary.csv) · [Numerical reconciliation](Database-Engine/src/test/unified/refactor/csv/numerical-persistence.csv) · [Admission measurements](Database-Engine/src/test/unified/refactor/csv/numerical-admission-lock.csv).

The first unified run completed the workloads and returned exit 1 because of a report phase-name mismatch and an incorrect JFR entry point. The corrected report pipeline returned exit 0 against the preserved logs and recordings. The supplemental Windows run also reproduced the two expected converter failures on the archived R3 sources and passed all eight converter checks on the archived R4 sources. The final Windows launcher passed the 90-case `tests-only` profile and exited cleanly. A WSL check exercised actual systemd CPU, memory, swap and process limits, the inherited file-size limit, and timeout cleanup. Those Windows and WSL results are historical. The latest native Ubuntu archive status is recorded separately. [historical Windows phase timings](Database-Engine/src/test/unified/refactor/csv/phases.csv) · [Supplemental Windows phases](Database-Engine/src/test/unified/refactor/csv/supplemental-phases.csv).

## Current unified scoring

`unified-round-scores.csv` assesses each round out of 100 using the current campaign's executable criteria. The combined technical assessment sums all seven scores. A **700/700** requires full current verification for every round. The release gate also checks the full regression results and shared shutdown cases. Published historical scores remain unchanged.

| Rounds | Evidence required for full credit |
| --- | --- |
| One and Two | All twelve independently reconstructed criteria for each round, the named defect-trigger replays, and shared shutdown checks. The reconstructed criteria require live case results, persistence checks, sustained warm reads, retention, and the zero-error benchmark matrix. |
| Three and Four | The named current regression methods and their expected invocation counts, the archived converter controls that establish the before-and-after behavior, and the full benchmark matrix. `unified-current-case-coverage.csv` identifies missing or unexpected cases. |
| Five | The regression suite, full benchmark matrix, controlled warm-read comparison with JFR evidence, and authoritative retention and lifecycle checks. |
| Six | The required workload matrix, fault recovery, lifecycle and safety checks, JFR evidence, and the full configured soak. |
| Seven | The ten numerical criteria, reconciled benchmark workloads and steady-state soak, and shared shutdown admission checks. |

`unified-historical-roster-preservation.csv` reports original assessments and source preservation separately. Rounds One and Two have unavailable original rosters. Rounds Three and Four report exact source matches against their manifests. Rounds Five through Seven have no source-roster audit in the unified profile. A missing original roster or a changed historical source does not reduce a current technical score when the independent executable criteria pass. The [reconstructed criteria](Database-Engine/src/test/unified/csv/round-one-two-criteria.csv), [current case manifest](Database-Engine/src/test/unified/csv/current-executable-cases.csv), and [historical source manifests](Database-Engine/src/test/unified/csv/historical-rosters.csv) describe the evidence for each assessment.

## Reproducing tests

The [Windows launcher](run-database-docker.ps1) and [Ubuntu launcher](run-database-ubuntu.sh) live in the Database module root. They use the same [campaign](Database-Engine/src/test/py/campaign.py), [workload plans](Database-Engine/src/test/py/campaign_workloads.py), Java classes, and scoring scripts. All six modules keep Maven-managed tests in their standard `src/test/java/` packages. Engine integration classes live in `src/test/integration/`. Each Engine round keeps Java harnesses directly under the round directory, Python under `py/`, tabular evidence under `csv/`, and logs, JFR recordings, and reports under `etc/`. The historical runner sources are archived with their evidence.

Unified mode runs the Round Six smoke and a separate full mixed-workload soak with the configured `--soak-seconds` duration, 180 seconds by default. The full soak earns credit only with a duration-limited run, successful calls, authoritative reconciliation, and both GC checkpoints. Check `soak-results.csv` for measurements and `round6-soak-status.csv` for the verdict, including an operation-budget or deadline cap. The historical standalone `round6` profile retains its smoke workload, and the advanced profiles retain their separate scalability sweeps.

`unified-roster-match.csv` records each Round Three and Four source comparison. The verifier normalizes CRLF to LF and accepts a uniquely relocated source in the same module only when its SHA-256 matches the historical manifest. The historical preservation report retains this strict comparison. Unified still exits nonzero when required current evidence is missing or fails, including an incomplete Round Six full soak.

Add ordinary cases to the owning module’s Maven test package. Register a new benchmark or verification workload in the shared Python plan and keep its Java entry point beside the other harnesses for that round. Historical scoring gates continue to use the case counts and operation budgets defined for their original scope.

### Windows and IntelliJ

Run from the `Database` directory with JDK 25, Maven, Python 3.10 or later, and Docker Desktop in Linux-container mode. The PowerShell launcher creates disposable, authenticated PostgreSQL and Redis containers on fixed loopback ports and cleans up its resources. It tests the current working tree. `-Offline` uses cached Maven artifacts and Docker images.

```powershell
$runner = '.\run-database-docker.ps1'
& $runner -Profile tests-only
& $runner -Profile round1
& $runner -Profile round2
& $runner -Profile round3
& $runner -Profile round4
& $runner -Profile round5
& $runner -Profile round6
& $runner -Profile round7
& $runner -Profile unified
```

Use the same command in an IntelliJ terminal or External Tool with `Database` as the working directory. From the Foundation root, use `.\Database\run-database-docker.ps1`. IntelliJ and Maven also run the standard unit tests directly. Backend-dependent cases need the corresponding disposable connection environment. The Windows campaign provisions that environment. `-JavaHome` selects JDK 25 explicitly. `-Output` selects the evidence destination, which defaults to `target/database-verification` under the Foundation root. Set any custom destination outside the Database reactor's Maven build directories so reports survive `mvn clean`. A unique directory and compressed archive are produced for each run.

Run the focused PostgreSQL restart and lifecycle recheck from the Foundation root with JDK 25 on `PATH` and Docker Desktop running. The recheck runs the existing test suites, then records retry boundaries, 50 abrupt PostgreSQL restarts and 100 driver lifecycle cycles in separate phase logs. [Retry checks](Database-Engine/src/test/round6/RoundSixPostgresRetryChecks.java) · [Restart and index checks](Database-Engine/src/test/round6/RoundSixPostgresRecovery.java) · [Lifecycle checks](Database-Engine/src/test/round6/RoundSixLifecycle.java).

```powershell
python -B Database/Database-Engine/src/test/round6/py/verify-postgres-recovery.py
```

For a fixture-level run after Maven has generated Surefire reports, use the [single-suite launcher](Database-Engine/src/test/run-engine-integration.ps1) with the same disposable connection environment. The fixture runner can invoke the original read and mutation benchmarks separately.

```powershell
$suite = '.\Database-Engine\src\test\run-engine-integration.ps1'
& $suite -RoundOneTwoSuite existing
& $suite -RoundOneTwoSuite added
& $suite -Benchmark
& $suite -MutationBenchmark
```

### Current campaign readiness

The source and JUnit discovery audit found **172 test methods and 222 invocations**. Parameterized invocations are counted individually. The reactor discovers 51 invocations through Maven Surefire on JDK 25. The shared campaign compiles and selects Engine integration suites separately. [Current case roster](Database-Engine/src/test/unified/csv/current-executable-cases.csv).

| Suite | Invocations | Scope |
| --- | ---: | --- |
| Maven reactor | 51 | API 4, LOCAL 5, Redis 11, PostgreSQL 18, Concurrency 5, Engine 8. This includes the typed storage and PostgreSQL query checks. |
| Engine baseline | 48 | Tier and tenant matrix, CRUD and mutation recovery, exact lookups, locking, and cross-process/backend recovery. |
| Query regression | 13 | Typed compiler checks, independent and combined tiers, ordering and limits, literal matching, JSON paths, cache expiry, and concurrent structured updates. |
| Cache and MEMORY regression | 45 | Policies, pinning, coherence, TTLs, batch operation counts, temporary ownership, and the seven partial-commit cases. |
| Round Six integrity | 5 | Seeded model, revision checks, and distributed contention. |
| Numerical correctness | 41 | Numeric deltas, buffering, locking, reconciliation, failures, and isolation. |
| Unified shutdown and reconstruction | 19 | Three admission checks and 16 reconstructed Round One and Two cases. |

`tests-only` expects **157** invocations. Unified expects **222 distinct** invocations plus **109 intentional replays and archived controls**, including the two expected failures in the R3 converter control. Ultimate expects **203 distinct** invocations. Both run the existing fixed performance and cache checks. Unified additionally runs the historical and reconstructed rounds, paired read measurements, and the numerical workload. Ultimate runs the extended cache, lifecycle, fault, scalability, and soak phases. A missing case identity, skipped test, missing output, or failed mandatory phase prevents a passing verdict.

| Runner | Purpose |
| --- | --- |
| [`run-database-ubuntu.sh`](run-database-ubuntu.sh) | Validates the local plan with `--check`. Campaign runs use a disposable checkout, authenticated loopback backends, a systemd scope, and archived evidence. |
| [`run-database-docker.ps1`](run-database-docker.ps1) | Windows campaign entry point with the same shared profile logic, Docker Desktop provisioning, reporting, and cleanup. |
| [`src/test/run-engine-integration.ps1`](Database-Engine/src/test/run-engine-integration.ps1) | Runs the selected Engine, reconstruction, or benchmark fixture against existing test backends. A fixture run without owned backend identities explicitly excludes the two Docker restart cases. |
| [`src/test/run-database-docker.ps1`](Database-Engine/src/test/run-database-docker.ps1) | Compatibility entry point for the Maven reactor and Engine integration, optionally including the original fixed benchmark matrix. It uses the shared Windows runner and writes evidence to the campaign output directory. |
| [`round5/Run-Regression.ps1`](Database-Engine/src/test/round5/Run-Regression.ps1) | Replays the archived Round Five baseline or final regression in its initialized scratch checkout. It expects 42 Maven cases plus 44 baseline or 48 final Engine invocations. |

The readiness audit compiled the current test sources, ran JUnit discovery, checked all launcher syntax, and validated both Ubuntu argument plans with the authorized limits. **19 lightweight runner and reporting checks** and **four focused Java cases** passed. The Java cases verified generic query compilation, concurrent bean updates and LOCAL invalidation, cross-JVM MEMORY queries, and the capped crash-recovery peer JVM. The mixed-tier guarantee remains asserted at **one PostgreSQL checkout, one Redis `HMGET`, and zero Redis `HGET` calls**. Historical campaign results retain their original scope. Native systemd enforcement and full campaign execution remain to be verified on the dedicated server.

### Short campaign execution check

Run `--verify-execution` before starting a long campaign. It provisions disposable backends and uses the campaign's normal compilation, JUnit and workload launchers. Both profiles run a five-second mixed Round Six soak, a five-second numerical soak, and bounded workloads across the four storage configurations. The mixed soak gives only the Redis sentinel an isolated short deadline and verifies its expiration while PostgreSQL retains all durable rows. The runner checks each shard's operations, reconciled data, final checkpoints and JFR file. Ultimate also runs the real 1,025-entry expiration backlog, snapshot retention, temporary short-TTL observation, and reduced scalability scheduling. Unified includes historical selectors, reconstructed cases, archived converter controls and bounded numerical lifecycle and outage checks.

PostgreSQL reconciliation checks each expected durable entity against the workload's per-entity increment counts before Redis validation. Redis checks apply to live cache entries and do not refresh their deadlines. The sentinel is never selected for mixed mutations. Its Redis expiry therefore leaves PostgreSQL's sentinel intact. The bounded reports write `round6-bounded-soak-status.csv`, `execution-verification.csv`, `cache-verification.csv` and the phase and workload evidence. They exercise the full report generators without awarding full-duration credit. Full calibration, full scalability sweeps and the five- and ten-minute default cache observations remain part of the existing full scope.

The standalone compiler exposed a fixture dependency that the Maven reactor and source discovery audit missed. The MEMORY reservation test now uses the polling method in the shared Engine fixture, which is compiled before both Engine and cache launchers. The launchers validate actual class, method and invocation evidence against their rosters. The archived Round Five replay uses its own compiler and classpath.

The earlier Windows JDK 25 execution checks passed in **404.9 seconds for Unified** and **354.3 seconds for Ultimate**. Both exercised 51 Maven, 48 Engine, 13 query, 45 cache, five Round Six, and 41 numerical invocations without skips or unexpected failures. Unified also passed the four historical selections, 16 reconstructed cases, and both shutdown replays. The archived converter comparison reproduced two expected R3 failures and passed all six R4 cases. The archived Round Five Final wrapper separately passed 42 Maven and 48 Engine invocations. Both short campaigns checked the bulk reconstruction budget of one PostgreSQL checkout, one Redis `HMGET`, and zero Redis `HGET` calls. The full reporters consumed the captured evidence and rejected the missing full-duration workloads.

The expanded Windows Ultimate and Unified runs passed in **617.4 and 606.3 seconds**, respectively. Each actual mixed soak completed **60 operations with zero failures**, reconciled **four PostgreSQL entities and 12 committed increments**, and validated all **three live Redis entries** after the sentinel expired. The earlier focused 13-second reproduction failed at the old Redis size assertion despite 52 successful calls. With reconciliation repaired, its repeat passed with the same 52 successful calls, four durable entities, ten committed increments, and three live Redis entries. Both expanded runs generated readable archives and removed their disposable backends. Native Ubuntu provisioning and systemd execution remain unverified by these Windows runs.

On Windows, run from the repository root with JDK 25 in `JAVA_HOME`.

```powershell
.\Database\run-database-docker.ps1 -Profile unified -CampaignOptions @('--verify-execution', '--limit', '900')
.\Database\run-database-docker.ps1 -Profile ultimate -CampaignOptions @('--verify-execution', '--limit', '900')
```

On Ubuntu, run from `Database` and use a published revision containing the repair.

```bash
bash ./run-database-ubuntu.sh --unified --verify-execution --ref YOUR_PUBLISHED_REF --scope-cpu-percent 800 --scope-memory-mib 16384 --backend-cpus 1 --backend-memory-mib 256
bash ./run-database-ubuntu.sh --ultimate --verify-execution --ref YOUR_PUBLISHED_REF --scope-cpu-percent 800 --scope-memory-mib 16384 --backend-cpus 1 --backend-memory-mib 256
```

### Everything campaign

Everything runs the Unified and Ultimate scope with one reactor, one set of owned PostgreSQL and Redis backends, and one evidence archive. Its full gate requires the existing seven-round assessment, the extended Round Six gate, the numerical gate, cache and resource checks, and complete workload evidence.

| Coverage | Unified | Ultimate | Everything |
| --- | --- | --- | --- |
| Six-module reactor, Engine, query, and cache regression suites | Yes | Yes | Shared once |
| Numerical correctness and compatibility | Round Seven | Compatibility replay | Shared once under the same 41-invocation roster |
| Historical Rounds 1–4, shutdown replays, reconstructed cases, and R3/R4 controls | Yes | — | Yes |
| Original read and mutation matrices | Yes | Yes | Shared once, plus the independent reconstruction read replay |
| Controlled warm reads, retention, entity churn, and reconstructed scoring | Yes | — | Yes |
| Redis cache restart, expiry backlog, snapshot retention, and observed default TTLs | — | Yes | Yes |
| Round Six integrity and PostgreSQL retry boundaries | Yes | Yes | Shared once |
| Historical four-tier workload matrix, payload sample, smoke soak, and mixed-GC shards | Yes | — | Yes |
| Advanced all-tier workloads, two group limits, payload and ZGC samples, and worker, entity, and JVM sweeps | — | Yes | Yes |
| Round Six fault, Redis network, and lifecycle harnesses | Historical settings | Extended settings | Shared harnesses at the extended settings |
| Main authoritative mixed soak | Yes | Yes | Shared once at the requested duration |
| Numerical benchmarks, simulations, admission control, lifecycle, recovery, and numerical soak | Yes | — | Yes |
| Full seven-round scores, extended technical verification, and resource audit | Seven rounds | Extended Round Six | Both in one report |

The minimum normal `--soak-seconds` is **5**. It applies separately to the main mixed soak and the numerical soak. At `28800`, each runs for eight hours, sequentially. The original fixed-duration retention and smoke workloads, default TTL observations, benchmarks, and scalability schedule still run at their normal settings. Larger configured workloads remain subject to existing safety caps and required evidence gates.

From the repository root on Ubuntu, use a published ref containing the campaign:

```bash
bash Database/run-database-ubuntu.sh --everything --ref YOUR_PUBLISHED_REF --soak-seconds 5 --scope-cpu-percent 800 --scope-memory-mib 16384 --backend-cpus 4 --backend-memory-mib 4096
bash Database/run-database-ubuntu.sh --everything --ref YOUR_PUBLISHED_REF --soak-seconds 28800 --scope-cpu-percent 800 --scope-memory-mib 16384 --backend-cpus 4 --backend-memory-mib 4096
```

Use the bounded verification mode to exercise orchestration and read its archive before starting full execution. It runs workload families with smaller inputs, including the two real soaks, warm calibration, historical retention, representative scalability samples, numerical simulations and admission comparison. It preserves the real compiler, backend, reconciliation, report, and cleanup paths. Its `BOUNDED PASS` verdict leaves all full scores unverified.

```bash
bash Database/run-database-ubuntu.sh --everything --verify-execution --ref YOUR_PUBLISHED_REF --scope-cpu-percent 800 --scope-memory-mib 16384 --backend-cpus 1 --backend-memory-mib 256
```

```powershell
.\Database\run-database-docker.ps1 -Everything -CampaignOptions @('--verify-execution')
```

The archive includes `everything-verification-gate.csv`, `unified-round-scores.csv`, `technical-scores.csv`, `numerical-scores.csv`, the per-module and suite summaries, and the phase, workload, soak, and cleanup evidence.

Windows JDK 25 bounded verification completed in **993.1 seconds**, exited **0**, and passed **222 of 222 unique correctness invocations** without skips or aborts. It ran 12 historical warm comparisons, 39 Round Six workload phases, and eight numerical admission measurements. The mixed soak completed 60 operations and reconciled four PostgreSQL entities, 12 increments, and three live Redis entries after sentinel expiration. The numerical soak reconciled 1,000 submissions with zero mismatches. The archive contained 55 JFR recordings, and cleanup left zero owned containers and networks. The 21 report replays accepted genuine bounded evidence, rejected incomplete or substituted evidence, and withheld full scoring. Native Ubuntu execution and full-duration scores remain unverified.

The native Ubuntu Unified run at `1eebed2fbcf3e9f72d827bebb5d3b6bd31023748` recorded **664.24/700** with all **222 correctness invocations** passing. Live reconstruction now requires both current MEMORY reservation cases. A live payload keeps its reservation, and an expired payload allows a new owner to claim the value. Archived reconstruction retains its original criterion. An isolated scoring replay using current test invocations and archived workload measurements reached 12/12 criteria for each reconstruction and cleared the preparation gate for the mixed soak. Round Five and Round Seven now assess their own phase evidence in combined profiles. The combined verdict still requires every applicable gate to pass.

Focused Windows verification under one CPU and 256 MiB per backend ran the mixed soak for **5.001585 seconds** and reconciled 60 operations, 12 increments, and eight durable entities. The numerical soak ran for **5.024 seconds** and reconciled 1,000 submissions. Both completed their GC checkpoints. The numerical report and bounded verifier check the final submitted, pending, and failed counts. Actual bounded evidence replay passed. Three negative controls withheld that verdict when the numerical run was short, the final GC checkpoint was missing, or work remained pending. Full native scores for the repaired revision remain unverified.

Two five-second Windows measurements per revision and worker count reproduced lower current warm-read throughput. Median archived R4 and current rates were **2,037 and 1,828 reads/sec** at one worker and **106,008 and 62,258 reads/sec** at 1,000 workers. The measured reads used one Redis `HGET` each and sampled zero active or waiting PostgreSQL connections. The current warm path also checks Redis expiry and extends the deadline atomically. Redis counters confirmed the added `TIME`, `ZSCORE`, and `ZADD` work. Current JFR samples also showed entity-specific subscription bookkeeping. The controlled runs establish a throughput difference under these quotas. They leave the individual cost of each change on native Ubuntu unmeasured.

### Dedicated Ubuntu server

Run from the directory containing `run-database-ubuntu.sh`.

```bash
bash ./run-database-ubuntu.sh --check --unified
bash ./run-database-ubuntu.sh --tests-only
bash ./run-database-ubuntu.sh --benchmarks
bash ./run-database-ubuntu.sh --unified
bash ./run-database-ubuntu.sh --unified --ref YOUR_PUBLISHED_REF
bash ./run-database-ubuntu.sh --ultimate --soak-seconds 10800
```

The three-hour setting applies to the Ultimate soak. Preparation, the other verification phases, and cleanup have separate budgets. Use a published ref containing the fixes when the default branch points elsewhere. The [Ubuntu orchestrator](run-database-ubuntu.sh) clones a disposable checkout and resolves the repository default branch unless `--ref` is supplied. The selected ref must contain the shared campaign. Its checked-in Python and Java code determine the tests and scoring. The launcher provisions pinned disposable backends, binds explicit loopback ports, bounds the process tree in a transient systemd scope, monitors host headroom, and archives results even on test failure. It runs against a local Docker Unix socket with Docker Engine 28 or later and requires cgroup v2. It does not change system services or Docker configuration.

Run Unified first for broad correctness and historical coverage. Run Ultimate afterward when extended lifecycle, fault, capacity, or soak evidence is required. Both repeat the 203 shared correctness invocations and the fixed performance matrix. Use the published ref containing the audit changes in place of `YOUR_PUBLISHED_REF`.

```bash
bash ./run-database-ubuntu.sh --unified --ref YOUR_PUBLISHED_REF --scope-cpu-percent 800 --scope-memory-mib 16384 --backend-cpus 4 --backend-memory-mib 4096
bash ./run-database-ubuntu.sh --ultimate --ref YOUR_PUBLISHED_REF --scope-cpu-percent 800 --scope-memory-mib 16384 --backend-cpus 4 --backend-memory-mib 4096 --soak-seconds 10800
```

Both launchers preserve `tests-only`, `benchmarks`, `comprehensive`, `extreme`, `ultimate`, `numerical`, and `unified` profiles, and support `round1` through `round7`. On Windows, select them with `-Profile`. On Ubuntu, use `--tests-only`, `--benchmarks`, or the corresponding profile flag. Advanced profiles retain their phased budgets. The unified profile runs the completed verification workloads, including the archived R3/R4 warm-read calibration and the independent Round One and Two reconstructed criteria. Historical calibration requires both archived commits locally. The launcher records missing archives and phases capped by configured resource limits.

### Re-scoring preserved reconstruction evidence

Run from the Foundation repository root.

```powershell
python -B Database/Database-Engine/src/test/unified/py/score-round-one-two.py Database/Database-Engine/src/test/unified/round-one-two ./round-one-two-rescore
```

The Python command reconstructs the saved input view from its `csv/inputs/` and `etc/inputs/` directories and writes a separate report. Its exit status reflects the scored criteria. For the original Round Five inputs and invocation sequence, see the [historical reproduction record](Database-Engine/src/test/round5/etc/reproduction.md).

## Verification evidence

| Evidence | Files |
| --- | --- |
| Focused snapshot replacement | [Case results](#focused-snapshot-replacement-recheck) · [Coherence checks](Database-Engine/src/test/cache/CacheCoherenceTest.java) · [Registry checks](Database-Engine/src/test/cache/PinSnapshotRegistryTest.java) |
| Windows campaigns and native Ubuntu status | [Cache and bulk retrieval campaign](#windows-cache-and-bulk-retrieval-campaign) · [Earlier recovery recheck](#earlier-windows-recovery-recheck) · [Dedicated-server scope](#dedicated-server-scope) |
| Automated results | [Test results by module](Database-Engine/src/test/round5/csv/test-results.csv), [baseline Surefire](Database-Engine/src/test/round5/csv/baseline-surefire.csv), [Round Five verification report](Database-Engine/src/test/round5/etc/verification-report.md), [final Surefire](Database-Engine/src/test/round5/csv/final-surefire.csv) |
| Historical rounds | [Testing progression](#testing-progression), [round-two read results](Database-Engine/src/test/round2/csv/benchmark-results-round2.csv), [round-three read results](Database-Engine/src/test/round3/csv/benchmark-results-round3.csv), [round-four read results](Database-Engine/src/test/round4/csv/benchmark-results.csv), [original benchmark matrix and comparison files](#benchmark-results) |
| Raw controlled benchmarks | [Per-run metrics including warm-ups](Database-Engine/src/test/round5/csv/benchmark-warm-reads-raw.csv), [distribution statistics](Database-Engine/src/test/round5/csv/benchmark-warm-reads-summary.csv), [R3/R4 paired differences](Database-Engine/src/test/round5/csv/benchmark-round3-round4-comparison.csv) |
| Comparative analysis and JFR | [Comparison analysis](Database-Engine/src/test/round5/etc/benchmark-analysis.md), [JFR event and stack analysis](Database-Engine/src/test/round5/csv/profiling/jfr-event-summary.csv) |
| Memory and lifecycle | [Memory and churn samples](Database-Engine/src/test/round5/csv/memory-retention.csv), [lifecycle measurements](Database-Engine/src/test/round5/csv/lifecycle-retention.csv), [retention report](Database-Engine/src/test/round5/etc/verification-report.md), [host and Docker utilization](Database-Engine/src/test/round5/csv/resource-usage.csv) |
| Test and workload source | [Round-five integration tests](Database-Engine/src/test/round5/RoundFiveIntegrityTest.java), [controlled benchmark](Database-Engine/src/test/round5/RoundFiveWarmReads.java), [retention and lifecycle workloads](Database-Engine/src/test/round5/RoundFiveRetention.java), [test coverage summary](Database-Engine/src/test/round5/etc/test-coverage-summary.md) |
| Reproduction and environment | [Round-five reproduction](Database-Engine/src/test/round5/etc/reproduction.md), [round-four setup](#round-four-setup) |
| Final reports | [Verification report](Database-Engine/src/test/round5/etc/verification-report.md), [defect assessment](Database-Engine/src/test/round5/etc/confirmed-defects.md) |
| Round Seven | [Numerical verification](#round-seven-numerical-mutations), [case results](Database-Engine/src/test/round7/csv/local-test-results.csv), [raw benchmark metrics](Database-Engine/src/test/round7/csv/local-benchmark-results.csv), [persistence accounting](Database-Engine/src/test/round7/csv/local-persistence.csv) |
| Round Seven fix verification | [Repeat report](#round-seven-fix-verification), [case results](Database-Engine/src/test/round7/recheck/csv/test-results.csv), [benchmark comparison](Database-Engine/src/test/round7/recheck/csv/benchmark-comparison.csv), [admission lock measurements](Database-Engine/src/test/round7/recheck/csv/admission-lock.csv) |
| Unified Rounds 1–7 | [Score and release verdict](#unified-rounds-17-verification), [local phases](Database-Engine/src/test/unified/evidence/csv/local-phases.csv), [source fingerprints](Database-Engine/src/test/unified/evidence/csv/source-fingerprints.csv), [historical replays](Database-Engine/src/test/unified/evidence/csv/unified-historical-cases.csv), [benchmark comparisons](Database-Engine/src/test/unified/evidence/csv/legacy-comparison.csv), [JFR event counts](Database-Engine/src/test/unified/evidence/csv/jfr-events.csv), [historical scores](Database-Engine/src/test/unified/evidence/csv/unified-round-scores.csv) |
| Unified Rounds 1–7 recheck | [Scores](Database-Engine/src/test/unified/recheck/csv/unified-round-scores.csv), [run phases](Database-Engine/src/test/unified/recheck/csv/local-phases.csv), [test counts](Database-Engine/src/test/unified/recheck/csv/unified-test-counts.csv), [archived calibration](Database-Engine/src/test/unified/recheck/csv/historical-warm-calibration.csv) |
| Reconstructed Rounds One and Two | [scores](Database-Engine/src/test/unified/round-one-two/csv/scores.csv), [case results](Database-Engine/src/test/unified/round-one-two/csv/test-cases.csv), [benchmark comparison](Database-Engine/src/test/unified/round-one-two/csv/round-two-comparison.csv), [profiling summary](Database-Engine/src/test/unified/round-one-two/csv/jfr-events.csv) |
| Shared runner verification | [Windows test counts](Database-Engine/src/test/unified/refactor/csv/unified-test-counts.csv), [phase timings](Database-Engine/src/test/unified/refactor/csv/phases.csv), [memory and churn](Database-Engine/src/test/unified/refactor/csv/r5-memory-retention.csv), [lifecycle](Database-Engine/src/test/unified/refactor/csv/numerical-lifecycle.csv), [fault recovery](Database-Engine/src/test/unified/refactor/csv/fault-recovery-results.csv), [production fingerprints](Database-Engine/src/test/unified/refactor/csv/source-fingerprints.csv) |

## Production readiness

Targeted Redis coherence earned 100/100 across the original 13 focused Windows cases and the three follow-up checks, with no confirmed defect in that scope. The Unified, Windows Ultimate, and native Ubuntu Ultimate scores belong to previous revisions. Full campaign and native Ubuntu verification for targeted coherence remain pending. [Latest verification and evidence status](#latest-verification) · [Distributed upgrade requirements](INSTALLATION.md#holder-registration).

### Dedicated-server scope

A three-hour native Linux soak measures sustained operation and cleanup under the server's recorded configuration and quotas. Multi-day stability, maximum sustainable production throughput, multi-machine behavior, and large-scale network partition recovery remain unverified. PostgreSQL and Redis commit independently, and a buffered numerical submission still requires a successful flush for persistence. Replica failover, cluster-aware consistency, and horizontal sharding are outside the verified scope.

Return to the [Database guide](README.md) or follow [installation and configuration](INSTALLATION.md).
