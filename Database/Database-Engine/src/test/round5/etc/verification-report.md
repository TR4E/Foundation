# Foundation Database round-five verification

## A. Executive summary

**Tested technical assessment 100/100. Tested release gate passed.** All 86 original cases passed before any new tests were introduced. The final combined suite passed **90/90**, including all four added tests. There were zero failures, skips, or blocked cases. No new confirmed production defects were identified within the tested scope. The historical distributed warm-read slowdown did not reproduce.

| Measure                                |        Outcome |
|----------------------------------------|---------------:|
| Baseline original cases                |   86/86 passed |
| Final original cases                   |   86/86 passed |
| Final new cases                        |     4/4 passed |
| Final failed / skipped / blocked       |      0 / 0 / 0 |
| Confirmed new production defects       |              0 |
| Confirmed throughput regressions       |              0 |
| Recorded benchmark runs                |             20 |
| Measured benchmark operations / errors |  4,764,721 / 0 |
| Discarded warm-up operations / errors  |    887,850 / 0 |
| Measured benchmark duration            | 100.10 seconds |
| Campaign wall time to final regression |  27.33 minutes |

The wall time includes archive preparation, compilation, benchmark fixture setup, cooldowns, diagnostics, and the two regression passes. The added workload budget covered two concurrency scenarios, two rejection or recovery scenarios, and three dedicated retention workloads. Benchmark operations and churn iterations remain separate from the test count. [Test results](../csv/test-results.csv), [environment and budgets](environment.txt).

Docker Desktop was stopped initially and was started without restarting it or changing CPU and RAM limits. Before any valid recorded comparison, the harness needed corrections for Windows process exit reporting, source file discovery, PostgreSQL password forwarding, and a PowerShell switch variable collision. The summary parser and JFR scrub output suffix needed separate fixes after collection. Those were test tooling issues. They did not fail an original or new test or invalidate any recorded run. The profiling artifacts were scrubbed of startup environment and system-property metadata before retention. [Artifact audit](audit.txt).

## B. Module assessment

| Module               | Original tests | New tests | Final passed | Failed | Verified score |
|----------------------|---------------:|----------:|-------------:|-------:|---------------:|
| Database-API         |              4 |         0 |            4 |      0 |          10/10 |
| Database-Local       |              5 |         0 |            5 |      0 |          10/10 |
| Database-Redis       |             11 |         0 |           11 |      0 |          10/10 |
| Database-Postgres    |              9 |         0 |            9 |      0 |          10/10 |
| Database-Concurrency |              5 |         0 |            5 |      0 |          10/10 |
| Database-Engine      |             52 |         4 |           56 |      0 |          10/10 |
| **Total**            |         **86** |     **4** |       **90** |  **0** |      **10/10** |

The final count is 42 Maven Surefire cases and 48 cross-module integration cases. Engine's total includes eight Surefire cases. No module had a deduction under the verified rubric. [Baseline Surefire](../csv/baseline-surefire.csv), [baseline integration](baseline-integration.txt), [final Surefire](../csv/final-surefire.csv), [final integration](final-integration.txt).

## C. Technical quality assessment

| Category                             | Evidence                                                                                              | Verified score |
|--------------------------------------|-------------------------------------------------------------------------------------------------------|---------------:|
| Functional correctness               | Original tier matrix, CRUD, properties, lifecycle and registration pass                               |        100/100 |
| Data integrity                       | Durable row counts, exact increments, revision progression, rejected working-copy isolation           |        100/100 |
| Thread safety                        | Original concurrency suite, per-key cleanup, and mixed-property mutations pass                        |        100/100 |
| Distributed concurrency              | Cross-instance exclusion, revision-conflict handling, and update/delete contention pass               |        100/100 |
| Cache consistency                    | Original missed invalidation and cross-instance checks pass, with added warm-reader visibility checks |        100/100 |
| Index correctness                    | Contention, rollback, converter equality, deleted ownership reuse, and cycle cleanup pass             |        100/100 |
| Tenant isolation                     | Original shared and isolated namespace and persistence checks pass                                    |        100/100 |
| Serialization and ValueConverters    | Original native UUID, binary equality, null transition, and converter tests pass                      |        100/100 |
| Fault tolerance                      | Original restart, lease, and pool tests pass, with added repeated connection replacement              |        100/100 |
| Crash recovery                       | Original post-commit crash and stale reservation regression cases pass                                |        100/100 |
| Resource management                  | Original cleanup tests and new bounded retention and lifecycle checks pass                            |        100/100 |
| **Overall verified technical score** | **Equal-weight mean of the eleven verified categories**                                               |    **100/100** |
| Tested release gate                  | Separate assessment of verified release criteria                                                      |     **Passed** |

