import argparse
import csv
import re
import shutil
import sys
import tempfile
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "py"))
from campaign_runtime import case_roster


ROUND_ONE_TRIGGERS = (
    "RedisStorageTest#bulkAndConditionalOperationsPreserveDataAndKeyTypes=1",
    "RedisEntityCodecTest#entityWithoutConverterRoundTripsUsingUuidConstructor=1",
    "LocalEngineTest#localUniqueIndexRejectsByteArraysWithDuplicateContent=1",
    "PersistentCacheTest#duplicateSaveKeepsExistingMemoryProperty=1",
    "PropertyRegistryTest#copyingAnUnchangedNestedArrayDoesNotMarkItsPropertyDirty=1",
)

ROUND_TWO_TRIGGERS = (
    "InterruptedWriteTest#abandonedWriterDoesNotLeaveOldUniqueValueReserved=1",
    "RedisReservationRollbackTest#expiredLeaseBeforeRedisEntityWriteDoesNotStrandUniqueReservation=1",
    "ConvertedLookupTest#uniqueLookupReturnsConverterValueWithoutIdentityEquality=2",
)

REDIS_REPLACEMENTS = (
    "DistributedEngineTest#sharedTenantInvalidatesOtherEngineAndKeepsAllTiersConsistent=1",
    "DistributedEngineTest#readsRefreshWhenWriterDoesNotPublishInvalidation=1",
    "DistributedEngineTest#distributedTenantsCanReuseTheSameEntityAndUniqueValue=1",
    "DistributedEngineTest#concurrentEnginesDoNotLoseHotKeyIncrements=1",
    "DistributedEngineTest#rejectedPostgresUpdateReleasesNewUniqueReservation=1",
    "DistributedContentionTest#distinctEnginesReserveExactlyOneSharedUniqueOwner=1",
    "DistributedContentionTest#losingLeaseDuringUserMutationDoesNotCommitTheUpdate=1",
    "MissedInvalidationTest#warmLocalReadRefreshesAfterSubscriberMissesRealPublication=1",
    "DockerBackendRestartTest#openDriversAndIndexesRecoverAfterPersistedRedisRestart=1",
    "DockerBackendRestartTest#existingEngineRecoversAndWritesAfterPostgresRestart=1",
    "InterruptedWriteTest#abandonedWriterDoesNotLeaveOldUniqueValueReserved=1",
    "RedisReservationRollbackTest#expiredLeaseBeforeRedisEntityWriteDoesNotStrandUniqueReservation=1",
    "RedisStorageTest#pubSubDeliversToOtherSubscribersAndGroupIndexTracksMembership=1",
    "RedisRenewalTest#renewsLeaseWhileWorkIsStillRunningAndReleasesAfterCompletion=1",
)


def read(path):
    return path.read_text(encoding="utf-8-sig") if path.is_file() else ""


def rows(path):
    return list(csv.DictReader(read(path).splitlines()))


def write(path, header, data):
    with path.open("w", encoding="utf-8", newline="") as output:
        writer = csv.writer(output)
        writer.writerow(header)
        writer.writerows(data)


def benchmark_rows(log):
    return list(csv.DictReader(line for line in log.splitlines()
                               if line.startswith("phase,workers,") or re.match(r"^[a-z][a-z0-9-]*,\d+,\d+,", line)))


def load_cases(work):
    cases = rows(work / "reactor-cases.csv")
    for case in cases:
        case["method"] = case["method"].split("(", 1)[0]
    for suite in ("existing", "added"):
        for line in read(work / f"{suite}.log").splitlines():
            if not line.startswith("round12_case,"):
                continue
            identifier, outcome = line.rsplit(",", 1)
            _, class_name, method, invocation = identifier.split(",", 3)
            cases.append(dict(suite=suite, module="Database-Engine", **{
                "class": class_name, "method": method, "invocation": invocation,
                "status": "passed" if outcome == "SUCCESSFUL" else outcome.lower(),
            }))
    return cases


