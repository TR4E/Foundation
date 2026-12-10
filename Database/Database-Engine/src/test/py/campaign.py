import argparse
import csv
import io
import os
import re
import subprocess
import sys
import tarfile
import time
from collections import Counter
from pathlib import Path

from campaign_runtime import CASE_ROSTER, Campaign, append_csv, benchmark_passed, case_phase_passed, case_roster, fingerprint, junit_passed, read, redact, round_six_sample, test_cases_passed, write_csv
from campaign_workloads import ROUND_SIX_ADVANCED, ROUND_SIX_HISTORICAL, numerical_workload_probe, round_seven, round_six


R3 = "6547e6d9323e53d276b83ee8a07c8fb12eac2603"
R4 = "4714eb78339dcfbe5645955fb7d5c6e129f5dc62"
PROFILES = ("tests-only", "benchmarks", "round1", "round2", "round3", "round4", "round5", "round6", "round7",
            "comprehensive", "extreme", "ultimate", "numerical", "unified", "everything")


def add_options(parser):
    parser.add_argument("--profile", choices=PROFILES, default="tests-only")
    parser.add_argument("--everything", dest="profile", action="store_const", const="everything")
    for key in ("limit", "max-workers", "max-entities", "max-jvms", "sample-seconds", "soak-seconds", "max-operations",
                "rate", "scope-memory-mib", "lifecycle-cycles", "fault-cycles"):
        parser.add_argument("--" + key, type=int)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--verify-execution", action="store_true", help="Run real correctness phases and short workload probes without issuing a full campaign score")


def set_options(args):
    profile = args.profile
    if args.verify_execution and profile not in ("tests-only", "unified", "ultimate", "everything"):
        raise ValueError("--verify-execution supports tests-only, unified, ultimate and everything")
    full = profile in ("unified", "everything")
    extensive = profile in ("comprehensive", "extreme", "ultimate", "everything")
    defaults = {
        "limit": {"unified": 5400, "everything": 1200 if args.verify_execution else 21600, "comprehensive": 5400, "extreme": 21000, "ultimate": 2700, "numerical": 3000}.get(profile, 2700),
        "max_workers": 100000 if full else 1000, "max_entities": 100000 if full else 10000,
        "max_jvms": 2, "sample_seconds": 5,
        "soak_seconds": {"comprehensive": 1800, "extreme": 3600, "ultimate": 86400}.get(profile, 180),
        "max_operations": {"unified": 185_000_000, "everything": 185_000_000, "extreme": 10_000_000, "ultimate": 50_000_000,
                           "benchmarks": 27_000_000, "round1": 5_000_000, "round2": 5_000_000,
                           "round3": 27_000_000, "round4": 27_000_000, "round5": 27_000_000}.get(profile, 3_000_000),
        "rate": 500, "scope_memory_mib": 3072,
        "lifecycle_cycles": 25 if profile == "comprehensive" else 100,
        "fault_cycles": 3 if profile in ("extreme", "ultimate", "everything") else 1,
    }
    limits = {
        "limit": (1, 21600), "max_workers": (1, 100000), "max_entities": (2, 10_000_000), "max_jvms": (1, 100),
        "sample_seconds": (1, 60), "soak_seconds": (5 if profile == "everything" else 1, 86400 if extensive else 3600), "max_operations": (1, 1_000_000_000),
        "rate": (1, 1000000), "scope_memory_mib": (1024, 131072), "lifecycle_cycles": (1, 1000 if profile == "everything" else 3000 if extensive else 1000),
        "fault_cycles": (1, 30),
    }
    for key, default in defaults.items():
        value = getattr(args, key)
        value = default if value is None else value
        lower, upper = limits[key]
        if not lower <= value <= upper:
            raise ValueError(f"{key.replace('_', '-')} must be between {lower} and {upper}")
        setattr(args, key, value)
    if profile == "everything" and not args.verify_execution and args.soak_seconds * (args.rate + 200) >= args.max_operations:
        raise ValueError("The operation budget must cover both soaks and leave room for the required workloads")
    return args


def legacy(run, base, reconstruction=False):
    verify = run.args.verify_execution
    if not verify and (run.args.max_workers < 1000 or run.args.max_entities < 2000 or run.args.max_operations < 580_000):
        with (run.results / "campaign-caps.txt").open("a", encoding="utf-8") as out:
            print("Original 48-phase matrix capped by configured worker, dataset, or operation limits.", file=out)
        return False
    arguments, limit = ((4,), 45) if verify else ((), 600)
    read_ok = run.stage("benchmark-reads", "RunDatabaseBenchmark", base, arguments, limit=limit) and benchmark_passed(run.results / "benchmark-reads.log", 6 if verify else 24, 278 if verify else 556_000)
    mutation_ok = run.stage("benchmark-mutations", "RunMutationBenchmark", base, arguments, limit=limit) and benchmark_passed(run.results / "benchmark-mutations.log", 6 if verify else 24, 24 if verify else 24_000)
    if reconstruction and (not verify or run.args.profile == "everything"):
        if not verify and run.args.max_operations < 1_136_000:
            return False
        read_ok = run.stage("benchmark-reads-diagnostic", "RunDatabaseBenchmark", base, arguments, limit=limit) and benchmark_passed(run.results / "benchmark-reads-diagnostic.log", 6 if verify else 24, 278 if verify else 556_000) and read_ok
    return mutation_ok and read_ok


