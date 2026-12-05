# Distributed warm-read comparison

The historical **48.8% drop did not reproduce**. At 1,000 workers, R4's measured median was **90,074.70 ops/s**, up **5.85%** from R3's 85,099.91 ops/s. The observed throughput ranges overlap at both worker counts. R4 added a repeatable allocation cost per read, with no repeatable throughput loss of the historical magnitude.

## Method and environment

R3 is `92fd3c8ef2c410570f6cc5dab98c8108364141c8`. Its checked-in results contain the 4,000-call, 29.276 ms peak at 136,632.09 ops/s and 12.0463 ms P99. R4 is `e717c6655f330a7ffee816ae45ed7398e8c292fb`. Its 4,000-call warm phase took 57.130 ms at 70,015.88 ops/s and 22.3831 ms P99. The R4 commit also archives the identical R3 CSV. Current baseline HEAD has the same Database production sources as R4.

The only production differences between R3 and R4 are `IndexRegistry` and `PropertyRegistry`. The test compiled the exact R3 versions of those classes into an isolated overlay ahead of otherwise identical baseline classes. Both revisions used the same PostgreSQL and Redis containers for all 20 recorded runs. Each JVM got a fresh namespace, two independent Engine instances with four pooled connections each, 2,000 original benchmark entities, warm-up, and JFR configuration. The dataset kept the original converter-backed `code` property. Readers were split by UUID parity as in the historical workload.

The harness seeded PostgreSQL, primed the two Holders, and discarded the two-second warm-up for each fresh JVM. It then started a five-second measured window or stopped at 750,000 calls, whichever came first, and drained in-flight calls. No measured run reached the cap. The experiment completed **4,764,721 measured calls in 100.10 seconds** with **zero errors**. A further **887,850 warm-up calls** are separately marked in the raw CSV. Seeding and priming sit outside both counts. Peak measured heap and non-heap were **181.65 MiB** and **79.89 MiB**.

The runs recorded one Redis HGET per measured call and zero active or waiting PostgreSQL connections. The reported PostgreSQL pool total of eight is allocated capacity. Metrics are sampled or process-wide as indicated in the raw data. [Raw CSV](../csv/benchmark-warm-reads-raw.csv), [environment](environment.txt).

## All measured runs in execution order

CPU is JVM process CPU time per completed call. Bytes/op is the delta of the JVM process allocation counter divided by completed calls.

| Order | Revision | Workers | Run | Ops/s | P99 ms | Bytes/op | CPU µs/op | GC ms | Errors |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | R3 | 1 | 1 | 2,300.14 | 0.797 | 3554.48 | 173.90 | 0 | 0 |
| 2 | R4 | 1 | 1 | 2,328.65 | 0.853 | 4231.03 | 207.99 | 0 | 0 |
| 3 | R3 | 1 | 2 | 2,161.37 | 0.959 | 3571.60 | 209.64 | 0 | 0 |
| 4 | R4 | 1 | 2 | 1,951.16 | 1.289 | 4238.03 | 254.65 | 0 | 0 |
| 5 | R3 | 1 | 3 | 2,162.30 | 0.996 | 3567.47 | 300.59 | 0 | 0 |
| 6 | R4 | 1 | 3 | 1,798.93 | 1.298 | 4178.25 | 328.31 | 0 | 0 |
| 7 | R3 | 1 | 4 | 1,708.92 | 1.795 | 3598.63 | 486.40 | 0 | 0 |
| 8 | R4 | 1 | 4 | 1,984.85 | 0.933 | 4241.56 | 297.54 | 0 | 0 |
| 9 | R3 | 1 | 5 | 1,887.55 | 1.098 | 3574.15 | 302.96 | 0 | 0 |
| 10 | R4 | 1 | 5 | 1,854.64 | 1.339 | 4253.36 | 365.61 | 0 | 0 |
| 11 | R3 | 1000 | 1 | 92,060.67 | 47.732 | 4085.51 | 23.22 | 44 | 0 |
| 12 | R4 | 1000 | 1 | 113,091.26 | 27.569 | 4560.76 | 21.53 | 43 | 0 |
| 13 | R3 | 1000 | 2 | 78,991.54 | 40.253 | 3733.78 | 28.55 | 29 | 0 |
| 14 | R4 | 1000 | 2 | 113,408.78 | 20.816 | 4503.56 | 24.21 | 47 | 0 |
| 15 | R3 | 1000 | 3 | 105,921.24 | 26.760 | 4346.01 | 23.97 | 43 | 0 |
| 16 | R4 | 1000 | 3 | 82,693.78 | 39.304 | 4965.29 | 25.17 | 39 | 0 |
| 17 | R3 | 1000 | 4 | 84,442.81 | 43.412 | 3923.30 | 29.06 | 36 | 0 |
| 18 | R4 | 1000 | 4 | 90,074.70 | 32.603 | 4904.82 | 25.12 | 45 | 0 |
| 19 | R3 | 1000 | 5 | 85,099.91 | 35.343 | 4213.66 | 28.58 | 45 | 0 |
| 20 | R4 | 1000 | 5 | 85,151.45 | 43.213 | 5101.17 | 27.40 | 45 | 0 |

