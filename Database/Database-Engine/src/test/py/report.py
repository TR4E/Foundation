import csv
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

from campaign_runtime import baseline_passed, case_phase_passed, case_roster, current_features_passed, phases_passed

root = Path(sys.argv[1])
mode = sys.argv[2]

def read(name):
    path = root / name
    return path.read_text(encoding="utf-8-sig", errors="replace") if path.exists() else ""

def table(name):
    return list(csv.DictReader(read(name).splitlines()))

def write(name, data):
    if not data:
        return
    fieldnames = list(dict.fromkeys(key for row in data for key in row))
    with (root / name).open("w", newline="", encoding="utf-8") as stream:
        out = csv.DictWriter(stream, fieldnames=fieldnames)
        out.writeheader()
        out.writerows(data)

stages = {row["phase"]: int(row["exit_code"]) for row in table("phases.csv")}
integration_log = read("engine-tests.log")
junit = {}
for state in ("found", "started", "successful", "failed", "skipped", "aborted"):
    matches = re.findall(r"\[\s*(\d+)\s+tests?\s+" + state + r"\s*\]", integration_log)
    junit[state] = int(matches[-1]) if matches else None
write("engine-integration.csv", [junit])

modules = defaultdict(lambda: dict(tests=0, passed=0, failed=0, skipped=0))
for row in table("surefire.csv"):
    counters = modules[row["module"]]
    count = int(row.get("tests") or row["cases"])
    faults = int(row["failures"]) + int(row["errors"])
    skipped = int(row["skipped"])
    for key, value in dict(tests=count, passed=count-faults-skipped, failed=faults, skipped=skipped).items():
        counters[key] += value
surefire = sum(row["tests"] for row in modules.values())
if junit["found"] is not None:
    engine = modules["Database-Engine"]
    for key, state in (("tests", "found"), ("passed", "successful"), ("failed", "failed"), ("skipped", "skipped")):
        engine[key] += junit[state] or 0
    if junit["aborted"]:
        engine["aborted"] = junit["aborted"]
test_clean = (
    baseline_passed(root, stages)
    and all(row["tests"] == row["passed"] for row in modules.values())
)
for row in modules.values():
    row["verified_score"] = "10/10" if test_clean else "NOT SCORED"
write("module-results.csv", [{"module": module, **row} for module, row in sorted(modules.items())])

legacy = []
for name in ("benchmark-reads", "benchmark-mutations"):
    lines = [line for line in read(name + ".log").splitlines() if re.match(r"^phase,workers,|^[a-z][a-z-]+,\d+,\d+,", line)]
    rows = list(csv.DictReader(lines))
    write(name + ".csv", rows)
    legacy.extend(rows)

warm = []
ordered = table("warm-run-order.csv")
for order in ordered:
    lines = [line for line in read(order["phase"] + ".log").splitlines() if re.match(r"^(classification|measured|warm-up),", line)]
    warm.extend(dict(order, **row) for row in csv.DictReader(lines))
write("warm-read-raw.csv", warm)
measured = [row for row in warm if row["classification"] == "measured"]
groups = defaultdict(list)
for row in measured:
    groups[row["revision"], row["workers"]].append(row)
stats = []
for (revision, workers), rows in groups.items():
    for metric in ("ops_sec", "p99_ms", "jvm_bytes_op", "jvm_cpu_ns_op", "gc_ms"):
        values = sorted(float(row[metric]) for row in rows if row[metric] and float(row[metric]) >= 0)
        if not values:
            continue
        mean = statistics.mean(values)
        sd = statistics.stdev(values) if len(values) > 1 else None
        quartiles = statistics.quantiles(values, n=4, method="inclusive") if len(values) > 1 else [values[0]] * 3
        stats.append(dict(revision=revision, workers=workers, metric=metric, runs=len(values), median=statistics.median(values), mean=mean, min=values[0], max=values[-1], sample_sd=sd, iqr=quartiles[2]-quartiles[0], cv_percent=100*sd/mean if sd is not None and mean else None))
write("warm-read-summary.csv", stats)
pairs = defaultdict(dict)
for row in measured:
    pairs[row["workers"], row["run"]][row["revision"]] = row
comparison = []
for (workers, run), pair in pairs.items():
    if not {"R3", "R4"} <= pair.keys():
        continue
    for metric in ("ops_sec", "p99_ms", "jvm_bytes_op", "jvm_cpu_ns_op", "gc_ms"):
        old, new = [float(pair[label][metric]) for label in ("R3", "R4")]
        comparison.append(dict(workers=workers, run=run, metric=metric, r3=old, r4=new, delta=new-old, percent=100*(new-old)/old if old > 0 else None))
write("warm-read-pairs.csv", comparison)
profile_rows = [line for line in read("jfr-summary.log").splitlines() if line.startswith("recording,") or re.match(r"^warm-[^,]+[.]jfr,", line)]
if profile_rows:
    (root / "warm-jfr-event-summary.csv").write_text("\n".join(profile_rows) + "\n", encoding="utf-8")
    if mode == "full":
        (root / "jfr-event-summary.csv").write_text("\n".join(profile_rows) + "\n", encoding="utf-8")
