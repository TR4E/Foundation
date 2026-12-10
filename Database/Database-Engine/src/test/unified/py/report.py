import csv
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "py"))
from campaign_runtime import baseline_passed, case_roster, phases_passed


CRITERIA = Path(__file__).resolve().parents[1] / "csv"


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


def executable_coverage(root, phases):
    expected = defaultdict(Counter)
    for row in csv_rows(CRITERIA / "current-executable-cases.csv"):
        expected[row["scope"]][row["class"], row["method"]] += int(row["invocations"])
    expected["4"].update(expected["3"])

    def label(case, count):
        return f"{case[0]}#{case[1]} x{count}"

    complete = {}
    evidence = []
    for scope, total in (("reactor", case_roster("reactor").total()), ("1", 5), ("2", 4), ("3", 41), ("4", 44)):
        phase = "maven-tests" if scope == "reactor" else f"historical-{scope}"
        if scope == "reactor":
            actual = Counter((row["class"], row["method"].split("(", 1)[0]) for row in csv_rows(root / "reactor-cases.csv") if row["status"] == "passed")
        else:
            cases = re.findall(rf"(?m)^historical_case,{scope},([^,]+),([^,]+),SUCCESSFUL$", read(root / f"{phase}.log"))
            actual = Counter(cases)
        missing = expected[scope] - actual
        unexpected = actual - expected[scope]
        complete[scope] = (sum(expected[scope].values()) == total and not missing and not unexpected and phases.get(phase) == 0
                           and (scope == "reactor" or clean(junit(root, phase), total)))
        evidence.append((scope, total, sum((actual & expected[scope]).values()), "PASS" if complete[scope] else "INCOMPLETE",
                         " | ".join(label(case, count) for case, count in sorted(missing.items())),
                         " | ".join(label(case, count) for case, count in sorted(unexpected.items()))))
    write(root, "unified-current-case-coverage.csv", ("scope", "expected", "matched", "status", "missing", "unexpected"), evidence)
    return complete


def reconstructed_criteria(root):
    expected = defaultdict(set)
    for row in csv_rows(CRITERIA / "round-one-two-criteria.csv"):
        expected[row["round"]].add(row["criterion"])
    result = defaultdict(dict)
    for row in csv_rows(root / "reconstructed/criterion-results.csv"):
        entries = result[row["round"]]
        name = row["criterion"]
        entries[name] = name not in entries and row["status"] == "passed" and not row["unmet_requirements"]
    return {number: (sorted(expected[number]), result[number]) if len(expected[number]) == 12
            and result[number].keys() == expected[number] else (sorted(expected[number]), {}) for number in ("1", "2")}


def passed_gate(root, filename):
    evidence = csv_rows(root / filename)
    return len(evidence) == 1 and evidence[0]["status"] == "PASS"


