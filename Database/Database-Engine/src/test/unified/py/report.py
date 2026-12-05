import csv
import re
import statistics
import sys
from pathlib import Path


def read(path):
    if not path.exists():
        return ""
    data = path.read_bytes()
    encoding = "utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
    return data.decode(encoding, errors="replace").replace("\r\n", "\n")


def csv_rows(path):
    return list(csv.DictReader(read(path).splitlines()))


def write(root, filename, header, rows):
    with (root / filename).open("w", newline="", encoding="utf-8") as stream:
        writer = csv.writer(stream)
        writer.writerow(header)
        writer.writerows(rows)


def junit(root, name):
    log = read(root / f"{name}.log")
    counts = []
    for state in ("found", "successful", "failed", "skipped", "aborted"):
        matches = re.findall(r"\[\s*(\d+)\s+tests?\s+" + state + r"\s*\]", log)
        counts.append(int(matches[-1]) if matches else 0)
    return counts


def clean(counts, count):
    return counts == [count, count, 0, 0, 0]


def legacy(root):
    result = []
    for name in ("benchmark-reads", "benchmark-mutations"):
        lines = [line for line in read(root / f"{name}.log").splitlines()
                 if line.startswith("phase,workers,") or re.match(r"^[a-z][a-z0-9-]*,\d+,\d+,", line)]
        result.extend(csv.DictReader(lines))
    return result


def warm(root):
    for path in sorted(root.glob("warm-*-*.log")):
        match = re.fullmatch(r"warm-(1|1000)-(\d+)\.log", path.name)
        if not match:
            continue
        lines = [line for line in read(path).splitlines() if line.startswith(("classification,", "warm-up,", "measured,"))]
        for sample in csv.DictReader(lines):
            yield {"workers": match[1], "run": match[2], **sample}


def round6(root):
    local = list(root.glob("r6-*.log")) + list(root.glob("fork-*.log"))
    native = list(root.glob("samples/*/jvm-*.log"))
    for path in sorted(native or local):
        source = path.stem if path.parent == root else f"{path.parent.name}/{path.stem}"
        lines = [line for line in read(path).splitlines()
                 if line.startswith("workload,tiers,") or re.match(r"^[a-z][a-z-]+,[a-z]+,\d+,\d+,\d+,\d+,", line)]
        for sample in csv.DictReader(lines):
            yield {"source": source, **sample}


def merge(*counts):
    return [sum(values) for values in zip(*counts)]


