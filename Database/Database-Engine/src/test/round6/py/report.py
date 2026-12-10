import csv
import io
import math
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "py"))
from campaign_runtime import baseline_passed, benchmark_passed, case_roster, phases_passed, round_six_sample, test_cases_passed
from campaign_workloads import ROUND_SIX_ADVANCED, ROUND_SIX_HISTORICAL

root = Path(sys.argv[1])
mode = sys.argv[2]
soak_target = int(sys.argv[3])
bounded = "--verify-execution" in sys.argv[4:]


def read(path):
    return path.read_text(encoding="utf-8-sig", errors="replace") if path.is_file() else ""


def rows(path):
    return list(csv.DictReader(io.StringIO(read(path))))


def write(name, fields, entries):
    with (root / name).open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(entries)


def extract(log, header):
    lines = read(log).splitlines()
    for index, line in enumerate(lines):
        if line.startswith(header):
            fields = line.split(",")
            data = [dict(zip(fields, row)) for row in csv.reader(lines[index+1:]) if len(row) == len(fields)]
            return fields, data
    return (), []


def junit(filename, key):
    values = re.findall(r"\[\s*(\d+)\s+tests?\s+" + key + r"\s*\]", read(root / filename))
    return int(values[-1]) if values else None


def status(ok, ran):
    return "PASS" if ok else "FAIL" if ran else "UNVERIFIED"


phase_rows = rows(root / "phases.csv")
phases = {r["phase"]: int(r["exit_code"]) for r in phase_rows}
plan = rows(root / "round6-plan.csv")
plan_fields = ("phase", "workload", "tier", "entities", "workers", "jvms", "gc", "budget", "target_seconds")
completed_plan = {row["phase"]: row for row in plan if row["status"] == "exit-0"}
valid_samples = {name for name, row in completed_plan.items() if phases.get("r6-" + name) == 0
                 and round_six_sample(root, tuple(row[field] for field in plan_fields), name in ("soak", "soak-smoke"))[0]}
results = []
measure_fields = ()
memory = []
memory_fields = ()
for log in sorted((root / "samples").glob("*/jvm-*.log")):
    fields, data = extract(log, "workload,tiers,dataset,workers,")
    if fields:
        measure_fields = tuple(dict.fromkeys((*measure_fields, *fields)))
    for row in data:
        if row.get("workload") in {"read", "hot", "mixed", "cold", "missing", "unique", "group", "indexed", "count"}:
            results.append({"phase": log.parent.name, **row})
for memory_log in sorted((root / "samples").glob("*/jvm-*-memory.csv")):
    for row in rows(memory_log):
        memory_fields = tuple(dict.fromkeys((*memory_fields, *row)))
        memory.append({"phase": memory_log.parent.name, "jvm": memory_log.stem, **row})
write("memory-retention.csv", ("phase", "jvm", *memory_fields), memory)
write("benchmark-results.csv", ("phase", *measure_fields), results)
write("soak-results.csv", ("phase", *measure_fields), [row for row in results if row["phase"] == "soak"])
per_phase = defaultdict(list)
for result in results:
    per_phase[result["phase"]].append(result)
for row in plan:
    measured = per_phase[row["phase"]]
    row["measured_jvms"] = len(measured)
    if measured:
        for metric in ("attempted", "successful", "failed"):
            row[metric] = sum(int(r[metric]) for r in measured)
        row["max_shard_p99_ms"] = max(float(r["p99_ms"]) for r in measured)
        row["stop_reasons"] = "+".join(sorted({r["stop_reason"] for r in measured}))
write("scalability-results.csv", ("phase", "workload", "tier", "entities", "workers", "jvms", "gc", "budget", "target_seconds", "status", "measured_jvms", "attempted", "successful", "failed", "max_shard_p99_ms", "stop_reasons"), plan)
fault_fields, faults = extract(root / "round6-faults.log", "timestamp,cycle,backend,")
write("fault-recovery-results.csv", fault_fields or ("timestamp", "cycle", "backend", "outcome"), faults)
network_fields, network = extract(root / "round6-network.log", "timestamp,backend,delay_ms,")
write("network-fault-results.csv", network_fields or ("timestamp", "backend", "outcome"), network)
lifecycle_fields, lifecycle = extract(root / "round6-lifecycle.log", "timestamp,cycle,checkpoint,")
write("lifecycle-retention.csv", lifecycle_fields or ("timestamp", "cycle", "checkpoint"), lifecycle)
profile_fields, profiling = extract(root / "round6-jfr-summary.log", "recording,event,stack_filter,")
write("jfr-event-summary.csv", profile_fields or ("recording", "event", "stack_filter"), profiling)

