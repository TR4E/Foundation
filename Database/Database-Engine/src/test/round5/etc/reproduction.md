# Reproduce the round-five campaign

Use the shared Round Five profile for current verification. The invocation below records the original reproduction and its directory layout. Its [historical runner sources](historical-runners) are retained alongside the captured evidence. [Current Windows and Ubuntu commands](../../../../../TEST.md#reproducing-tests).

Run from the Foundation repository root with JDK 25, Maven dependencies cached, and the two Docker images already available. The runner binds disposable containers to loopback ports 25432 and 26379. Use a fresh evidence directory inside Database-Engine's `src/test/` containing the round-five Java and PowerShell sources to keep these captures intact. Run each phase to completion before launching the next.

```powershell
$round = 'Database/Database-Engine/src/test/round5-reproduction'
$jdk = 'C:\Program Files\Java\jdk-25.0.5.0.3'
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Initialize-RoundFive.ps1"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Run-Regression.ps1" -Phase Baseline -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Invoke-Workloads.ps1" -Phase Compare -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Invoke-Workloads.ps1" -Phase Retention -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Run-Regression.ps1" -Phase Final -JavaHome $jdk
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Summarize-RoundFive.ps1"
& "$jdk/bin/java.exe" -Xmx256m "$round/SummarizeRoundFiveJfr.java" "$round/profiling" | Set-Content -Encoding ascii "$round/profiling/jfr-event-summary.csv"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$round/Initialize-RoundFive.ps1" -Cleanup
```

The initializer archives the committed baseline and R3 source into campaign-owned temporary directories without changing the active worktree. The two round-specific registries compile into a classpath overlay for R3. The baseline Maven classes, dependency set, JDK, harness, test entity definitions, and Docker backend pair otherwise stay the same. Revalidate the source diff before reusing the overlay with a different revision.

The Windows host wrapper can be replaced for a native Linux campaign. The Java workload and JFR summarizer use standard JDK APIs plus the Foundation test classpath. Supply the `FOUNDATION_TEST_*` variables used by the existing test environment and the same disposable service versions and settings. Keep the original durations, cap, virtual-worker counts, fresh per-run namespace, parity-based two-reader query distribution, and interleaved order when using this data as a reference.

The benchmark records a two-second or 100,000-call discarded warm-up in every fresh JVM, then records a five-second or 750,000-call measured window and drains calls already in flight. There is one capped, profiled measurement per JVM. The host wrapper enforces separate process and campaign deadlines and polls resource use. The raw CSV retains warm-up and measured rows, while the statistics use measured rows only.

The JFR summarizer counts events and stack matches. Its allocation weights are sampling weights. Event durations can overlap across threads, so their sum measures accumulated event duration across samples and cannot be subtracted from whole-run wall time.

The retained recordings exclude JFR startup environment and system-property events. The harness disables those event types before recording on a fresh reproduction.