The previous methodology scores checks within the tested scope. Performance measurements and unverified production-scale capabilities carry no points in this rubric.

## D. Performance assessment

The historical 1,000-worker difference was −48.8% across two approximately 4,000-operation bursts. The archived round-four results also independently reconcile to 580,000 operations, 48 phases, zero errors, a 164.38 MiB sampled heap peak, and an 85.58 MiB non-heap peak. [Historical R3](../../round3/csv/benchmark-results-round3.csv), [historical R4](../../round4/csv/benchmark-results.csv), [historical mutations](../../round4/csv/benchmark-mutations.csv).

| Workers | R3 median ops/s | R4 median ops/s | Difference | R3 / R4 median P99 |
|--------:|----------------:|----------------:|-----------:|-------------------:|
|       1 |        2,161.37 |        1,951.16 |     −9.73% |   0.996 / 1.289 ms |
|   1,000 |       85,099.91 |       90,074.70 |     +5.85% | 40.253 / 32.603 ms |

The ranges overlapped at both worker counts. R4 allocated more bytes per completed read in every paired run. The converter comparison path is a probable contributor to that allocation increase. The comparison does not support it as the cause of the historical throughput difference. There was one Redis HGET per measured call and zero active PostgreSQL connections during measured warm reads. The [benchmark analysis](benchmark-analysis.md) has all 20 individual rows in their actual execution order, paired differences, means, standard deviations, IQRs, CVs, allocation and CPU metrics, GC and contention observations, and instrumentation limits.

## E. Memory and resource assessment

The steady workload ran approximately 180 seconds with 2,000 active entities and ten virtual workers. It completed **88,413 reads and 1,401 updates**, below the 90,000-call cap. PostgreSQL independently returned 2,000 rows and 1,401 total committed increments. The workload included three natural collections totaling 3 ms. The process-wide allocated-byte counter advanced by approximately 562 MiB during the active window, or 3.12 MiB/s.

| Measurement                                  |            Observed |
|----------------------------------------------|--------------------:|
| Initial steady retained heap after forced GC |          16.045 MiB |
| Peak sampled steady heap                     |          166.30 MiB |
| Steady heap immediately before cleanup GC    |          141.79 MiB |
| Steady retained heap after cleanup GC        |          16.221 MiB |
| Peak sampled steady non-heap                 |           79.28 MiB |
| Committed heap at all steady samples         |             256 MiB |
| Peak sampled PostgreSQL active and waiting   | 2 active, 0 waiting |
| Steady Redis clients                         |                   4 |

Forced GC was limited to separate initial and cleanup checkpoints. Committed heap and transient usage were recorded separately from retained heap. Steady reader cache cardinality was 2,000 initially and 1,970 at the final sample, with 1,970 unique keys and one group key. The final state also includes any legitimate writer cache contents and runtime warm-up.

Twenty create/read/update/delete cycles of 100 entities covered 8,000 primary calls plus verification reads. Entity stores in all three tiers and LOCAL unique and group index maps returned to zero after every cycle. Redis key count returned to its dedicated database baseline each time. LOCAL lock and in-flight entries were zero after cleanup. Equivalent post-GC checkpoints at cycles 0, 5, 10, 15, and 20 retained **15.723, 16.048, 16.071, 16.078, and 16.081 MiB**. The early increase flattened in the last three checkpoints. Churn peak sampled heap and non-heap were 149.72 MiB and 77.98 MiB.

Each of ten Engine and driver shutdowns returned to **one observer Redis client and four observer PostgreSQL sessions**. The platform-thread count returned to 23 immediately after each shutdown and to 21 after the final drain. The four shared Redis renewal threads remained intentionally available inside the JVM. Up to 2,000 scheduled renewal entries were observed after priming. The provider cancels tasks on lease exit, and the executor's delayed queue retains canceled entries temporarily. The queue reached zero about 20.1 seconds after the final shutdown, after which the JVM exited. No resource leak was confirmed in this workload. [Memory samples](../csv/memory-retention.csv), [lifecycle samples](../csv/lifecycle-retention.csv), [renewal cleanup source](../../../../../Database-Redis/src/main/java/me/trae/foundation/database/redis/storage/RedisStorageProvider.java#L115).