def measurements(work, test, exits):
    fixed = benchmark_rows(read(work / "legacy-reads.log")) + benchmark_rows(read(work / "legacy-mutations.log"))
    archived = rows(test / "round2/csv/benchmark-results-round2.csv") + rows(test / "round2/csv/benchmark-mutations-round2.csv")
    signature = lambda row: (row["phase"], row["workers"], row["attempts"])
    same_matrix = sorted(map(signature, archived)) == sorted(map(signature, fixed))
    commits = re.findall(r"^workers=(\d+) updates acknowledged=(\d+) committed=(\d+)$", read(work / "legacy-reads.log"), re.MULTILINE)
    matrix_ok = (exits.get("legacy-reads") == exits.get("legacy-mutations") == "0" and same_matrix and len(fixed) == 48
                 and sum(int(row["attempts"]) for row in fixed) == 580_000 and all(row["errors"] == "0" for row in fixed)
                 and set(commits) == {(workers, "1000", "1000") for workers in ("1", "10", "100", "1000")})

    warm = []
    for workers in (1, 1_000):
        for run in (1, 2):
            phase = f"warm-{workers}-{run}"
            lines = (line for line in read(work / f"{phase}.log").splitlines() if line.startswith(("classification,", "warm-up,", "measured,")))
            warm.extend({"workers": workers, "run": run, "exit": exits.get(phase, ""), **row} for row in csv.DictReader(lines))
    measured = [row for row in warm if row["classification"] == "measured"]
    warm_ok = len(measured) == 4 and all(row["exit"] == row["failed"] == "0" and int(row["successful"]) > 0 and
                                        row["successful"] == row["redis_hget_delta"] for row in measured)

    additions = read(work / "added.log")
    mixed = benchmark_rows(additions)
    mixed_ok = (len(mixed) == 1 and mixed[0]["phase"] == "reconstructed-mixed" and mixed[0]["attempts"] == "960" and
                mixed[0]["errors"] == "0" and "reconstructed_oracle,240,240,240,25" in additions)

    memory = rows(work / "retention/memory-retention.csv")
    lifecycle = rows(work / "retention/lifecycle-retention.csv")
    retention_log = read(work / "retention.log")
    accepted = re.search(r"([1-9]\d*) acknowledged updates", retention_log)
    committed = re.search(r"Verified 2000 persistent entities and ([1-9]\d*) committed increments", retention_log)
    churn = [row for row in memory if row["checkpoint"] == "cycle-cleanup"]
    closed = [row for row in lifecycle if row["checkpoint"] == "closed"]
    retention_ok = (exits.get("retention") == "0" and accepted and committed and accepted[1] == committed[1]
                    and {"steady-initial-forced-gc", "steady-end-forced-gc"} <= {row["checkpoint"] for row in memory}
                    and len(churn) == 20 and all(row[key] == "0" for row in churn for key in
                                                ("local_entities", "local_unique_keys", "local_group_keys", "key_lock_entries", "in_flight_entries"))
                    and len(closed) == 10 and all(row[key] == lifecycle[0][key] for row in closed for key in ("redis_clients", "pg_sessions"))
                    and lifecycle[-1]["lease_queue"] == "0")

    gates = {"historical matrix": matrix_ok, "sustained replay": warm_ok, "mixed oracle": mixed_ok,
             "retention oracle": bool(retention_ok)}
    return gates, fixed, archived, warm, mixed, commits