def main(root):
    modules = {}
    for row in csv_rows(root / "surefire.csv"):
        found, failed, errors, skipped = (int(row.get(key, 0)) for key in ("tests", "failures", "errors", "skipped"))
        totals = [found, found - failed - errors - skipped, failed + errors, skipped, 0]
        key = row["module"]
        modules[key] = merge(modules.get(key, [0] * 5), totals)

    maven = merge(*modules.values()) if modules else [0] * 5
    engine = junit(root, "engine-tests")
    six_tests = junit(root, "numerical-previous-tests")
    seven_tests = junit(root, "numerical-integrity")
    focused = [junit(root, f"historical-{index}") for index in range(1, 5)]
    roster = csv_rows(root / "unified-roster-match.csv")
    roster_counts = {}
    exact_roster = {}
    for number, expected in (("3", 35), ("4", 36)):
        entries = [row for row in roster if row["round"] == number]
        matched = [row for row in entries if row["matches"] == "true"]
        roster_counts[number] = len(matched), expected
        exact_roster[number] = (len(entries) == len(matched) == expected
                                and len({row["path"] for row in entries}) == expected
                                and len({row.get("current_path", row["path"]) for row in matched} - {""}) == expected)
    resource_test = junit(root, "historical-shutdown-resources")
    repeat = junit(root, "historical-shutdown-resources-repeat")
    ordering = junit(root, "historical-shutdown-ordering")
    ordering_repeat = junit(root, "historical-shutdown-ordering-repeat")
    resource_evidence = [read(root / f"historical-{label}.log")
                         for label in ("shutdown-resources", "shutdown-resources-repeat")]
    confirmed = all("closed-holder-resources,attempts=3,postgres_table=true,redis_subscriptions=3" in log
                    for log in resource_evidence) and resource_test[2] == repeat[2] == 1
    clean_resource = (clean(resource_test, 1) and clean(repeat, 1) and
                      clean(ordering, 2) and clean(ordering_repeat, 2) and
                      all("closed-holder-resources,attempts=3,postgres_table=false,redis_subscriptions=0" in log
                          for log in resource_evidence))
    shared_checks = merge(resource_test, ordering)

    baseline = clean(maven, 42) and clean(engine, 48)
    core = baseline and clean(focused[3], 44)
    legacy_samples = legacy(root)
    r5_warm = list(warm(root))
    sustained = [row for row in r5_warm if row["classification"] == "measured"]
    warm_ok = all(sum(row["workers"] == workers and int(row["failed"]) == 0 for row in sustained) == 5
                  for workers in ("1", "1000"))
    legacy_ok = len(legacy_samples) == 48 and sum(int(r["attempts"]) for r in legacy_samples) == 580000 and all(
        int(r["errors"]) == 0 for r in legacy_samples)

    r5_life_path = root / "r5-lifecycle-retention.csv"
    life = csv_rows(r5_life_path if r5_life_path.exists() else root / "lifecycle-retention.csv")
    r5_memory_path = root / "r5-memory-retention.csv"
    memory = csv_rows(r5_memory_path if r5_memory_path.exists() else root / "memory-retention.csv")
    churn = [row for row in memory if row["checkpoint"] == "cycle-cleanup"]
    closed = [row for row in life if row["checkpoint"] == "closed"]
    r5_retention = ("Verified 2000 persistent entities" in read(root / "retention.log") and
                    {"steady-initial-forced-gc", "steady-end-forced-gc"} <= {row["checkpoint"] for row in memory} and
                    len(churn) == 20 and all(row[key] == "0" for row in churn for key in
                                           ("local_entities", "local_unique_keys", "local_group_keys", "key_lock_entries", "in_flight_entries")) and
                    len(closed) == 10 and all(row[key] == life[0][key] for row in closed for key in ("redis_clients", "pg_sessions")) and
                    life[-1]["lease_queue"] == "0")
    r6_samples = list(round6(root))
    abrupt_recovery = re.findall(r"^\d[^,]*,\d+,(redis|postgres),kill-start,true,\d+,\d+,\d+,passed$",
                                 read(root / "round6-faults.log"), re.MULTILINE)
    proxy_recovery = re.search(r"^\d[^,]*,redis,\d+,\d+,\d+,passed$", read(root / "round6-network.log"), re.MULTILINE)
    r6_recovery = set(abrupt_recovery) == {"postgres", "redis"} and proxy_recovery is not None
    r6_lifecycle = "final-gc" in read(root / "round6-lifecycle.log")
    r6_ok = clean(six_tests, 5) and r6_recovery and r6_lifecycle and len(r6_samples) >= 16 and all(
        int(row["failed"]) == 0 for row in r6_samples)
    soak_evidence = csv_rows(root / "round6-soak-status.csv")
    soak_status = soak_evidence[0]["status"] if len(soak_evidence) == 1 else "INCOMPLETE"
    soak_reason = soak_evidence[0]["reason"] if len(soak_evidence) == 1 else "full-soak verification record is missing"
    soak_ok = soak_status == "PASS"

    current_numerical = csv_rows(root / "numerical-persistence.csv")
    numerical_ok = (len(current_numerical) == 36 and
                    sum(int(row["verified_calls"]) for row in current_numerical) == 117301440 and
                    all(row["result"] == "verified" for row in current_numerical))
    old_points = {r["criterion"]: int(r["points"]) for r in csv_rows(root / "numerical-scores.csv")}
    old_points["Shutdown admission"] = old_points.get("Shutdown admission", 0) if clean_resource else 0

    tests = [*modules.items(), ("Engine cross-module", engine), ("Round Six additions", six_tests),
             ("Round Seven additions", seven_tests), ("Original unified U-01 test", resource_test),
             ("Unified shutdown orderings", ordering)]
    unique = merge(*(counts for _, counts in tests))
    write(root, "unified-test-counts.csv", ("suite", "found", "passed", "failed", "skipped", "aborted"),
          [*([label, *counts] for label, counts in tests), ["Total unique", *unique]])
    if legacy_samples:
        write(root, "unified-legacy-benchmarks.csv", legacy_samples[0].keys(),
              [row.values() for row in legacy_samples])
    if r5_warm:
        write(root, "unified-warm-current.csv", r5_warm[0].keys(), [row.values() for row in r5_warm])
    if r6_samples:
        write(root, "unified-r6-workloads.csv", r6_samples[0].keys(), [row.values() for row in r6_samples])
    historical_cases = []
    for path in sorted(root.glob("historical-*.log")):
        historical_cases.extend(line.split(",")[1:] for line in read(path).splitlines() if line.startswith("historical_case,"))
    write(root, "unified-historical-cases.csv", ("scope", "class", "test", "status"), historical_cases)

    common = ("Functional correctness", "Data integrity", "Thread safety", "Distributed concurrency",
              "Cache consistency", "Index correctness", "Tenant isolation", "Serialization and ValueConverters",
              "Fault tolerance", "Crash recovery", "Resource management")
    gate_rows = []
    score_rows = []
    first_historical = ("not recorded", "82/100", "92/100", "100/100", "100/100",
                        "local smoke; no final score", "70/100, then 100/100")
    round_counts = [*focused[:2], merge(maven, focused[2]), merge(maven, focused[3]), merge(maven, engine),
                    merge(maven, engine, six_tests), merge(maven, engine, six_tests, seven_tests)]
    for index, counts in enumerate(round_counts, 1):
        tracked = []
        if index < 7:
            suite = core if index <= 4 else baseline and (index != 6 or clean(six_tests, 5))
            focused_round = (
                ("Index correctness", "Data integrity", "Serialization and ValueConverters"),
                ("Index correctness", "Crash recovery", "Serialization and ValueConverters"),
                ("Index correctness", "Distributed concurrency", "Data integrity"),
            )
            historical = index <= 3 and clean(focused[index - 1], (5, 4, 41)[index - 1])
            for category in common:
                fraction = float(suite)
                reason = "Mapped workload and current regression assertions"
                if category == "Functional correctness" and index <= 2:
                    fraction *= .5 if historical else 0
                    reason = "Half for mapped behavior; exact original case roster unavailable"
                elif category == "Functional correctness" and index in (3, 4) and (not exact_roster[str(index)] or
                                                                                   (index == 3 and not historical)):
                    fraction *= .5
                    reason = "Current regression executes; exact original roster not confirmed"
                elif index <= 3 and category in focused_round[index - 1] and not historical:
                    fraction = 0
                    reason = "Required historical trigger replay failed or is missing"
                elif category == "Functional correctness" and index in (4, 5) and not legacy_ok:
                    fraction *= .5
                    reason = "Core test evidence retained; complete 48-phase workload unavailable"
                elif category == "Data integrity" and index == 5 and not r5_retention:
                    fraction *= .5
                    reason = "Core integrity tests retained; steady-state and churn evidence unavailable"
                elif category == "Cache consistency" and index == 5 and not warm_ok:
                    fraction *= .5
                    reason = "Core coherence tests retained; warmed multi-Engine replay incomplete"
                elif category == "Data integrity" and index == 6 and not (r6_ok and soak_ok):
                    fraction *= .5
                    reason = "Core integrity tests retained; Round Six workload or full soak incomplete"
                elif index == 6 and category in ("Cache consistency", "Fault tolerance", "Crash recovery") and not r6_recovery:
                    fraction *= .5
                    reason = "Core cases retained; Round Six abrupt recovery or disconnect probe unavailable"
                if category == "Resource management":
                    cycle_evidence = r5_retention if index == 5 else r6_lifecycle if index == 6 else True
                    fraction = float(suite and clean_resource and cycle_evidence)
                    reason = "Closed-Holder allocation defect" if confirmed else "Requires verified resource cleanup and closed admission"
                tracked.append((category, fraction, reason))
        else:
            tracked = [(category, value / 10, "Round Seven rubric; closed admission includes backend allocations")
                       for category, value in old_points.items()]
            if len(tracked) != 10:
                tracked = [(category, 0, "Round Seven report incomplete") for category in old_points]
            if not numerical_ok:
                tracked = [(category, 0 if category == "Concurrent mutation accounting" else fraction, reason)
                           for category, fraction, reason in tracked]

        denominator = 10 if index == 7 else 11
        score = round(100 * sum(fraction for _, fraction, _ in tracked) / denominator, 2)
        gate_rows.extend([index, category, fraction, reason] for category, fraction, reason in tracked)
        failures = counts[2] + shared_checks[2]
        verdict = "BLOCKED" if failures else "PASS" if score == 100 else "INCOMPLETE"
        score_rows.append([index, first_historical[index - 1], score, counts[1] + shared_checks[1], failures, int(confirmed), verdict])

    combined = round(sum(row[2] for row in score_rows), 2)
    ready = (clean(unique, 139) and clean_resource and legacy_ok and warm_ok and r5_retention and r6_ok and soak_ok
             and all(exact_roster.values()) and clean(focused[2], 41) and
             numerical_ok and len(old_points) == 10 and all(points == 10 for points in old_points.values()))
    tested = "BLOCKED" if confirmed or unique[2] else "PASS WITHIN TESTED SCOPE" if ready else "INCOMPLETE"
    write(root, "unified-round-scores.csv",
          ("round", "historical_score", "current_score", "tests_passed", "tests_failed", "confirmed_defects", "verdict"),
          [*score_rows, ["Combined", "", combined, unique[1], unique[2], int(confirmed), tested]])
    write(root, "unified-score-gates.csv", ("round", "category", "verified_fraction", "basis"), gate_rows)
    message = [
        f"Unified Rounds 1–7 assessment: {combined:.2f}/700",
        f"Production readiness: {tested}",
        f"Unique tests: {unique[1]} passed, {unique[2]} failed, {unique[3]} skipped, {unique[4]} aborted",
        f"Confirmed defects: {int(confirmed)}",
        f"Legacy matrix: {len(legacy_samples)} phases and {sum(int(r['attempts']) for r in legacy_samples):,} calls",
        f"Current sustained warm runs: {len(sustained)}",
        f"Round Six full soak: {soak_status} ({soak_reason})",
        *(f"Round {number} historical sources: {matched}/{expected} matched ({'PASS' if exact_roster[number] else 'INCOMPLETE'})"
          for number, (matched, expected) in roster_counts.items()),
        f"Numerical: {len(current_numerical)} phases and {sum(int(row['verified_calls']) for row in current_numerical):,} reconciled submissions",
        "Rounds 1–2 show focused replays. Their exact historical rosters are unavailable.",
        "Round-level test counts reuse the same core tests and three shared shutdown checks. The total counts each unique case once.",
    ]
    (root / "unified-summary.txt").write_text("\n".join(message) + "\n", encoding="utf-8")
    with (root / "summary.txt").open("a", encoding="utf-8") as stream:
        stream.write("\n" + "\n".join(message) + "\n")
    with (root / "chatgpt-evidence.txt").open("a", encoding="utf-8") as stream:
        stream.write("\n" + "\n".join(message) + "\n")
        for name in ("unified-round-scores.csv", "unified-score-gates.csv", "unified-test-counts.csv", "unified-roster-match.csv", "round6-soak-status.csv",
                     "historical-shutdown-resources.log", "historical-shutdown-resources-repeat.log",
                     "historical-shutdown-ordering.log", "historical-shutdown-ordering-repeat.log"):
            stream.write(f"\n--- {name} ---\n{read(root / name)}")
    if confirmed:
        (root / "unified-defects.txt").write_text("U-01: Closed Engine rejects a distributed Holder only after allocating PostgreSQL and Redis resources.\n", encoding="utf-8")
    print("\n".join(message))
    return 0 if ready and not confirmed else 1


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1])))