grouped = defaultdict(list)
planned = {row["phase"]: row for row in plan if row["status"] == "scheduled"}
for row in results:
    phase = row["phase"]
    if phase.startswith("workers-") and phases.get("r6-" + phase) == 0 and int(row["failed"]) == 0:
        grouped[row["workers"]].append(float(row["ops_sec"]))
distributions = []
for workers, values in sorted(grouped.items(), key=lambda item: int(item[0])):
    mean = statistics.mean(values)
    sd = statistics.stdev(values) if len(values) > 1 else None
    # Only triplicate groups use an approximate conventional t interval, under its independence assumptions.
    margin = 4.302653 * sd / math.sqrt(3) if len(values) == 3 else None
    distributions.append(dict(workers=workers, runs=len(values), min=min(values), median=statistics.median(values), max=max(values), sample_sd=sd, mean=mean, approximate_mean_ci95_lower=mean-margin if margin is not None else None, approximate_mean_ci95_upper=mean+margin if margin is not None else None))
write("benchmark-comparison.csv", ("workers", "runs", "min", "median", "max", "sample_sd", "mean", "approximate_mean_ci95_lower", "approximate_mean_ci95_upper"), distributions)
historical = {}
current = []
for window, filename in (("results", "reads"), ("mutations", "mutations")):
    for row in rows(root / f"windows-round4-benchmark-{window}.csv"):
        historical[row["phase"], row["workers"], row["attempts"]] = row
    current.extend(rows(root / f"benchmark-{filename}.csv"))
legacy_comparison = []
for row in current:
    old = historical.get((row["phase"], row["workers"], row["attempts"]))
    if old is None:
        continue
    earlier = float(old["successful_ops_per_second"])
    later = float(row["successful_ops_per_second"])
    legacy_comparison.append(dict(phase=row["phase"], workers=row["workers"], attempts=row["attempts"], windows_r4_ops_sec=earlier, target_ops_sec=later, percent_delta=100*(later-earlier)/earlier if earlier > 0 else None, windows_errors=old["errors"], target_errors=row["errors"], interpretation="different host and quotas"))
write("historical-matrix-comparison.csv", ("phase", "workers", "attempts", "windows_r4_ops_sec", "target_ops_sec", "percent_delta", "windows_errors", "target_errors", "interpretation"), legacy_comparison)

original_ok = baseline_passed(root, phases)
new_found = junit("round6-integrity.log", "found")
new_passed = junit("round6-integrity.log", "successful")
integrity_ok = phases.get("round6-integrity") == 0 and test_cases_passed(root / "round6-integrity.log", case_roster("round6"))
fault_ok = phases.get("round6-faults") == phases.get("round6-network") == 0 and len(faults) >= 2 and all(r["outcome"] == "passed" and r["unavailable_verified"] == "true" for r in faults) and len(network) == 1 and network[0]["outcome"] == "passed"
life_ok = phases.get("round6-lifecycle") == 0 and bool(lifecycle) and lifecycle[-1]["checkpoint"] == "final-gc" and all(r["renewal_queue"] == "0" for r in lifecycle)
soaks = [r for r in results if r["phase"] == "soak"]
soak_phase = phases.get("r6-soak")
soak_plan = next((row["status"] for row in reversed(plan) if row["phase"] == "soak"), "not scheduled")
if soak_phase is None and soak_plan == "scheduled" and phases.get("campaign") in (124, 125):
    soak_phase = phases["campaign"]
checkpoints = {row["checkpoint"]: row for row in memory if row["phase"] == "soak" and row.get("checkpoint") in {"initial-gc", "final-gc"}}
soak_spec = completed_plan.get("soak", {})
if any(int(row["failed"]) for row in soaks) or soak_phase not in (None, 0, 124, 125):
    soak_status, soak_reason = "FAIL", "workload or reconciliation failed"
elif soak_phase in (124, 125):
    soak_status, soak_reason = "INCOMPLETE", "timed out" if soak_phase == 124 else "resource safeguard stopped the phase"
elif soak_phase is None:
    soak_status, soak_reason = ("UNVERIFIED" if mode == "round6" else "INCOMPLETE"), soak_plan
elif len(soaks) != 1 or "soak" not in valid_samples or len(checkpoints) != 2:
    soak_status, soak_reason = "INCOMPLETE", "missing measurement, reconciliation, or GC checkpoints"