def score(work, output, archived=False):
    directory = Path(__file__).resolve().parents[1]
    output.mkdir(parents=True, exist_ok=True)
    cases = load_cases(work)
    assert len({(case["suite"], case["class"], case["invocation"]) for case in cases}) == len(cases), "Duplicate case evidence"
    exits = {row["phase"]: row.get("exit", row.get("exit_code")) for row in rows(work / "phases.csv")}
    by_method = defaultdict(list)
    for case in cases:
        by_method[f"{case['class'].rsplit('.', 1)[-1]}#{case['method']}"].append(case["status"])

    def passed(requirement):
        method, _, count = requirement.rpartition("=")
        if archived and method == "MemoryReservationRecoveryTest#memoryReservationFollowsItsRedisPayload":
            method = "MemoryReservationRecoveryTest#liveOwnerKeepsMemoryReservationEvenWhenItsRedisPayloadIsMissing"
        return by_method[method] == ["passed"] * int(count)

    def clean(suite, count):
        observations = [case["status"] for case in cases if case["suite"] == suite]
        return observations == ["passed"] * count

    expected_reactor, expected_engine = (42, 48) if archived else (case_roster("reactor").total(), case_roster("engine").total())
    special, fixed, original_matrix, warm, mixed, commits = measurements(work, directory.parent, exits)
    special.update({"all existing cases": clean("reactor", expected_reactor) and clean("existing", expected_engine) and exits.get("existing") == "0",
                    "all added cases": clean("added", 16) and exits.get("added") == "0",
                    "round one defect triggers": all(map(passed, ROUND_ONE_TRIGGERS)),
                    "round two defect triggers": all(map(passed, ROUND_TWO_TRIGGERS)),
                    "redis replacement paths": all(map(passed, REDIS_REPLACEMENTS))})
    criteria = rows(directory / "csv/round-one-two-criteria.csv")
    scored = []
    for criterion in criteria:
        requirements = criterion["requirements"].split("; ")
        unmet = [req for req in requirements if not (special[req] if req in special else passed(req))]
        scored.append((criterion["round"], criterion["criterion"], "unmet" if unmet else "passed", "; ".join(unmet)))

    points = []
    for round_number, original_score in (("1", "unrecorded"), ("2", "82.00")):
        group = [row for row in scored if row[0] == round_number]
        assert len(group) == 12
        completed = sum(row[2] == "passed" for row in group)
        points.append((round_number, completed, len(group), f"{100 * completed / len(group):.2f}", original_score, "95.45", "unavailable"))

    case_columns = ("suite", "module", "class", "method", "invocation", "status")
    write(output / "test-cases.csv", case_columns, [[case[key] for key in case_columns] for case in cases])
    write(output / "criterion-results.csv", ("round", "criterion", "status", "unmet_requirements"), scored)
    write(output / "scores.csv", ("round", "passed_criteria", "total_criteria", "reconstructed_score", "historical_score", "prior_unified_round_score", "original_roster"), points)
    write(output / "redis-replacement-paths.csv", ("current_case", "status"), [(req.rpartition("=")[0], "passed" if passed(req) else "unmet") for req in REDIS_REPLACEMENTS])
    write(output / "benchmark-gates.csv", ("gate", "passed"), [(key, value) for key, value in special.items()])
    write(output / "indexed-update-reconciliation.csv", ("workers", "acknowledged", "committed"), commits)
    for name, batch in (("fixed-matrix", fixed), ("warm-reads", warm), ("mixed-contention", mixed)):
        if batch:
            write(output / f"{name}.csv", batch[0].keys(), [row.values() for row in batch])

    original = {(row["phase"], row["workers"], row["attempts"]): row for row in original_matrix}
    comparison = []
    for row in fixed:
        key = row["phase"], row["workers"], row["attempts"]
        if key in original:
            previous = original[key]
            then, now = float(previous["successful_ops_per_second"]), float(row["successful_ops_per_second"])
            comparison.append((*key, then, now, f"{100 * (now / then - 1):.2f}", previous["p99_ms"], row["p99_ms"]))
    write(output / "round-two-comparison.csv", ("phase", "workers", "attempts", "historical_ops_sec", "current_ops_sec", "delta_percent", "historical_p99_ms", "current_p99_ms"), comparison)
    for result in points:
        print(f"Round {result[0]} reconstruction: {result[3]}/100 ({result[1]}/{result[2]} criteria)")
    return 0 if all(row[2] == "passed" for row in scored) else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Score reconstructed Round One and Two evidence without changing earlier results.")
    parser.add_argument("work", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--verify-execution", action="store_true")
    options = parser.parse_args()
    if (options.work / "csv/inputs").is_dir():
        with tempfile.TemporaryDirectory(prefix="foundation-reconstruction-") as scratch:
            for bucket in ("csv", "etc"):
                shutil.copytree(options.work / bucket / "inputs", scratch, dirs_exist_ok=True)
            raise SystemExit(score(Path(scratch), options.output, archived=True))
    result = score(options.work, options.output)
    raise SystemExit(0 if options.verify_execution else result)