def main(root, profile="unified"):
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
    query_tests = junit(root, "query-correctness")
    cache_tests = junit(root, "cache-correctness")
    added_tests = junit(root, "added")
    focused = [junit(root, f"historical-{index}") for index in range(1, 5)]
    phases = {row["phase"]: int(row["exit_code"]) for row in csv_rows(root / "phases.csv")}
    executed = executable_coverage(root, phases)
    reconstructed = reconstructed_criteria(root)
    roster = csv_rows(root / "unified-roster-match.csv")
    original_scores = ("not recorded", "82/100", "92/100", "100/100", "100/100", "local smoke; no final score", "70/100, then 100/100")
    preservation = []
    for number, original in enumerate(original_scores, 1):
        expected = {3: 35, 4: 36}.get(number)
        entries = [row for row in roster if row["round"] == str(number)]
        matched = {row.get("current_path", row["path"]) for row in entries if row["matches"] == "true"} - {""}
        audited = expected is not None and len(entries) == len({row["path"] for row in entries}) == expected
        status = ("EXACT" if len(matched) == expected else "PARTIAL") if audited else (
            "UNAVAILABLE" if number < 3 else "INCOMPLETE" if expected else "NOT AUDITED")
        preservation.append((number, original, expected, len(matched) if entries else None,
                             f"{100 * len(matched) / expected:.2f}" if audited else None, status))
    write(root, "unified-historical-roster-preservation.csv",
          ("round", "original_technical_assessment", "expected_sources", "matched_sources", "preservation_percent", "status"), preservation)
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
                      all(phases.get(f"historical-shutdown-{scope}{suffix}") == 0
                          for scope in ("resources", "ordering") for suffix in ("", "-repeat")) and
                      all("closed-holder-resources,attempts=3,postgres_table=false,redis_subscriptions=0" in log
                          for log in resource_evidence))
    shared_checks = merge(resource_test, ordering)

    feature_rows = csv_rows(root / "cache-verification.csv")
    if profile == "everything":
        common = {"query-correctness", "cache-correctness", "cache-benchmark", "postgres-retry-boundaries"}
        feature_rows = [row for row in feature_rows if row["phase"] in common]
    current_gate = len(feature_rows) == 4 and {row["phase"] for row in feature_rows if row["status"] == "PASS"} == {
        "query-correctness", "cache-correctness", "cache-benchmark", "postgres-retry-boundaries"}
    baseline = baseline_passed(root, phases) and executed["reactor"] and current_gate
    legacy_samples = legacy(root)
    r5_warm = list(warm(root))
    sustained = [row for row in r5_warm if row["classification"] == "measured"]
    warm_ok = all(sum(row["workers"] == workers and int(row["failed"]) == 0 for row in sustained) == 5
                  for workers in ("1", "1000"))
    legacy_ok = len(legacy_samples) == 48 and sum(int(r["attempts"]) for r in legacy_samples) == 580000 and all(
        int(r["errors"]) == 0 for r in legacy_samples) and phases.get("benchmark-reads") == phases.get("benchmark-mutations") == 0
    converter_control = read(root / "archived-R3-converter.log")
    converter_controls_ok = (phases.get("archived-R3-converter") == 1 and phases.get("archived-R4-converter") == 0
                             and junit(root, "archived-R3-converter") == [6, 4, 2, 0, 0] and clean(junit(root, "archived-R4-converter"), 6)
                             and all(f"{method},FAILED" in converter_control for method in (
                                 "localUniqueIndexUsesTheSameConverterEqualityAsLookups", "unchangedConvertedSnapshotAllowsRecoveryWithoutReplayingUpdate")))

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
    round6_gate = passed_gate(root, "round6-verification-gate.csv")
    round7_gate = passed_gate(root, "numerical-verification-gate.csv") and all(
        phases.get(f"numerical-{phase}") == 0 for phase in ("integrity", "lifecycle", "outages", "soak", "jfr-summary"))
    round5_gate = passed_gate(root, "baseline-full-verification.csv")

    current_numerical = csv_rows(root / "numerical-persistence.csv")
    numerical_ok = (len(current_numerical) == 36 and
                    sum(int(row["verified_calls"]) for row in current_numerical) == 117301440 and
                    all(row["result"] == "verified" for row in current_numerical))
    old_points = {r["criterion"]: int(r["points"]) for r in csv_rows(root / "numerical-scores.csv")}
    old_points["Shutdown admission"] = old_points.get("Shutdown admission", 0) if clean_resource else 0

    tests = [*modules.items(), ("Engine cross-module", engine), ("Round Six additions", six_tests),
             ("Round Seven additions", seven_tests), ("Original unified U-01 test", resource_test),
             ("Unified shutdown orderings", ordering), ("Typed queries", query_tests), ("Cache and MEMORY", cache_tests),
             ("Round One and Two reconstruction", added_tests)]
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
    round_counts = [*focused[:2], merge(maven, focused[2]), merge(maven, focused[3]), merge(maven, engine),
                    merge(maven, engine, six_tests), merge(maven, engine, six_tests, seven_tests)]
    for index, counts in enumerate(round_counts, 1):
        if index <= 2:
            names, current = reconstructed[str(index)]
            tracked = []
            for category in names:
                verified = current.get(category, False) and phases.get("reconstructed-report") in (0, 1)
                reason = "Independently reconstructed executable criterion"
                if category == "Functional correctness":
                    verified &= baseline and executed[str(index)]
                    reason += "; requires baseline and named trigger replay"
                elif category == "Resource management":
                    verified &= clean_resource
                    reason += "; requires verified shutdown admission and cleanup"
                tracked.append((category, float(verified), reason))
            denominator = 12
        elif index < 7:
            tracked = []
            suite = baseline and (index != 6 or clean(six_tests, 5))
            for category in common:
                fraction = float(suite)
                reason = "Mapped workload and current regression assertions"
                if index in (3, 4) and category in ("Index correctness", "Distributed concurrency", "Data integrity") and not executed[str(index)]:
                    fraction = 0
                    reason = "Required current case identities or parameter invocations failed or are missing"
                elif category == "Functional correctness" and index in (3, 4) and not (executed[str(index)] and converter_controls_ok and legacy_ok):
                    fraction *= .5
                    reason = "Baseline verified; named current cases, converter controls, or benchmark matrix incomplete"
                elif category == "Functional correctness" and index == 5 and not legacy_ok:
                    fraction *= .5
                    reason = "Core test evidence retained; complete 48-phase workload unavailable"
                elif category == "Data integrity" and index == 5 and not r5_retention:
                    fraction *= .5
                    reason = "Core integrity tests retained; steady-state and churn evidence unavailable"
                elif category == "Cache consistency" and index == 5 and not (warm_ok and round5_gate):
                    fraction *= .5
                    reason = "Core coherence tests retained; warmed multi-Engine replay incomplete"
                elif category == "Data integrity" and index == 6 and not (r6_ok and soak_ok and round6_gate):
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
            denominator = 11
        else:
            tracked = [(category, value / 10, "Round Seven rubric; closed admission includes backend allocations")
                       for category, value in old_points.items()]
            if len(tracked) != 10:
                tracked = [(category, 0, "Round Seven report incomplete") for category in old_points]
            if not numerical_ok:
                tracked = [(category, 0 if category == "Concurrent mutation accounting" else fraction, reason)
                           for category, fraction, reason in tracked]
            if not round7_gate:
                tracked = [(category, 0, "Round Seven workload or soak verification is incomplete")
                           if category == "Scheduler, direct registration and cleanup" else (category, fraction, reason)
                           for category, fraction, reason in tracked]
            denominator = 10

        score = round(100 * sum(fraction for _, fraction, _ in tracked) / denominator, 2)
        gate_rows.extend([index, category, fraction, reason] for category, fraction, reason in tracked)
        failures = counts[2] + shared_checks[2]
        verdict = "BLOCKED" if failures else "PASS" if score == 100 else "INCOMPLETE"
        score_rows.append([index, score, counts[1] + shared_checks[1], failures, int(confirmed), verdict])

    combined = round(sum(row[1] for row in score_rows), 2)
    current_count = sum(case_roster(scope).total() for scope in ("reactor", "engine", "query", "cache", "added", "round6", "numerical", "shutdown"))
    cleanup = read(root / "audit.txt").splitlines()
    ready = (clean(unique, current_count) and baseline and clean_resource and combined == 700 and round5_gate and round6_gate and round7_gate
             and phases_passed(phases) and [line for line in cleanup if line.startswith("container_cleanup_failed=")] == ["container_cleanup_failed=0"]
             and not read(root / "safeguards.txt"))
    assessment = "INCOMPLETE" if combined == 700 and not ready else f"{combined:.2f}/700"
    tested = "BLOCKED" if confirmed or unique[2] else "PASS WITHIN TESTED SCOPE" if ready else "INCOMPLETE"
    write(root, "unified-round-scores.csv",
          ("round", "current_score", "tests_passed", "tests_failed", "confirmed_defects", "verdict"),
          [*score_rows, ["Combined", "INCOMPLETE" if assessment == "INCOMPLETE" else combined, unique[1], unique[2], int(confirmed), tested]])
    write(root, "unified-score-gates.csv", ("round", "category", "verified_fraction", "basis"), gate_rows)
    message = [
        f"Current unified Rounds 1â€“7 technical assessment: {assessment}",
        f"Production readiness: {tested}",
        f"Unique tests: {unique[1]} passed, {unique[2]} failed, {unique[3]} skipped, {unique[4]} aborted",
        f"Confirmed defects: {int(confirmed)}",
        f"Legacy matrix: {len(legacy_samples)} phases and {sum(int(r['attempts']) for r in legacy_samples):,} calls",
        f"Current sustained warm runs: {len(sustained)}",
        f"Round Six full soak: {soak_status} ({soak_reason})",
        *(f"Round {number} historical source preservation: {matched if matched is not None else 'unrecorded'}/{expected} matched ({status})"
          for number, _, expected, matched, _, status in preservation if expected is not None),
        f"Numerical: {len(current_numerical)} phases and {sum(int(row['verified_calls']) for row in current_numerical):,} reconciled submissions",
        "Rounds 1 and 2 use independently reconstructed criteria. Their original rosters are unavailable. Source preservation is scored separately.",
        "Round-level test counts reuse the same core tests and three shared shutdown checks. The total counts each unique case once.",
    ]
    (root / "unified-summary.txt").write_text("\n".join(message) + "\n", encoding="utf-8")
    with (root / "summary.txt").open("a", encoding="utf-8") as stream:
        stream.write("\n" + "\n".join(message) + "\n")
    with (root / "chatgpt-evidence.txt").open("a", encoding="utf-8") as stream:
        stream.write("\n" + "\n".join(message) + "\n")
        for name in ("unified-round-scores.csv", "unified-score-gates.csv", "unified-test-counts.csv", "unified-current-case-coverage.csv",
                     "unified-historical-roster-preservation.csv", "unified-roster-match.csv", "reconstructed/criterion-results.csv", "round6-soak-status.csv",
                     "historical-shutdown-resources.log", "historical-shutdown-resources-repeat.log",
                     "historical-shutdown-ordering.log", "historical-shutdown-ordering-repeat.log"):
            stream.write(f"\n--- {name} ---\n{read(root / name)}")
    if confirmed:
        (root / "unified-defects.txt").write_text("U-01: Closed Engine rejects a distributed Holder only after allocating PostgreSQL and Redis resources.\n", encoding="utf-8")
    print("\n".join(message))
    return 0 if ready and not confirmed else 1


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1]), *sys.argv[2:]))