## Throughput distributions

| Workers | Revision | Median | Mean | Min | Max | Sample SD | IQR | CV |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | R3 | 2,161.37 | 2,044.06 | 1,708.92 | 2,300.14 | 239.86 | 274.75 | 11.73% |
| 1 | R4 | 1,951.16 | 1,983.65 | 1,798.93 | 2,328.65 | 206.67 | 130.21 | 10.42% |
| 1,000 | R3 | 85,099.91 | 89,303.23 | 78,991.54 | 105,921.24 | 10,384.90 | 7,617.86 | 11.63% |
| 1,000 | R4 | 90,074.70 | 96,883.99 | 82,693.78 | 113,408.78 | 15,175.02 | 27,939.81 | 15.66% |

At one worker, the R4 median was **9.73% lower**, and the mean was **2.96% lower**. The paired percentages were **+1.24%, −9.73%, −16.80%, +16.15%, −1.74%**. The observed shared range was 1,798.93–2,300.14 ops/s. At 1,000 workers, R4's mean was **8.49% higher**. The paired percentages were **+22.84%, +43.57%, −21.93%, +6.67%, +0.06%**. The observed shared range was 82,693.78–105,921.24 ops/s. All pairs remain in the analysis. [Full statistics](../csv/benchmark-warm-reads-summary.csv), [paired differences](../csv/benchmark-round3-round4-comparison.csv).

## Allocation, CPU, contention, and I/O

Median JVM allocation per read rose from **3,572 to 4,238 bytes** at one worker and from **4,086 to 4,905 bytes** at 1,000 workers. Every R4 allocation estimate exceeded every corresponding R3 estimate at either worker count. One-worker median CPU cost was **300.59 vs 297.54 µs/op**, with zero measured GC in either revision. At 1,000 workers it was **28.55 vs 25.12 µs/op**, with median GC **43 vs 45 ms** and median P99 **40.25 vs 32.60 ms**. These CPU and latency figures do not show a repeatable R4 penalty across the individual pairs.

The distributed warm path compares the cached entity with the Redis result. R4 serializes both non-null converter-backed values when comparing separately decoded representations. The fixture's converter builds a prefixed String, so the new comparison does extra allocation on this path. In the 1,000-worker recordings, **947 R4 allocation samples** included `PropertyRegistry.matchesValue`. `CodeConverter.serialize` appeared in **1,372 R4 allocation samples** versus **492 R3 samples**. The property comparison change is a probable contributor to the allocation increase. The LOCAL binary-key change does not explain this dataset's warm reads, which use a String converter and no direct binary-key operation in the hot path. The evidence does not attribute the old throughput difference to the converter changes. [Warm ID path](../../../main/java/me/trae/foundation/database/engine/holder/EntityHolder.java#L132), [comparison implementation](../../../main/java/me/trae/foundation/database/engine/registry/PropertyRegistry.java#L328), [binary index encoding](../../../main/java/me/trae/foundation/database/engine/registry/IndexRegistry.java#L248).

At 1,000 workers, JFR recorded 25 vs 22 monitor-enter events above 5 ms, 4,669 vs 4,766 parks above 10 ms, and 64 vs 70 socket writes above 5 ms. There were zero vs one recorded socket reads above 5 ms. These counts include waiting across JVM threads and only events captured under the enabled thresholds. Lettuce's asynchronous I/O, park timing, and virtual-thread scheduling prevent a complete per-call wait attribution. The profiles show Redis read and decoding stacks in both revisions. [Event and stack summary](../csv/profiling/jfr-event-summary.csv).

The JVM counters capture whole-process activity, including Netty, instrumentation, and background threads. They do not identify exact per-virtual-thread costs. JFR allocation counts and weights are sampled. Both revisions carried the same instrumentation and recording thresholds. Profiling overhead was not isolated in a separate control run. Five measurements per cell establish an observed local range, with insufficient evidence to claim a small throughput improvement or regression beyond that range.