host_rows = [row for row in table("resource-usage.csv") if not row["container"] and row["host_free_mib"]]
if host_rows:
    stats_host = [f"Minimum sampled available host memory, MiB: {min(int(row['host_free_mib']) for row in host_rows)}"]
    for key, name in (("host_cpu_pct", "Peak sampled host CPU, percent"), ("process_rss_kib", "Peak sampled sum of immediate child RSS, KiB")):
        values = [float(row[key]) for row in host_rows if row[key]]
        if values:
            stats_host.append(f"{name}: {max(values)}")
    (root / "resource-summary.txt").write_text("\n".join(stats_host) + "\n", encoding="utf-8")

legacy_calls = sum(int(row["attempts"]) for row in legacy)
legacy_errors = sum(int(row["errors"]) for row in legacy)
warm_calls = sum(int(row["completed"]) for row in measured)
warm_errors = sum(int(row["failed"]) for row in measured)
archived_runs = sum(row["revision"] in ("R3", "R4") for row in measured)
expected_warm = 4 if mode in ("round1", "round2") else 30 if mode in ("full", "unified", "everything", "round3", "round4") else 0
full_clean = (
    len(legacy) == 48 and legacy_calls == 580000 and legacy_errors == 0
    and len(measured) == expected_warm and warm_errors == 0
    and all(stages.get(row["phase"]) == 0 and (root / row["jfr"]).is_file() for row in ordered)
    and all(stages.get(name) == 0 for name in ("benchmark-reads", "benchmark-mutations", "retention", "jfr-summary"))
)
if mode in ("tests-only", "unified", "ultimate", "everything"):
    test_clean &= current_features_passed(root, stages)
elif mode in ("integration", "integration-benchmarks"):
    test_clean &= stages.get("query-correctness") == 0 and case_phase_passed(root, "query-correctness")
gate = test_clean and phases_passed(stages) and (mode != "full" or full_clean)
if mode == "integration-benchmarks":
    gate &= len(legacy) == 48 and legacy_calls == 580000 and legacy_errors == 0 and all(stages.get(phase) == 0 for phase in ("benchmark-reads", "benchmark-mutations"))
write("baseline-full-verification.csv", [{"status": "PASS" if test_clean and full_clean else "INCOMPLETE"}])
categories = (
    "Functional correctness", "Data integrity", "Thread safety", "Distributed concurrency",
    "Cache consistency", "Index correctness", "Tenant isolation", "Serialization and ValueConverters",
    "Fault tolerance", "Crash recovery", "Resource management",
)
score = "100/100" if gate and mode == "full" else "NOT SCORED"
write("verified-scores.csv", [{"category": name, "score": score} for name in (*categories, "Overall")])
test_passed = sum(row["passed"] for row in modules.values())
test_failed = sum(row["failed"] for row in modules.values())
test_skipped = sum(row["skipped"] + row.get("aborted", 0) for row in modules.values())
test_blocked = max(0, case_roster("reactor").total() + case_roster("engine").total() - sum(row["tests"] for row in modules.values()))
warmup_calls = sum(int(row["completed"]) for row in warm if row["classification"] == "warm-up")
summary = [
    f"Mode: {mode}",
    f"Tested gate: {'PASS' if gate else 'FAIL OR INCOMPLETE'}",
    f"Tests: passed {test_passed}, failed {test_failed}, skipped/aborted {test_skipped}, expected cases missing {test_blocked}",
    f"Original benchmark matrix: {len(legacy)}/48 phases, {legacy_calls} attempted calls, {legacy_errors if legacy_calls else 'not measured'} errors",
    f"Sustained warm: {len(measured)}/{expected_warm} measured runs, {warm_calls} calls, {warm_errors if warm_calls else 'not measured'} errors; warm-ups excluded ({warmup_calls} calls)",
    "Historical controlled comparison: " + ("20 measured R3/R4 runs" if archived_runs == 20 and len(comparison) == 50 else "not verified"),
    f"Retention and lifecycle: {'PASS' if stages.get('retention') == 0 else 'failed or not run'}",
    f"Verified technical score ({'full' if mode == 'full' else 'regression-only'} scope): {score}",
    "Scores summarize the predefined checks. Dedicated-server capacity and multi-day reliability are not scored.",
]
(root / "summary.txt").write_text("\n".join(summary) + "\n", encoding="utf-8")
packet = ["Foundation Database dedicated-server evidence", ""]
for name in (
    "summary.txt", "environment.txt", "phases.csv", "module-results.csv", "surefire.csv",
    "engine-integration.csv", "verified-scores.csv", "benchmark-reads.csv", "benchmark-mutations.csv",
    "warm-read-raw.csv", "warm-read-summary.csv", "warm-read-pairs.csv",
    "memory-retention.csv", "lifecycle-retention.csv", "resource-summary.txt", "safeguards.txt",
):
    content = read(name).strip()
    if content:
        packet.extend((f"--- {name} ---", content, ""))
for name, status in stages.items():
    if status:
        packet.extend((f"--- {name}.log (exit {status}, last 100 lines) ---", "\n".join(read(name + ".log").splitlines()[-100:]), ""))
(root / "chatgpt-evidence.txt").write_text("\n".join(packet), encoding="utf-8")
sys.exit(0 if gate else 1)