The benchmark's peak sampled heap and non-heap were 181.65 MiB and 79.89 MiB. Across the monitored benchmark and retention subprocesses, the maximum sampled process working set was 410.5 MiB. Available host memory bottomed at 39.77 GiB in those samples. Docker CPU peaked at 13.69% for PostgreSQL and 48.03% for Redis, as reported by Docker. Peak sampled container memory was approximately 54 MiB for PostgreSQL and 5.2 MiB for Redis. The host briefly reached 100% during short burst windows. No resource stop condition ended a completed workload. There was at most one active benchmark JVM. Process-root IDs and sampled resource readings are in the CSV. This is a sampled per-process view rather than continuous process-tree or whole-host memory accounting. [Resource samples](../csv/resource-usage.csv).

The evidence establishes bounded cleanup over a roughly three-minute steady state, twenty churn cycles, and ten driver lifecycles. Multi-day retention and leak detection under sustained production load remain unverified.

## F. Reliability assessment

- Mixed-property updates through two Engines preserved the stale caller instance, both committed fields, and the expected revision of 25 after 24 successful updates. Redis and PostgreSQL indexes matched the final state. [Mixed-property test](../RoundFiveIntegrityTest.java#L32).
- A paused consumer changed both persistent and MEMORY properties, then threw. A warm peer observed only the previously committed state, and a subsequent valid mutation reused the rejected value. [Consumer isolation test](../RoundFiveIntegrityTest.java#L88).
- A delete contended for the writer's PostgreSQL advisory lock. The update completed first, the delete removed entity and index state, and a replacement entity acquired the released unique value. [Update/delete test](../RoundFiveIntegrityTest.java#L158).
- Three cycles interrupted the precise test Redis client and PostgreSQL session, then verified a later mutation and both authoritative and Redis index state. These added cases did not restart either backend. [Repeated interruption test](../RoundFiveIntegrityTest.java#L220).

The existing recovery cases still cover PostgreSQL commit before interrupted Redis reconciliation, expired leases, stale reservations, and preservation of single consumer execution. Those cases establish recovery for their injected failure boundaries. PostgreSQL and Redis commit independently. [Test scope and invariants](test-coverage-summary.md).

## G. Confirmed defects

No new confirmed production defects were identified within the tested scope. No production sources changed. [Defect assessment](confirmed-defects.md).

## H. Testing progression

| Round | Passed |  Total | Failed | Pass rate |
|------:|-------:|-------:|-------:|----------:|
|     1 |     41 |     61 |     20 |    67.21% |
|     2 |     71 |     75 |      4 |    94.67% |
|     3 |     81 |     83 |      2 |    97.59% |
|     4 |     86 |     86 |      0 |      100% |
| **5** | **90** | **90** |  **0** |  **100%** |

Rounds one through four use the recorded historical counts. Round five independently reran the original suite once at baseline and once within the final combined verification. The verified technical score remains 100/100 from round four under the same eleven-category rubric.

## I. Framework quality ratings

| Area                                                                          | Assessment                                                                                                               |
|-------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------|
| Overall engineering quality                                                   | 100/100 within the verified technical rubric                                                                             |
| Architecture                                                                  | Reviewed and verified at the exercised boundaries between providers, Engine, and typed API                               |
| Functional correctness and developer API                                      | Verified for the existing contracts, including ordinary creation, typed update consumers, lookups, and callback handling |
| Thread and distributed concurrency                                            | Verified in the bounded original and new concurrent scenarios                                                            |
| Distributed reliability and data integrity                                    | Verified for the specific restart, disconnect, crash, ordering, and consistency scenarios                                |
| Resource efficiency and memory retention                                      | Bounded cleanup observed within the documented duration. R4 allocates more per warm read than R3 under this benchmark    |
| Local benchmark performance                                                   | Measured with reproducible runs on the stated Windows and Docker Desktop configuration                                   |
| Tested production readiness                                                   | Release gate passed. Ready for application-level integration and the next dedicated verification campaign                |
| Absolute scalability, global deployment, and sustained production reliability | **NOT VERIFIED** by this local campaign                                                                                  |

## J. Future dedicated verification

The OVH campaign can use the same Java fixtures and comparable run order on native Linux. Longer soak workloads, larger datasets and pool configurations, independent JVMs and machines, real network latency, and production-like monitoring remain appropriate there. The local figures provide a baseline for comparison. They do not establish dedicated-server capacity. [Reproduction commands](reproduction.md).

## Git and resource safety

Initial and final HEAD was `343183b5aa4101470bb851f816f9266d848d628d`. Every persistent change is inside this round-five test directory. The original worktree, deployed settings, Maven files, docs, source, original tests, historical CSVs, and original Maven reports remained intact. The historical versions used archive snapshots and an isolated classpath overlay. Test-owned snapshots, containers, and subprocesses were removed or exited. The Docker Desktop service remained running after being started for the campaign. [Safety audit](audit.txt).
