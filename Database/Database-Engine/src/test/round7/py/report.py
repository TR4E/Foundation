import csv
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "py"))
from campaign_runtime import baseline_passed, junit_passed, phases_passed


def log(name):
    path = root / name
    if not path.exists():
        return ""
    data = path.read_bytes()
    return data.decode("utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8", errors="replace").replace("\r\n", "\n")


def export(name, header, rows):
    with (root / name).open("w", newline="", encoding="utf-8") as stream:
        writer = csv.writer(stream)
        writer.writerow(header)
        writer.writerows(rows)


def test_totals(text):
    return {state: int(match[-1]) if (match := re.findall(r"\[\s*(\d+)\s+tests?\s+" + state + r"\s*\]", text)) else None
            for state in ("found", "successful", "failed", "skipped", "aborted")}


def passed(test, expected=1):
    outcomes = cases.get(test, [])
    return len(outcomes) == expected and set(outcomes) == {"SUCCESSFUL"}


root = Path(sys.argv[1])
soak_target = int(sys.argv[2]) if len(sys.argv) > 2 else None
integration = log("numerical-integrity.log")
totals = test_totals(integration)
cases = {}
for method, result in re.findall(r"^numerical_case,([^,]+),([A-Z]+)$", integration, re.MULTILINE):
    cases.setdefault(method, []).append(result)
export("numerical-test-results.csv", ("case", "outcome"),
       [(method, result) for method, results in cases.items() for result in results])

benchmarks, persistence, lifecycle, simulations = [], [], [], []
benchmark_header, persistence_header, lifecycle_header, simulation_header = [], [], [], []
outages, retention, reconciliation, churn = [], [], [], []
outage_header, retention_header, churn_header = [], [], []
for phase in sorted(root.glob("numerical-*.log")):
    for row in csv.reader(log(phase.name).splitlines()):
        if not row:
            continue
        if row[0] == "phase" and len(row) == 25:
            benchmark_header = ["sample", *row]
        elif row[0] in ("submission", "drains") and len(row) == 25:
            benchmarks.append([phase.stem, *row])
        elif row[0] == "persistence_header":
            aliases = {
                "pending_entities": "pending_entities_before_final_drain",
                "committed_calls": "verified_calls",
                "committed_net_delta": "verified_net_delta",
                "persisted_calls_sec": "verified_calls_sec",
                "first_submission_to_drain_ms": "first_submission_to_final_drain_ms",
            }
            persistence_header = ["sample", *(aliases.get(name, name) for name in row[1:])]
        elif row[0] == "persistence":
            persistence.append([phase.stem, *row[1:]])
        elif row[0] == "simulation":
            simulation_header = ["sample", *row]
        elif row[0] in ("website", "minecraft"):
            simulations.append([phase.stem, *row])
        elif row[0] == "cycles":
            lifecycle_header = row
        elif phase.stem == "numerical-lifecycle" and len(row) == 10 and row[0].isdigit():
            lifecycle.append(row)
        elif row[0] == "churn_header":
            churn_header = row[1:]
        elif row[0] == "churn":
            churn.append(row[1:])
        elif phase.stem == "numerical-outages" and row[0] == "backend":
            outage_header = row
        elif phase.stem == "numerical-outages" and row[0] in ("redis", "postgres"):
            outages.append(row)
        elif phase.stem == "numerical-soak" and row[0] == "phase":
            retention_header = row
        elif phase.stem == "numerical-soak" and row[0] in ("initial-gc", "measured", "final-gc"):
            retention.append(row)
        elif row[0] in ("mismatch", "oracle_summary", "soak_reconciled"):
            reconciliation.append([phase.stem, *row])

export("numerical-benchmark-results.csv", benchmark_header, benchmarks)
export("numerical-persistence.csv", persistence_header, persistence)
export("numerical-lifecycle.csv", lifecycle_header, lifecycle)
export("numerical-simulations.csv", simulation_header, simulations)
export("numerical-outages.csv", outage_header, outages)
export("numerical-soak.csv", retention_header, retention)
export("numerical-churn.csv", churn_header, churn)
export("numerical-oracle.csv", ("sample", "row_type", "field_1", "field_2", "field_3", "field_4", "field_5"), reconciliation)