elif (soak_spec.get("workload"), soak_spec.get("tier"), soak_spec.get("jvms")) != ("mixed", "distributed", "1"):
    soak_status, soak_reason = "FAIL", "unexpected soak workload, tier or shard count"
elif (soaks[0]["stop_reason"] != "duration" or float(soaks[0]["seconds"]) < soak_target
      or int(soak_spec["target_seconds"]) != soak_target):
    soak_status, soak_reason = "INCOMPLETE", "required duration and successful workload were not demonstrated"
else:
    soak_status, soak_reason = "PASS", "duration, authoritative reconciliation, and GC checkpoints verified"
soak_ok = soak_status == "PASS"
write("round6-bounded-soak-status.csv" if bounded else "round6-soak-status.csv", ("status", "reason", "target_seconds", "measured_seconds", "successful", "failed"), [
    {"status": soak_status, "reason": soak_reason, "target_seconds": soak_target,
     **{key: soaks[0][field] for key, field in (("measured_seconds", "seconds"), ("successful", "successful"), ("failed", "failed")) if len(soaks) == 1}},
])
completed_levels = sum(len(v) == 3 for v in grouped.values())
scale_jvms = "scale-jvms-" if mode == "everything" else "jvms-"
scale_ok = completed_levels >= 2 and any(r["phase"].startswith("entities-") for r in results) and any(r["phase"].startswith(scale_jvms) for r in results)
perf_ok = phases.get("round6-jfr-summary") == 0 and bool(profiling) and completed_levels >= 2
audit = read(root / "audit.txt").splitlines()
cleanup_ok = [line for line in audit if line.startswith("container_cleanup_failed=")] == ["container_cleanup_failed=0"]
audit_ok = phases.get("round6-guard-denial") == 0 and cleanup_ok
overload_ok = any(r["status"] in {"capped", "operation-budget"} for r in plan) or bool(read(root / "round6-escalation.log"))

categories = (
    ("Functional correctness", original_ok and integrity_ok, new_found is not None, "original and added suite"),
    ("Data integrity", integrity_ok and soak_ok, new_found is not None and bool(soaks), "SQL/Redis model and soak reconciliation"),
    ("Thread safety", integrity_ok, new_found is not None, "contended mutations and callbacks"),
    ("Distributed concurrency", integrity_ok, new_found is not None, "two Engines under concurrent use"),
    ("Cache consistency", integrity_ok and fault_ok, bool(faults), "warm peers after fault and integrity suite"),
    ("Index correctness", integrity_ok and fault_ok, bool(faults), "unique/group model and recovery"),
    ("Tenant isolation", integrity_ok, new_found is not None, "simultaneous isolated tenant writes"),
    ("Serialization and ValueConverters", original_ok and integrity_ok, new_found is not None, "existing value checks and raw encoded PostgreSQL values"),
    ("Fault tolerance", fault_ok, bool(faults), "guarded disposable backend loss"),
    ("Crash recovery", original_ok and fault_ok, bool(faults), "original writer crash plus backend loss"),
    ("Resource management", life_ok, bool(lifecycle), "lifecycle and immediate renewal removal"),
    ("Sustained reliability", soak_ok, bool(soaks), "duration requirement and durable totals"),
    ("Scalability", scale_ok, completed_levels >= 2, "measured worker, entity and JVM sweeps within budget"),
    ("Performance efficiency", perf_ok, phases.get("round6-jfr-summary") is not None, "JFR and repeated latency samples"),
    ("Resource retention", life_ok and soak_ok, bool(lifecycle) and bool(soaks), "same-state GC and connection checkpoints plus full soak"),
    ("Overload behavior", False, False, "runner cap evidence only; backend overload recovery not scored" if overload_ok else "no demonstrated saturation"),
    ("Backend recovery", fault_ok, bool(faults), "direct backend state and subsequent indexed writes"),
    ("Operational safety", audit_ok, phases.get("round6-guard-denial") is not None, "guard denial and campaign cleanup; no claims about shared host SLAs"),
)
checks = [{"category": name, "assessment": status(ok, ran), "criterion": criterion} for name, ok, ran, criterion in categories]
if soak_status != "PASS":
    for check in checks:
        if check["category"] in {"Data integrity", "Sustained reliability", "Resource retention"}:
            if check["category"] == "Data integrity" and new_found is not None and not integrity_ok:
                check["assessment"] = "FAIL"
            elif check["category"] == "Resource retention" and lifecycle and not life_ok:
                check["assessment"] = "FAIL"
            else:
                check["assessment"] = soak_status