def archived_classes(run, commit, base, label):
    paths = [f"Database/Database-{name}/src/main" for name in ("API", "Local", "Redis", "Postgres", "Concurrency", "Engine")]
    fixture_path = "Database/Database-Engine/src/test/integration/EngineIntegrationEnvironment.java"
    paths.append(fixture_path)
    git = subprocess.run(["git", "archive", "--format=tar", commit, "--", *paths], cwd=run.root, capture_output=True, timeout=60)
    if git.returncode:
        with (run.results / "campaign-caps.txt").open("a", encoding="utf-8") as stream:
            print(f"Historical revision {commit} unavailable locally. Calibration incomplete.", file=stream)
        return None
    directory = (run.work / f"archive-{label}").resolve()
    directory.mkdir()
    with tarfile.open(fileobj=io.BytesIO(git.stdout)) as tar:
        for member in tar.getmembers():
            if member.isfile():
                dest = (directory / member.name).resolve()
                if not dest.is_relative_to(directory):
                    raise RuntimeError("Archive entry escapes its sandbox")
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(tar.extractfile(member).read())
    sources = sorted(directory.glob("Database/*/src/main/java/**/*.java"))
    entity_source = next(path for path in sources if path.as_posix().endswith("/api/entity/Entity.java"))
    if "public abstract class Entity" in read(entity_source):
        sources.append(directory / fixture_path)
        for filename in ("RunDatabaseBenchmark.java", "ConvertedLookupTest.java",
                         "ConvertedReservationRecoveryTest.java", "ReservationRecoveryConcurrencyTest.java",
                         "ReservationRecoveryRetryTest.java"):
            fixture = read(run.test / "integration" / filename)
            if filename == "ConvertedLookupTest.java":
                fixture = fixture.replace(" implements Entity {\n\n        private final UUID id;\n", " extends Entity {\n")
                fixture = fixture.replace("            this.id = id;", "            super(id);")
            target = directory / filename
            target.write_text(fixture, encoding="utf-8")
            sources.append(target)
        sources.append(run.test / "round5/RoundFiveWarmReads.java")
    cp = run.compile("archive-" + label + "-classes", sources, base)
    output = Path(cp.split(os.pathsep, 1)[0])
    for service in directory.glob("Database/*/src/main/resources/META-INF/services/*"):
        dest = output / "META-INF/services" / service.name
        dest.parent.mkdir(parents=True, exist_ok=True)
        with dest.open("a", encoding="utf-8") as stream:
            stream.write(read(service).rstrip() + "\n")
    return cp


def converter_control(run, cp, probe, label):
    archive, _, _ = cp.partition(os.pathsep)
    phase = f"archived-{label}-converter"
    command = run.java_command("RunHistoricalChecks", archive + os.pathsep + probe, ("3-focused",))
    return run.run(phase, 100, command, expected=1 if label == "R3" else 0) and converter_control_passed(run.results / f"{phase}.log", label)


def converter_control_passed(path, label):
    if label == "R4":
        return junit_passed(path, 6)
    log = read(path)
    failures = Counter(re.findall(r"(?m)^historical_case,3-focused,[^,]+,([^,]+),FAILED$", log))
    expected = {"localUniqueIndexUsesTheSameConverterEqualityAsLookups": 1, "unchangedConvertedSnapshotAllowsRecoveryWithoutReplayingUpdate": 1}
    return failures == expected and all(re.findall(r"\[\s*(\d+)\s+tests?\s+" + state + r"\s*\]", log) == [str(count)]
                                        for state, count in (("found", 6), ("started", 6), ("successful", 4), ("failed", 2), ("aborted", 0), ("skipped", 0)))


def warm_reads(run, base, historical=False, probe=None, repetitions=5):
    results = run.results
    order = results / "warm-run-order.csv"
    write_csv(order, ("execution_order", "revision", "commit", "workers", "run", "phase", "jfr"))
    bounded = run.args.verify_execution and run.args.profile == "everything"
    baseline = 1_136_000 if run.args.profile in ("unified", "everything", "round1", "round2") else 580_000
    maximum = baseline + 2 * repetitions * (3 if historical else 1) * 850_000
    if not bounded and (run.args.max_workers < 1000 or run.args.max_entities < 2000 or run.args.max_operations < maximum):
        with (results / "campaign-caps.txt").open("a", encoding="utf-8") as out:
            print("Sustained read plan capped by worker, dataset, or bounded operation budget.", file=out)
        return False
    variants = [("target", run.args.commit, base)]
    valid = True
    if historical:
        for label, commit in (("R3", R3), ("R4", R4)):
            cp = archived_classes(run, commit, base, label)
            if cp:
                variants.append((label, commit, cp))
                if probe:
                    valid &= converter_control(run, cp, probe, label)
            else:
                valid = False
    sequence = 0
    for workers in (1, 1000):
        for repetition in range(1, repetitions + 1):
            for variant, commit, cp in variants:
                phase = f"warm-{workers}-{repetition}" if variant == "target" else f"warm-{workers}-{repetition}-{variant}"
                profile = f"profiling/{phase}.jfr"
                sequence += 1
                append_csv(order, (sequence, variant, commit, workers, repetition, phase, profile))
                arguments = (workers, results / profile, "short") if bounded else (workers, results / profile)
                valid = run.stage(phase, "RoundFiveWarmReads", cp, arguments, limit=100) and valid
                if not run.safe(phase) or time.monotonic() >= run.deadline:
                    return False
                if not bounded:
                    time.sleep(2)
    return valid


def retention(run, base):
    bounded = run.args.verify_execution and run.args.profile == "everything"
    if not bounded and (run.args.max_entities < 2000 or run.args.max_workers < 10):
        return False
    output = run.results / "r5-retention"
    output.mkdir()
    passed = run.stage("retention", "RoundFiveRetention", base, (output, "short") if bounded else (output,), limit=650)
    for name in ("memory-retention.csv", "lifecycle-retention.csv"):
        source = output / name
        if source.is_file():
            (run.results / ("r5-" + name)).write_bytes(source.read_bytes())
    return passed