regression = test_totals(log("engine-tests.log"))
previous = test_totals(log("numerical-previous-tests.log"))
phases = {row["phase"]: row["exit_code"] for row in csv.DictReader(log("phases.csv").splitlines())}
baseline = baseline_passed(root, phases) and junit_passed(root / "numerical-previous-tests.log", 5)
checks = [
    ("Original regression", baseline, bool(log("reactor-cases.csv")) and regression["found"] is not None),
    ("Tier, tenant and numeric matrix", passed("numericalMutationsMatchAuthoritativeState", 22), "numericalMutationsMatchAuthoritativeState" in cases),
    ("Bounds and missing state", all(passed(n) for n in ("boundsAndNonFiniteValuesFailOnceWithoutPersisting", "nullMissingAndDeletedCountersRemainUnchanged", "unsupportedNumberIsRejectedAndMemoryRemainsOutsidePostgres", "coalescedRoundingAndCancellationPreserveAuthoritativeRevisionAndDeltas")), "boundsAndNonFiniteValuesFailOnceWithoutPersisting" in cases),
    ("Immediate property eligibility", passed("immediateRejectsUnregisteredDescriptorEvenIfItAliasesARegisteredField"), "immediateRejectsUnregisteredDescriptorEvenIfItAliasesARegisteredField" in cases),
    ("Concurrent mutation accounting", all(passed(n) for n in ("immediateBufferedAndOrdinaryUpdatesPreserveExactCountsAcrossEngines", "isolatedTenantsWithSameIdKeepIndependentAbsoluteAndBufferedValues", "drainMustPreserveBothGenerationsOfAKeyReinsertedDuringTraversal", "deletionRacingWithAFlushDoesNotResurrectTheEntity")), "immediateBufferedAndOrdinaryUpdatesPreserveExactCountsAcrossEngines" in cases),
    ("Independent processes and abrupt termination", passed("helperJvmCommitsWhileHaltedJvmLosesOnlyPendingInMemoryWork"), "helperJvmCommitsWhileHaltedJvmLosesOnlyPendingInMemoryWork" in cases),
    ("Manual committed and uncommitted resolution", all(passed(n) for n in ("preCommitRejectionRetainsDeltaAndDoesNotBlockAnotherEntityOrHolder", "postCommitPublishFailureCanBeDiscardedWithoutReplayingCommittedDelta", "failedRedisReconciliationAfterCommitDoesNotRequireReplayingTheDelta", "convertedUniqueConflictLeavesOwnerAndReplaysOnlyAfterExplicitResolution", "overflowDuringFailureResolutionKeepsBothRetainedAndPendingDeltas")), "postCommitPublishFailureCanBeDiscardedWithoutReplayingCommittedDelta" in cases),
    ("Backend interruption, lock and revision protection", all(passed(n) for n in ("killedConnectionRecoversAndFlushesOnlyOnce", "expiredLeaseAndRevisionConflictRetainOnlyUncommittedDeltas")) and len(re.findall(r"^(redis|postgres),true,[^\n]+,passed$", log("numerical-outages.log"), re.MULTILINE)) == 2, "expiredLeaseAndRevisionConflictRetainOnlyUncommittedDeltas" in cases),
    ("Scheduler, direct registration and cleanup", passed("directAndRegisteredHoldersFlushWithoutDiAndSchedulerSurvivesRuntimeFailure") and any(row[1] == "final" and int(row[0]) >= 100 for row in lifecycle) and len(churn) == 20, bool(lifecycle)),
    ("Shutdown admission", passed("shutdownFlushesAndSubsequentSubmissionsAreRejected"), "shutdownFlushesAndSubsequentSubmissionsAreRejected" in cases),
]
score = 10 * sum(ok for _, ok, _ in checks)
export("numerical-scores.csv", ("criterion", "points", "available", "status"),
       [(name, 10 if ok else 0, 10, "passed" if ok else "failed" if attempted else "unverified")
        for name, ok, attempted in checks])

reported = sum(int(row[1]) for row in persistence)
verified = sum(int(row[4]) for row in persistence)
plan = list(csv.DictReader(log("numerical-plan.csv").splitlines()))
failed_phase = any(re.fullmatch(r"exit-[1-9][0-9]*", row.get("status", "")) for row in plan)
scheduled = {row["phase"] for row in plan if row.get("status") == "exit-0"}
measured = {row[0].removeprefix("numerical-") for row in persistence + simulations}
if log("numerical-admission-lock.csv") and log("numerical-admission-lock-summary.csv"):
    measured.add("admission-lock")