write("technical-scores.csv", ("category", "assessment", "criterion"), checks)
passed = sum(row["assessment"] == "PASS" for row in checks[:11])
eligible = all(row["assessment"] in {"PASS", "FAIL"} for row in checks[:11])
score = f"{100*passed/11:.2f}/100" if eligible else "INCOMPLETE"
module_data = rows(root / "module-results.csv")
modules = []
for r in module_data:
    engine = r["module"] == "Database-Engine"
    modules.append({"module": r["module"], "original_passed": r["passed"], "original_found": r["tests"], "new_passed": new_passed if engine else 0, "new_found": new_found if engine else 0, "assessment": status(int(r["passed"]) == int(r["tests"]) and (not engine or integrity_ok), int(r["tests"]) > 0)})
write("module-scores.csv", ("module", "original_passed", "original_found", "new_passed", "new_found", "assessment"), modules)
test_rows = rows(root / "surefire.csv")
test_rows.append(dict(module="Database-Engine", suite="Original cross-module", tests=junit("engine-tests.log", "found"), failures=junit("engine-tests.log", "failed"), errors=0, skipped=junit("engine-tests.log", "skipped")))
test_rows.append(dict(module="Database-Engine", suite="RoundSixIntegrityTest", tests=new_found, failures=junit("round6-integrity.log", "failed"), errors=0, skipped=junit("round6-integrity.log", "skipped")))
write("test-results.csv", ("module", "suite", "tests", "failures", "errors", "skipped"), test_rows)

if mode in ("unified", "round6"):
    mandatory = (*ROUND_SIX_HISTORICAL, ("jvms-2", "read", "distributed"))
    workload_ok = phases.get("round6-jfr-summary") == 0 and bool(profiling)
else:
    mandatory = (*ROUND_SIX_ADVANCED, ("payload-4096", "read", "distributed"), ("zmixed", "mixed", "distributed"))
    if mode in ("ultimate", "everything"):
        mandatory += (("distributed-group-1", "group", "distributed"), ("distributed-group-100", "group", "distributed"))
    if mode == "everything":
        mandatory += (*ROUND_SIX_HISTORICAL, ("jvms-2", "read", "distributed"))
    workload_ok = perf_ok and scale_ok
workload_ok &= all(name in valid_samples and (completed_plan[name]["workload"], completed_plan[name]["tier"]) == (workload, tier)
                   and completed_plan[name]["jvms"] == ("2" if name == "jvms-2" else "1")
                   for name, workload, tier in mandatory)
scheduled = {row["phase"] for row in plan if row["status"] == "scheduled"}
plan_ok = (len(phase_rows) == len(phases) and len(scheduled) == sum(row["status"] == "scheduled" for row in plan)
           and len(completed_plan) == sum(row["status"] == "exit-0" for row in plan)
           and scheduled == valid_samples == set(completed_plan) == {row["phase"] for row in results} and not read(root / "safeguards.txt"))
gate = (not bounded and original_ok and integrity_ok and fault_ok and life_ok and soak_ok and audit_ok and workload_ok and phases_passed(phases) and plan_ok)
if mode in ("ultimate", "unified", "everything"):
    cache = rows(root / "cache-verification.csv")
    required = {"query-correctness", "cache-correctness", "cache-benchmark", "postgres-retry-boundaries"}
    if mode in ("ultimate", "everything"):
        required.update(("cache-redis-restart", "cache-backlog", "cache-snapshot-retention", "cache-defaults", "numerical-compatibility"))
    gate &= len(cache) == len(required) and {row["phase"] for row in cache if row["status"] == "PASS"} == required
    if mode in ("ultimate", "everything"):
        numeric_phase = "numerical-integrity" if mode == "everything" else "numerical-compatibility"
        gate &= phases.get(numeric_phase) == 0 and test_cases_passed(root / f"{numeric_phase}.log", case_roster("numerical"))
        gate &= all(phases.get(f"benchmark-{name}") == 0 and benchmark_passed(root / f"benchmark-{name}.log", 24, calls)
                    for name, calls in (("reads", 556_000), ("mutations", 24_000)))
if mode == "everything" and not bounded:
    controls = rows(root / "round6-control-plan.csv")
    expected = {row["phase"]: int(row["cycles"]) for row in controls}
    fault_cycles, lifecycle_cycles = expected.get("round6-faults", 0), expected.get("round6-lifecycle", 0)
    recovery_pairs = {(row["cycle"], row["backend"]) for row in faults}
    expected_recovery = {(str(cycle), backend) for cycle in range(1, fault_cycles + 1) for backend in ("redis", "postgres")}
    closed = [row["cycle"] for row in lifecycle if row["checkpoint"] == "closed"]
    gate &= len(controls) == 2 and fault_cycles >= 3 and lifecycle_cycles >= 3
    gate &= len(faults) == len(expected_recovery) and recovery_pairs == expected_recovery
    gate &= closed == [str(cycle) for cycle in range(1, lifecycle_cycles + 1)]
    gate &= not read(root / "round6-escalation.log") and not any(row["status"] == "operation-budget" for row in plan)