def summarize_jfr(run, base, name="jfr-summary"):
    return run.run(name, 120, (run.java, "-Xmx256m", "-cp", base, "SummarizeRoundFiveJfr", run.profiling))


def preceding_workload_budget(results):
    total = 1_136_000 + 90_000
    for path in results.glob("warm-*.log"):
        for line in read(path).splitlines():
            if line.startswith(("warm-up,", "measured,")):
                total += int(line.split(",")[4])
    return total


def reconstruction_phases(contents):
    names = {"engine-tests": "existing", "benchmark-reads": "legacy-reads", "benchmark-mutations": "legacy-mutations",
             "benchmark-reads-diagnostic": "legacy-reads-diagnostic"}
    aliases = []
    for line in contents.splitlines():
        phase, _, metrics = line.partition(",")
        if phase in names:
            aliases.append(f"{names[phase]},{metrics}")
    return "\n".join([contents.rstrip(), *aliases]) + "\n"


def reconstructed_report(run, bounded=False):
    # The independent scorer receives a view of the current campaign evidence.
    root = run.results
    (root / "existing.log").write_text(read(root / "engine-tests.log"), encoding="utf-8")
    contents = read(root / "phases.csv")
    work = run.work / "reconstructed-inputs"
    work.mkdir()
    for filename in ("reactor-cases.csv", "existing.log", "added.log", "retention.log"):
        (work / filename).write_text(read(root / filename), encoding="utf-8")
    for kind in ("reads", "mutations", "reads-diagnostic"):
        (work / f"legacy-{kind}.log").write_text(read(root / f"benchmark-{kind}.log"), encoding="utf-8")
    for workers in (1, 1000):
        for repeat in (1, 2):
            name = f"warm-{workers}-{repeat}.log"
            (work / name).write_text(read(root / name), encoding="utf-8")
    (work / "retention").mkdir()
    for item in ("memory-retention.csv", "lifecycle-retention.csv"):
        (work / "retention" / item).write_text(read(root / "r5-retention" / item), encoding="utf-8")
    (work / "phases.csv").write_text(reconstruction_phases(contents), encoding="utf-8")
    return run.run("reconstructed-report", 90, (sys.executable, run.test / "unified/py/score-round-one-two.py", work, root / "reconstructed",
                                                *(("--verify-execution",) if bounded else ())))


def compile_integration(run, reconstruct):
    sources = list((run.test / "integration").glob("*.java")) + list((run.test / "round5").glob("*.java"))
    if reconstruct:
        sources += list((run.test / "unified").glob("UnifiedLegacy*Test.java")) + [run.test / "unified/RunRoundOneTwoVerification.java"]
    return run.compile("integration", sorted(sources), run.classpath)