missing_results = not scheduled or not scheduled <= measured
soak = [row for row in reconciliation if row[1] == "soak_reconciled"]
soak_failed = any(int(row[4]) != 0 or int(row[5]) != int(row[6]) for row in soak)
soak_verified = (len(soak) == 1 and not soak_failed and phases.get("numerical-soak") == "0"
                 and (soak_target is None or (float(soak[0][2]) >= soak_target and int(soak[0][3]) == soak_target * 200))
                 and int(soak[0][3]) > 0
                 and [row[3] for row in retention if row[0] == "initial-gc"] == ["0"]
                 and [row[3] for row in retention if row[0] == "final-gc"] == [soak[0][3]])
volume = next((row[-1] for row in persistence if row[0] == "numerical-volume-100000000"), "unverified")
failed = any(not ok and attempted for _, ok, attempted in checks) or (persistence and reported != verified) or failed_phase or soak_failed or not phases_passed(phases)
gate = "FAILED" if failed else (
    "PASSED WITHIN TESTED SCOPE" if score == 100 and persistence and reported == verified and soak_verified and not missing_results else "UNVERIFIED")
export("numerical-verification-gate.csv", ("status",), [("PASS" if gate == "PASSED WITHIN TESTED SCOPE" else gate,)])
report = (
    "# Round Seven numerical mutation verification\n\n"
    f"- Release gate: {gate}\n"
    f"- Numerical correctness assessment: {'INCOMPLETE' if score == 100 and gate != 'PASSED WITHIN TESTED SCOPE' else f'{score}/100'} under the ten equally weighted checks\n"
    f"- Additional automated tests: {totals}\n"
    f"- Original integration tests: {regression}. Round Six follow-up: {previous}.\n"
    f"- Benchmark API submissions returned successfully: {reported:,}\n"
    f"- Benchmark calls reconciled with authoritative state: {verified:,}\n"
    f"- 100-million-call workload: {volume}\n"
    f"- Steady-state soak: {'reconciled' if soak_verified else 'failed' if soak_failed else 'unverified'}\n"
    "- Throughput, operation ceilings and workload scale are reported separately from correctness.\n"
    "- Buffered submissions are in memory until a flush persists them. Confirm ambiguous commits before resolving.\n"
    "- Read numerical-plan.csv for capped and interrupted phases, and phase logs for unresolved outcomes.\n"
)
(root / "numerical-verification-report.md").write_text(report, encoding="utf-8")
defect_checks = (
    ("drainMustPreserveBothGenerationsOfAKeyReinsertedDuringTraversal",
     "Critical | MutationBuffer.drain | A reinserted key can overwrite a detached generation and silently lose a delta."),
    ("immediateRejectsUnregisteredDescriptorEvenIfItAliasesARegisteredField",
     "High | EntityHolder.increment/decrement | The immediate path can accept an unregistered accessor."),
    ("shutdownFlushesAndSubsequentSubmissionsAreRejected",
     "High / Medium | EntityHolder incrementBuffered/decrementBuffered and DatabaseEngine.registerHolder | Closed-state admission remains open."),
)
(root / "numerical-defects.txt").write_text("\n".join(
    message for test, message in defect_checks if "FAILED" in cases.get(test, [])) + "\n",
    encoding="utf-8")
with (root / "summary.txt").open("a", encoding="utf-8") as stream:
    stream.write("\n" + report)
with (root / "chatgpt-evidence.txt").open("a", encoding="utf-8") as stream:
    stream.write("\n" + report)
    for filename in ("numerical-scores.csv", "numerical-test-results.csv", "numerical-benchmark-results.csv",
                     "numerical-persistence.csv", "numerical-lifecycle.csv", "numerical-simulations.csv", "numerical-plan.csv",
                     "numerical-outages.csv", "numerical-soak.csv", "numerical-churn.csv", "numerical-oracle.csv", "numerical-defects.txt",
                     "numerical-source-fingerprints.csv",
                     "numerical-admission-lock.csv", "numerical-admission-lock-summary.csv"):
        stream.write(f"\n--- {filename} ---\n")
        stream.write(log(filename))

sys.exit(0 if gate == "PASSED WITHIN TESTED SCOPE" else 1)