failed = (soak_status == "FAIL" or "container_cleanup_failed=1" in audit or
          any(code != (1 if phase == "archived-R3-converter" else 0) and code not in (124, 125) for phase, code in phases.items()))
gate_status = "PASS" if gate else "FAIL" if failed else "UNVERIFIED" if mode == "round6" and soak_status == "UNVERIFIED" else "INCOMPLETE"
if bounded:
    score = "NOT SCORED"
elif not gate and passed == 11:
    score = "INCOMPLETE"
write("round6-verification-gate.csv", ("status",), [{"status": gate_status}])
summary = [
    f"Round six profile: {mode}",
    f"Campaign gate: {gate_status}",
    f"Technical rubric: {score}; {passed}/11 verified categories passed",
    f"Baseline suite: {'passed' if original_ok else 'failed or incomplete'}",
    f"Added suite: {new_passed if new_passed is not None else 'unrecorded'}/{new_found if new_found is not None else 5} passed",
    f"Measured workload calls: {sum(int(r['successful']) for r in results)} successful, {sum(int(r['failed']) for r in results)} failed",
    f"Fault recovery: {status(fault_ok, bool(faults))}; lifecycle: {status(life_ok, bool(lifecycle))}; soak: {soak_status} ({soak_reason})",
    "CPU rate, allocation, latency and throughput belong to the recorded quotas and host conditions.",
    "Shared-backend JVM shards do not establish multi-machine coherence. Replica failover, network partitions and production maximum capacity remain unverified.",
]
if mode == "unified":
    summary.append("Unified uses the historical Round Six workload matrix plus the configured full soak. Advanced scalability sweeps are outside this profile.")
if len(checkpoints) == 2:
    start_heap = int(checkpoints["initial-gc"]["heap_used"])
    end_heap = int(checkpoints["final-gc"]["heap_used"])
    summary.append(f"Soak retained heap at GC checkpoints: {start_heap} to {end_heap} bytes ({end_heap-start_heap:+d}). The checkpoint delta alone does not establish a leak.")
(root / "summary.txt").write_text("\n".join(summary) + "\n", encoding="utf-8")
report = ["# Foundation Database round-six verification", "", *summary, "", "## Measurement boundaries", "", "Latency percentiles are bounded histogram upper estimates. CPU and allocation counters represent JVM deltas. JVM shards use disjoint datasets and simultaneous starts. Their throughput and percentiles are retained separately.", "", "Rows marked capped or only scheduled are incomplete. The interval estimates in the comparison use a triplicate t approximation and assume independent runs. The pinned historical outputs and current environment must be compared only for equivalent workloads.", "", "## Technical rubric", "", "| Category | Assessment | Criterion |", "| --- | --- | --- |"]
report.extend(f"| {r['category']} | {r['assessment']} | {r['criterion']} |" for r in checks)
(root / "verification-report.md").write_text("\n".join(report) + "\n", encoding="utf-8")
(root / "confirmed-defects.md").write_text("# Defect classification\n\nThe automated runner does not independently establish a production defect. Investigate any failed invariant and reproduce it before classifying its cause. See the phase logs and verification report.\n", encoding="utf-8")
packet = ["Foundation Database round-six evidence"]
for name in ("summary.txt", "environment.txt", "audit.txt", "phases.csv", "test-results.csv", "module-scores.csv", "technical-scores.csv", "benchmark-results.csv", "benchmark-comparison.csv", "historical-matrix-comparison.csv", "scalability-results.csv", "soak-results.csv", "round6-soak-status.csv", "fault-recovery-results.csv", "network-fault-results.csv", "lifecycle-retention.csv", "safeguards.txt"):
    body = read(root / name)
    if body:
        packet.extend((f"--- {name} ---", body))
for name, code in phases.items():
    if code:
        packet.extend((f"--- {name}.log (exit {code}, last 60 lines) ---", "\n".join(read(root / (name + ".log")).splitlines()[-60:])))
(root / "chatgpt-evidence.txt").write_text("\n".join(packet) + "\n", encoding="utf-8")
sys.exit(0 if gate else 1)