def run_campaign(run):
    a, test, results = run.args, run.test, run.results
    integration_only = getattr(a, "integration_only", False)
    verify = a.verify_execution
    everything = a.profile == "everything"
    history_profile = a.profile in ("unified", "everything")
    extended_cache = a.profile in ("ultimate", "everything")
    fingerprint(run.root, results / "source-fingerprints.csv")
    for name in ("benchmark-results.csv", "benchmark-mutations.csv"):
        reference = test / "round4/csv" / name
        if reference.is_file():
            (results / ("windows-round4-" + name)).write_bytes(reference.read_bytes())
    run.environment.pop("JDK_JAVA_OPTIONS", None)
    run.environment["MAVEN_OPTS"] = f"-Xmx{512 if integration_only or verify or everything else 768}m -XX:+UseG1GC"
    maven_ok = run.run("maven-tests", 480, (*run.maven(), "-fae", "-DargLine=-Xmx1g -XX:+UseG1GC", "clean", "test"))
    if not run.aggregate() or not maven_ok:
        run.failure = True
        if not history_profile:
            return
    reconstruct = a.profile in ("unified", "everything", "round1", "round2")
    base = compile_integration(run, reconstruct)
    if not run.stage("integration-preflight", "RunnerPreflight", base, limit=60):
        return
    extra = run.mutation_environment()
    name, params = ("RunRoundOneTwoVerification", ("existing",)) if reconstruct else ("RunEngineIntegration", ())
    clean = run.stage("engine-tests", name, base, params, limit=210, extra=extra) and case_phase_passed(results, "engine-tests")
    run.failure |= not clean
    if a.profile in ("tests-only", "unified", "ultimate", "everything") or integration_only:
        run.failure |= not (run.stage("query-correctness", "RunEngineIntegration", base, ("query",), limit=120)
                            and case_phase_passed(results, "query-correctness"))
    if integration_only:
        if a.profile == "benchmarks" and not run.failure:
            run.failure |= not legacy(run, base)
        return
    if a.profile in ("tests-only", "unified", "ultimate", "everything"):
        cache_sources = [*sorted((test / "cache").glob("*.java")), test / "round6/RoundSixData.java",
                         test / "round6/RoundSixPostgresRetryChecks.java", test / "round6/RoundSixFaults.java"]
        cache = run.compile("cache", cache_sources, base)
        run.failure |= not (run.stage("cache-correctness", "RunCacheIntegration", cache, flags=("-Xms128m", "-Xmx512m", "-XX:ActiveProcessorCount=4"), limit=240)
                            and case_phase_passed(results, "cache-correctness"))
        reserved = 0
        if history_profile or extended_cache:
            operations = min(4 if verify else 2000, a.max_operations // 22)
            if operations:
                dataset = min(a.max_entities, operations, 2 if verify else 128)
                reserved = 11 * operations + 11 * dataset
                run.stage("cache-benchmark", "CacheExpirationBenchmark", cache, (min(a.max_workers, operations, 1 if verify else 10), dataset, operations), limit=100)
            else:
                (results / "cache-benchmark-cap.txt").write_text("The operation budget cannot support the cache benchmark.\n", encoding="utf-8")
                run.failure = True
        if extended_cache:
            if not everything:
                numerical = run.compile("numerical-recheck", [*sorted((test / "round7").glob("*.java")), test / "round6/RoundSixMetrics.java"], base)
                run.failure |= not (run.stage("numerical-compatibility", "RunNumericalIntegration", numerical, flags=("-Xms128m", "-Xmx512m", "-XX:ActiveProcessorCount=4"), limit=230)
                                    and test_cases_passed(results / "numerical-compatibility.log", case_roster("numerical")))
            run.stage("cache-redis-restart", "CacheExpirationExtended", cache, ("redis-restart",), limit=75, extra=run.mutation_environment())
            if a.max_entities < 1025 or a.max_operations - reserved < 2050:
                (results / "cache-extended-cap.txt").write_text("The backlog workload requires 1025 entities and a remaining budget of 2050 operations.\n", encoding="utf-8")
                run.failure = True
            else:
                reserved += 2050
                run.stage("cache-backlog", "CacheExpirationExtended", cache, ("backlog",), limit=210)
            size, workers = min(a.max_entities, 2 if verify else 2000), min(a.max_workers, 1 if verify else 10)
            if a.max_operations - reserved >= size + workers * 5:
                reserved += size + workers * 5
                run.stage("cache-snapshot-retention", "PinSnapshotRetention", cache, (size, workers), limit=165)
            run.stage("cache-defaults", "CacheExpirationExtended", cache, ("defaults", "short") if verify else ("defaults",), limit=60 if verify else 660)
            if verify and not everything:
                run.failure |= not numerical_workload_probe(run, numerical)
        if history_profile or extended_cache:
            write_csv(results / "cache-operation-budget.csv", ("configured", "reserved", "remaining"),
                      ((a.max_operations, reserved, a.max_operations - reserved),))
            a.max_operations -= reserved
            run.stage("postgres-retry-boundaries", "RoundSixPostgresRetryChecks", cache, limit=90)
    if not clean:
        run.failure = True
        if not verify and not history_profile:
            return
    if a.profile == "tests-only":
        return
    history = None
    if a.profile in ("unified", "everything", "round1", "round2", "round3", "round4"):
        history = run.compile("history", [test / "unified/RunHistoricalChecks.java", *sorted((test / "unified").glob("Unified*Shutdown*Test.java")),
                                          test / "round7/NumericalFixture.java"], base)
        run.run("historical-rosters", 45, (sys.executable, test / "unified/py/verify-rosters.py", run.root,
                                         test / "unified/csv/historical-rosters.csv", results / "unified-roster-match.csv"))
        rounds = (1, 2, 3, 4) if history_profile else (int(a.profile[-1]),)
        for number in rounds:
            run.stage(f"historical-{number}", "RunHistoricalChecks", history, (number,), limit=150, extra=extra)
        if history_profile:
            for scope in ("shutdown-resources", "shutdown-ordering"):
                for suffix in ("", "-repeat"):
                    run.stage(f"historical-{scope}{suffix}", "RunHistoricalChecks", history, (scope,), limit=90)
    if reconstruct:
        run.stage("added", "RunRoundOneTwoVerification", base, ("added",), limit=180)
    if a.profile not in ("round7", "numerical"):
        run.failure |= not legacy(run, base, reconstruction=reconstruct)
    if verify and a.profile == "unified":
        for label, commit in (("R3", R3), ("R4", R4)):
            archive = archived_classes(run, commit, base, label)
            run.failure |= archive is None or not converter_control(run, archive, history, label)
    elif a.profile in ("unified", "everything", "benchmarks", "round1", "round2", "round3", "round4", "round5"):
        run.failure |= not warm_reads(run, base, historical=a.profile not in ("round1", "round2"),
                                      probe=history if a.profile in ("unified", "everything", "round3", "round4") else None,
                                      repetitions=2 if (everything and verify) or a.profile in ("round1", "round2") else 5)
        run.failure |= not retention(run, base)
        summarize_jfr(run, base)
    if reconstruct and (not verify or everything):
        reconstructed_report(run, bounded=verify)
    if a.profile in ("unified", "numerical", "round6", "round7", "comprehensive", "extreme", "ultimate", "everything"):
        six = run.compile("round6", sorted((test / "round6").glob("*.java")), base)
        if a.profile in ("numerical", "round7"):
            run.stage("numerical-previous-tests", "RunRoundSixIntegration", six, limit=150)
        else:
            run.run("round6-guard-denial", 40, (sys.executable, test / "py/docker_backend.py", "guard-self-check"))
            allowance = (580 if everything else 302) if verify else preceding_workload_budget(results) if history_profile else 580_000
            run.failure |= not round_six(run, six, historical=a.profile in ("unified", "everything", "round6"), allowance=allowance)
            summarize_jfr(run, base, name="round6-jfr-summary")
            if history_profile:
                (results / "numerical-previous-tests.log").write_text(read(results / "round6-integrity.log"), encoding="utf-8")
        if a.profile in ("unified", "everything", "numerical", "round7"):
            seven = run.compile("round7", [*sorted((test / "round7").glob("*.java")), test / "round6/RoundSixMetrics.java"], base)
            charges = sum(int(row["charged"]) for row in csv.DictReader(read(results / "round6-operation-budget.csv").splitlines())) if everything else 2_000_000
            allowance = preceding_workload_budget(results) + charges if history_profile else 0
            run.failure |= not round_seven(run, seven, allowance=allowance)
            summarize_jfr(run, base, name="numerical-jfr-summary")


def cache_verification(results, profile, verify_execution=False):
    if profile not in ("tests-only", "unified", "ultimate", "everything"):
        return []
    phases = {row["phase"]: row["exit_code"] for row in csv.DictReader(read(results / "phases.csv").splitlines())}
    evidence = {phase: case_phase_passed(results, phase) for phase in ("query-correctness", "cache-correctness")}
    if profile != "tests-only":
        cache_log = results / "cache-benchmark.log"
        evidence.update({"cache-benchmark": bool(re.search(r"(?m)^CACHE_DISTRIBUTED,\d+,\d+,\d+$", read(cache_log))) and benchmark_passed(cache_log, 12),
                         "postgres-retry-boundaries": "Retry boundaries passed:" in read(results / "postgres-retry-boundaries.log")})
    if profile in ("ultimate", "everything"):
        defaults_marker = "SHORT_DEFAULTS" if verify_execution else "DEFAULTS"
        patterns = {"cache-redis-restart": r"^redis_restart_deadline,\d+,PASS$", "cache-backlog": r"^BACKLOG,1025,\d+$",
                    "cache-defaults": rf"^{defaults_marker},\d+,\d+,\d+$"}
        evidence.update({phase: bool(re.search(pattern, read(results / f"{phase}.log"), re.MULTILINE)) for phase, pattern in patterns.items()})
        evidence["cache-snapshot-retention"] = len(re.findall(r"(?m)^\d+,\d+,\d+,\d+,0,\d+$", read(results / "cache-snapshot-retention.log"))) == 5
        numeric_phase = "numerical-integrity" if profile == "everything" else "numerical-compatibility"
        phases["numerical-compatibility"] = phases.get(numeric_phase, "")
        evidence["numerical-compatibility"] = test_cases_passed(results / f"{numeric_phase}.log", case_roster("numerical"))
    rows = [(phase, phases.get(phase, ""), "PASS" if phases.get(phase) == "0" and found else "FAIL" if phases.get(phase) == "1" else "INCOMPLETE")
            for phase, found in evidence.items()]
    write_csv(results / "cache-verification.csv", ("phase", "exit_code", "status"), rows)
    return rows


def execution_verification(results, profile):
    phase_rows = list(csv.DictReader(read(results / "phases.csv").splitlines()))
    phases = {row["phase"]: row["exit_code"] for row in phase_rows}
    required = dict.fromkeys(("integration-compile", "integration-preflight", "cache-compile"), True)
    if profile in ("unified", "ultimate", "everything"):
        recovered = re.findall(r"(?m)^.+,1,(redis|postgres),kill-start,true,\d+,\d+,\d+,passed$", read(results / "round6-faults.log"))
        required.update({"benchmark-reads": benchmark_passed(results / "benchmark-reads.log", 6, 278),
                         "benchmark-mutations": benchmark_passed(results / "benchmark-mutations.log", 6, 24),
                         "round6-compile": True, "round6-guard-denial": True,
                         "round6-integrity": test_cases_passed(results / "round6-integrity.log", case_roster("round6")),
                         "round6-faults": Counter(recovered) == {"redis": 1, "postgres": 1},
                         "round6-network": bool(re.search(r"(?m)^.+,redis,15,\d+,\d+,passed$", read(results / "round6-network.log"))),
                         "round6-lifecycle": "final-gc" in read(results / "round6-lifecycle.log"),
                         "round6-jfr-summary": "recording,event,stack_filter," in read(results / "round6-jfr-summary.log"),
                         "numerical-increment-1": bool(re.search(r"(?m)^persistence,8,\d+,0,8,.*,verified$", read(results / "numerical-increment-1.log"))),
                         "numerical-soak": bool(re.search(r"(?m)^soak_reconciled,[\d.]+,[1-9]\d*,0,(\d+),\1$", read(results / "numerical-soak.log")))
                         and bool(re.search(r"(?m)^final-gc,", read(results / "numerical-soak.log")))})
        plans = {row["phase"]: row for row in csv.DictReader(read(results / "round6-plan.csv").splitlines()) if row["status"] == "exit-0"}
        workloads = []
        if profile in ("unified", "everything"):
            workloads.extend((*ROUND_SIX_HISTORICAL, ("jvms-2", "read", "distributed")))
        if profile in ("ultimate", "everything"):
            workloads.extend(ROUND_SIX_ADVANCED)
            workloads.extend((phase, "read", "distributed") for phase in ("payload-4096", "workers-1-1", "workers-2-1", "entities-4", "scale-jvms-2" if profile == "everything" else "jvms-2"))
            workloads.extend((phase, workload, "distributed") for phase, workload in (("zmixed", "mixed"), ("distributed-group-1", "group"), ("distributed-group-2", "group")))
            caps = {row["phase"] for row in csv.DictReader(read(results / "round6-plan.csv").splitlines()) if row["status"] == "capped"}
            required["r6-workers-1-1"] = {"workers-10", "entities-2000", "jvms-5"} <= caps
        workloads.extend((("budget-boundary", "read", "distributed"), ("soak", "mixed", "distributed")))
        for phase, workload, tier in workloads:
            row = plans.get(phase)
            name = "r6-" + phase
            required[name] = bool(required.get(name, True) and row and (row["workload"], row["tier"]) == (workload, tier)
                                  and round_six_sample(results, tuple(row.values())[:-1], phase in ("soak", "soak-smoke"))[0])
        boundary = read(results / "r6-budget-boundary.log")
        required["r6-budget-boundary"] &= bool(re.search(r"(?m)^read,distributed,.*,budget$", boundary))
        soak = read(results / "r6-soak.log")
        required["r6-soak"] &= bool(re.search(r"(?m)^mixed,distributed,.*,duration$", soak)) and "redis_sentinel_expired,true" in soak
    if profile == "ultimate":
        required["numerical-recheck-compile"] = True
    if profile in ("unified", "everything"):
        required.update({"history-compile": True, "historical-rosters": bool(read(results / "unified-roster-match.csv")),
                         "archive-R3-classes-compile": True, "archive-R4-classes-compile": True,
                         "archived-R3-converter": converter_control_passed(results / "archived-R3-converter.log", "R3"),
                         "archived-R4-converter": converter_control_passed(results / "archived-R4-converter.log", "R4"),
                         "added": test_cases_passed(results / "added.log", case_roster("added")),
                         "round7-compile": True, "numerical-integrity": test_cases_passed(results / "numerical-integrity.log", case_roster("numerical")),
                         "numerical-lifecycle": len(re.findall(r"(?m)^churn,\d+,0,0,0,false,0$", read(results / "numerical-lifecycle.log"))) == 20,
                         "numerical-outages": set(re.findall(r"(?m)^(redis|postgres),true,3,\d+,\d+,\d+,passed$", read(results / "numerical-outages.log"))) == {"redis", "postgres"}})
        for scope in ("1", "2", "3", "4"):
            phase = f"historical-{scope}"
            log = results / f"{phase}.log"
            cases = case_roster(scope) + (case_roster("3") if scope == "4" else Counter())
            actual = Counter(re.findall(rf"(?m)^historical_case,{scope},([^,]+),([^,]+),SUCCESSFUL$", read(log)))
            required[phase] = actual == cases and junit_passed(log, cases.total())
        for scope, count in (("resources", 1), ("ordering", 2)):
            for suffix in ("", "-repeat"):
                phase = f"historical-shutdown-{scope}{suffix}"
                required[phase] = junit_passed(results / f"{phase}.log", count)
    if profile == "everything":
        warm_rows = list(csv.DictReader(read(results / "warm-run-order.csv").splitlines()))
        warm_identities = {(row["revision"], row["workers"], row["run"]) for row in warm_rows}
        expected_warm = {(revision, str(workers), str(repetition)) for revision in ("target", "R3", "R4") for workers in (1, 1000) for repetition in (1, 2)}
        for row in warm_rows:
            phase = row["phase"]
            log = read(results / f"{phase}.log")
            required[phase] = ((results / row["jfr"]).is_file() and len(re.findall(r"(?m)^(warm-up|measured),", log)) == 2)
        required["retention"] = (len(warm_rows) == 12 and warm_identities == expected_warm
                                 and bool(re.search(r"(?m)^Verified 8 persistent entities and [1-9]\d* committed increments$", read(results / "retention.log"))))
        required["jfr-summary"] = "recording,event,stack_filter," in read(results / "jfr-summary.log")
        required["reconstructed-report"] = bool(read(results / "reconstructed/criterion-results.csv"))
        required["benchmark-reads-diagnostic"] = benchmark_passed(results / "benchmark-reads-diagnostic.log", 6, 278)
        for mode in ("update", "increment", "decrement", "buffer-increment", "buffer-decrement", "buffer-mixed", "buffer-active"):
            phase = f"numerical-{mode}-1"
            required[phase] = bool(re.search(r"(?m)^persistence,8,\d+,0,8,.*,verified$", read(results / f"{phase}.log")))
        for sample in ("increment-10", "buffer-active-10", "workers-1", "volume-1000000", "volume-10000000"):
            phase = f"numerical-{sample}"
            required[phase] = bool(re.search(r"(?m)^persistence,8,\d+,0,8,.*,verified$", read(results / f"{phase}.log")))
        for sample in ("minecraft-4-1", "website-4", "website-8"):
            phase = f"numerical-{sample}"
            required[phase] = bool(re.search(r"(?m)^(minecraft|website),", read(results / f"{phase}.log")))
        required["numerical-admission"] = "Completed 8 isolated admission measurements." in read(results / "numerical-admission.log")
        required["numerical-jfr-summary"] = all((results / "profiling" / f"numerical-{sample}.jfr").is_file() for sample in ("increment-10", "buffer-active-10"))
    rows = [(phase, phases.get(phase, ""), "PASS" if evidence and phases.get(phase) == ("1" if phase == "archived-R3-converter" else "0") else "INCOMPLETE")
            for phase, evidence in required.items()]
    write_csv(results / "execution-verification.csv", ("phase", "exit_code", "status"), rows)
    return len(phase_rows) == len(phases) and all(status == "PASS" for _, _, status in rows)


def everything_full_coverage(results):
    phase_rows = list(csv.DictReader(read(results / "phases.csv").splitlines()))
    phases = {row["phase"]: row["exit_code"] for row in phase_rows}
    warm = list(csv.DictReader(read(results / "warm-run-order.csv").splitlines()))
    expected_warm = {(label, str(workers), str(repeat)) for label in ("target", "R3", "R4") for workers in (1, 1000) for repeat in range(1, 6)}
    warm_ok = len(warm) == len(expected_warm) and {(row["revision"], row["workers"], row["run"]) for row in warm} == expected_warm
    for row in warm:
        suffix = "" if row["revision"] == "target" else "-" + row["revision"]
        name = f"warm-{row['workers']}-{row['run']}{suffix}"
        log = read(results / f"{name}.log")
        warm_ok &= (row["phase"] == name and phases.get(name) == "0" and row["jfr"] == f"profiling/{name}.jfr"
                    and (results / row["jfr"]).is_file() and len(re.findall(r"(?m)^(warm-up|measured),", log)) == 2)
    admission = list(csv.DictReader(read(results / "numerical-admission-lock.csv").splitlines()))
    pairs = {(row["keys"], row["workers"], row["pair"], row["variant"]) for row in admission}
    expected_pairs = {(key, str(workers), str(pair), variant) for key in ("hot", "disjoint") for workers in (1, 10, 100)
                      for pair in range(1, 6) for variant in ("production", "no-read-lock-control")}
    simulations = list(csv.DictReader(read(results / "numerical-simulations.csv").splitlines()))
    successful_simulations = {row["sample"] for row in simulations if row["metric"] == "calls" and
                              int(row["attempted"]) > 0 and row["attempted"] == row["successful"] and row["failed"] == "0"}
    expected_simulations = {f"numerical-minecraft-{size}-{delay}" for size in (200, 1000, 10000) for delay in (50, 1)}
    expected_simulations.update(f"numerical-website-{size}" for size in (200, 10000, 100000))
    checks = {
        "phase identity": len(phase_rows) == len(phases),
        "original independent read replay": phases.get("benchmark-reads-diagnostic") == "0" and
            benchmark_passed(results / "benchmark-reads-diagnostic.log", 24, 556_000),
        "historical controlled warm comparisons": warm_ok,
        "reconstructed Round One and Two": phases.get("reconstructed-report") == "0" and bool(read(results / "reconstructed/criterion-results.csv")),
        "numerical admission comparison": phases.get("numerical-admission") == "0" and len(admission) == 60 and pairs == expected_pairs,
        "numerical simulations": expected_simulations <= successful_simulations and all(phases.get(name) == "0" for name in expected_simulations),
    }
    write_csv(results / "everything-full-coverage.csv", ("requirement", "status"),
              ((name, "PASS" if passed else "INCOMPLETE") for name, passed in checks.items()))
    return all(checks.values())


def reports(test, results, profile, soak_seconds, verify_execution=False):
    cache_rows = cache_verification(results, profile, verify_execution)
    mode = "tests-only" if verify_execution else "full" if profile in ("benchmarks", "round5") else profile
    commands = [("baseline", (test / "py/report.py", results, mode))]
    if profile in ("round6", "comprehensive", "extreme", "ultimate", "unified", "everything"):
        commands.append(("round6", (test / "round6/py/report.py", results, profile, 5 if verify_execution else soak_seconds,
                                    *(("--verify-execution",) if verify_execution else ()))))
    if profile in ("round7", "numerical", "unified", "everything"):
        commands.append(("round7", (test / "round7/py/report.py", results, 5 if verify_execution else soak_seconds)))
    if profile in ("unified", "everything"):
        commands.append(("unified", (test / "unified/py/report.py", results, profile)))
    artifacts = {"round6": "round6-verification-gate.csv", "round7": "numerical-verification-gate.csv", "unified": "unified-round-scores.csv"}
    failed = False
    for section, command in commands:
        log = results / f"report-{section}.log"
        try:
            with log.open("w", encoding="utf-8") as output:
                code = subprocess.run([sys.executable, "-B", *map(str, command)], timeout=100, stdout=output, stderr=subprocess.STDOUT,
                                      env=os.environ | {"PYTHONIOENCODING": "utf-8"}).returncode
        except (OSError, subprocess.TimeoutExpired) as error:
            with (results / "report-errors.txt").open("a", encoding="utf-8") as out:
                print(f"{command[0]}: {error}", file=out)
            code = 2
        if section in artifacts:
            failed |= not (results / artifacts[section]).is_file() or "Traceback (most recent call last)" in read(log)
        if section == "baseline" and len(commands) > 1:
            for name in ("summary.txt", "chatgpt-evidence.txt"):
                (results / ("baseline-" + name)).write_text(read(results / name), encoding="utf-8")
        if section == "round6":
            for name in ("summary.txt", "chatgpt-evidence.txt"):
                path = results / name
                section_text = read(path)
                (results / ("round6-" + name)).write_text(section_text, encoding="utf-8")
                path.write_text(read(results / ("baseline-" + name)) + "\n" + section_text, encoding="utf-8")
        if profile == "round6" and section == "round6":
            continue  # Standalone historical replay has no full-soak gate.
        if verify_execution and section == "round6":
            soak_rows = list(csv.DictReader(read(results / "round6-bounded-soak-status.csv").splitlines()))
            failed |= code != 1 or len(soak_rows) != 1 or soak_rows[0].get("status") != "PASS"
        elif verify_execution and section != "baseline":
            failed |= code != 1
        else:
            failed |= code != 0
    if cache_rows:
        junit_log = read(results / "cache-correctness.log")
        checkout_rows = re.findall(r"^group_pool_borrows,(\d+),(\d+),(\d+)$", junit_log, re.MULTILINE)
        write_csv(results / "cache-group-checkouts.csv", ("matches", "postgres_only_checkouts", "all_tiers_checkouts"), checkout_rows)
        bulk_rows = re.findall(r"^group_bulk_batches,(\d+),(\d+),(\d+),(\d+)$", junit_log, re.MULTILINE)
        write_csv(results / "cache-group-memory.csv", ("matches", "postgres_checkouts", "redis_hmget", "redis_hget"), bulk_rows)
        counts = dict((status, int(count)) for count, status in re.findall(r"\[\s*(\d+)\s+tests?\s+(found|successful|failed|skipped|aborted)\s*\]", junit_log))
        if len(counts) == 5:
            write_csv(results / "cache-test-counts.csv", ("found", "passed", "failed", "skipped", "aborted"),
                      ([counts[key] for key in ("found", "successful", "failed", "skipped", "aborted")],))
        for name in ("summary.txt", "chatgpt-evidence.txt"):
            with (results / name).open("a", encoding="utf-8") as out:
                for phase, _, status in cache_rows:
                    print(f"{phase}: {status}", file=out)
                if len(counts) == 5:
                    print(f"Cache tests: {counts['successful']} passed, {counts['failed']} failed, {counts['skipped']} skipped, {counts['aborted']} aborted", file=out)
        failed |= any(status != "PASS" for _, _, status in cache_rows)
    if verify_execution:
        failed |= not execution_verification(results, profile)
        cleanup = [line for line in read(results / "audit.txt").splitlines() if line.startswith("container_cleanup_failed=")]
        failed |= cleanup != ["container_cleanup_failed=0"]
        with (results / "summary.txt").open("a", encoding="utf-8") as out:
            print(f"{profile}: execution verification only. Full campaign workloads and scoring were omitted.", file=out)
    if profile == "everything":
        if not verify_execution:
            failed |= not everything_full_coverage(results)
            for name in ("baseline-full-verification.csv", "round6-verification-gate.csv", "numerical-verification-gate.csv"):
                rows = list(csv.DictReader(read(results / name).splitlines()))
                failed |= len(rows) != 1 or rows[0].get("status") != "PASS"
            scores = list(csv.DictReader(read(results / "unified-round-scores.csv").splitlines()))
            failed |= len(scores) != 8 or scores[-1].get("verdict") != "PASS WITHIN TESTED SCOPE"
        phase_rows = list(csv.DictReader(read(results / "phases.csv").splitlines()))
        phase_failed = any(row["exit_code"] not in (("1",) if row["phase"] == "archived-R3-converter" else ("0", "124", "125"))
                           for row in phase_rows)
        verdict = ("FAIL" if phase_failed or "container_cleanup_failed=1" in read(results / "audit.txt").splitlines() else "INCOMPLETE") if failed else "BOUNDED PASS" if verify_execution else "PASS"
        write_csv(results / "everything-verification-gate.csv", ("status", "scope"), ((verdict, "bounded" if verify_execution else "full"),))
        scores = {row["round"]: row["current_score"] for row in csv.DictReader(read(results / "unified-round-scores.csv").splitlines())}
        summary = [f"Everything campaign: {verdict}"]
        for name in (*map(str, range(1, 8)), "Combined"):
            label, denominator = ("Combined historical score", 700) if name == "Combined" else (f"Round {name}", 100)
            value = "UNVERIFIED" if verify_execution else scores.get(name, "INCOMPLETE")
            summary.append(f"{label}: {value}/{denominator}")
        summary += ["Extended technical rubrics: round6-summary.txt, technical-scores.csv, numerical-scores.csv.",
                    "Module and suite evidence: module-scores.csv, unified-test-counts.csv.",
                    "Workload evidence: phases.csv, benchmark-results.csv, numerical-persistence.csv, numerical-simulations.csv, round6-plan.csv.",
                    "Safeguards and cleanup: safeguards.txt, audit.txt, resource-usage.csv."]
        for name in ("summary.txt", "chatgpt-evidence.txt"):
            with (results / name).open("a", encoding="utf-8") as output:
                output.write("\n" + "\n".join(summary) + "\n")
    return int(failed)


def main():
    parser = argparse.ArgumentParser(description="Shared Foundation Database campaign")
    add_options(parser)
    for key in ("root", "results", "work"):
        parser.add_argument("--" + key, type=Path, required=key != "work")
    parser.add_argument("--commit", default="working-tree")
    parser.add_argument("--maven-repo", type=Path)
    parser.add_argument("--maven-settings", type=Path)
    parser.add_argument("--reports-only", action="store_true")
    parser.add_argument("--redact-only", action="store_true")
    parser.add_argument("--check-plan", action="store_true")
    args = parser.parse_args()
    try:
        set_options(args)
    except ValueError as error:
        parser.error(str(error))
    if args.redact_only:
        redact(args.results)
        return 0
    if args.check_plan:
        test = args.root / "Database/Database-Engine/src/test"
        required = ("integration/RunnerPreflight.java", "integration/RunDatabaseBenchmark.java", "integration/RunMutationBenchmark.java",
                    "integration/RunEngineIntegration.java", "integration/EntityQueryIntegrationTest.java", "cache/RunCacheIntegration.java",
                    "round5/RoundFiveWarmReads.java", "round5/RoundFiveRetention.java", "round6/RunRoundSixIntegration.java",
                    "round6/py/report.py", "round7/RunNumericalIntegration.java", "round7/py/report.py", "round7/py/admission-comparison.py",
                    "unified/RunHistoricalChecks.java", "unified/py/report.py", "unified/py/score-round-one-two.py",
                    "unified/csv/round-one-two-criteria.csv", "unified/csv/current-executable-cases.csv",
                    "unified/csv/historical-rosters.csv", "round6/etc/docker-guard.sh",
                    "py/docker_backend.py", "py/jdk_metadata.py")
        missing = [source for source in required if not (test / source).is_file()]
        if missing:
            parser.error("Missing shared campaign files: " + ", ".join(missing))
        roster = list(csv.DictReader(read(CASE_ROSTER).splitlines()))
        identities = {(row["scope"], row["class"], row["method"]) for row in roster}
        if len(identities) != len(roster) or any(int(row["invocations"]) <= 0 for row in roster) or not {
                "reactor", "engine", "query", "cache", "added", "round6", "numerical", "shutdown", "1", "2", "3", "4"
        } <= {row["scope"] for row in roster}:
            parser.error("Current case roster is missing a required suite or contains invalid case counts")
        print(f"Shared profile {args.profile} and source paths validated.")
        return 0
    if args.reports_only:
        code = reports(args.root / "Database/Database-Engine/src/test", args.results, args.profile, args.soak_seconds, args.verify_execution)
        redact(args.results)
        return code
    if args.work is None:
        parser.error("--work is required to execute workloads")
    run = Campaign(args)
    run_campaign(run)
    return int(run.failure)


if __name__ == "__main__":
    sys.exit(main())
