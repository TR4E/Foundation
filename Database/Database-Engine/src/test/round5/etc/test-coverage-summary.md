# Round-five verification scope

## Original suite

The baseline uses the 42 Surefire cases and the 44 JUnit Platform integration invocations recorded in round four. The integration count includes 11 storage tier and coherence combinations, two MEMORY reservation variants, and two converter lookup tiers. The original Java tests and their assertions are unchanged.

| Module      | Source reviewed                                                                                                     | Round-five evidence                                                                                                                                        |
|-------------|---------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------|
| API         | Typed property and converter contracts, tier and scope definitions, optional provider capabilities                  | Four original cases, plus the existing typed Holder contracts exercised by the integration workloads                                                       |
| Local       | Concurrent map operations, conditional ownership, group removal, bulk access, caller reference semantics            | Five original cases and entity, unique-key, and group-key counts after each churn cycle                                                                    |
| Redis       | Driver and codec lifecycle, UUID serialization, Lua script fallback, leases, fencing, Pub/Sub, namespaces           | Eleven original cases and additional Redis client, key, renewal queue, and reconnect checks                                                                |
| Postgres    | HikariCP, jOOQ schema and type mappings, advisory locks, revisions, transactions, tenant filters                    | Nine original cases, session termination and subsequent mutation, verified advisory-lock waiting and revision progression                                  |
| Concurrency | KeyLock, InFlight, interruption, wait budgets, distributed lease contracts, backpressure                            | Five original cases and lock-entry and in-flight cleanup after bounded distributed churn                                                                   |
| Engine      | Tier selection, provider registration, copy and conversion, snapshots, indexes, cache coherence, rollback, recovery | Eight original Surefire cases, 44 original integration invocations, four additional functional cases, and the controlled benchmark and retention workloads |

## Added functional scenarios

| Test                                                                 | Invariant                                                                                                                                                                                                                                       |
|----------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `staleCallerCannotOverwriteConcurrentChangesToDifferentProperties`   | Two engines update the same entity through a shared stale caller object. Both committed fields, 24 revision increments, Redis and PostgreSQL index state, and caller isolation must agree.                                                      |
| `rejectedConsumerNeverExposesItsWorkingCopyToWarmPeerReads`          | A paused consumer modifies persistent and MEMORY fields, then throws. Warm peer reads observe the committed state during the pause, committed Redis and PostgreSQL state remains intact, and a later valid index update succeeds.               |
| `deleteFollowingAnInFlightUpdateRemovesTheCommittedEntityAndIndexes` | A second engine blocks on the advisory lock while the update consumer holds it. The committed update and subsequent deletion leave no entity or index owner, and the value can be reserved again.                                               |
| `repeatedConnectionInterruptionsAllowLaterIndexedMutations`          | Three exact-ID Redis client kills and three exact-PID PostgreSQL session terminations take place against dedicated containers. Each cycle checks reconnection, the previous authoritative count, a new mutation, and both tiers' index results. |

Existing checks cover duplicate saves, pre-commit PostgreSQL constraint failures, revision conflicts, lease expiry, stale reservation recovery, callback replay prevention, crashes after a PostgreSQL commit, missed invalidations, backend restarts, tenant isolation, and converter equality. The four new tests use targeted concurrency and failure sequences around those contracts. They add two concurrency scenarios and two rejection or recovery scenarios.

## Dedicated workloads

- Steady state uses ten virtual workers, 2,000 fixed entities, a 180-second target, and up to 9,000 calls per worker. The aggregate pacing target is approximately 500 calls per second. The authoritative row count and sum of committed increments are checked after the run.
- Churn uses 20 create/read/update/delete cycles of 100 entities, verifying entity and index state, Redis key counts, and transient coordination entries after each cycle.
- Lifecycle uses ten supported Engine and driver lifecycles and an observer connection to verify PostgreSQL sessions and Redis clients return to the same baseline. The shared Redis renewal executor is also sampled after a bounded drain period.

The 20 paired benchmark runs and these three workloads are reported separately from the automated regression count. See the verification report for actual results and any deviations.
