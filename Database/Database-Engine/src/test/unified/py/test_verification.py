import argparse
import csv
import hashlib
import importlib.util
import runpy
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch


HERE = Path(__file__).resolve().parent
TEST = HERE.parents[1]
sys.path.insert(0, str(TEST / "py"))

from campaign_runtime import append_csv, case_roster, write_csv
from campaign_workloads import round_six
from campaign import add_options, reports, set_options


def load(filename, name):
    spec = importlib.util.spec_from_file_location(name, filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


verify = load(HERE / "verify-rosters.py", "verify_rosters").verify
FIELDS = ("workload", "tiers", "dataset", "workers", "jvm_index", "jvms", "seconds", "warmup_calls", "budget",
          "attempted", "successful", "failed", "ops_sec", "mean_ms", "p50_ms", "p90_ms", "p95_ms", "p99_ms",
          "p999_ms", "max_ms", "cpu_ns_per_call", "bytes_per_call", "heap_peak_bytes", "nonheap_peak_bytes",
          "gc_count", "gc_ms", "stop_reason")


def rows(path):
    with path.open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream))


class VerificationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def test_roster_normalizes_line_endings_and_requires_unique_exact_content(self):
        original = b"class Case {}\n"
        expected = hashlib.sha256(original).hexdigest()
        module = Path("Database/Database-Engine/src/test")
        paths = [module / group / "Case.java" for group in ("original", "moved", "duplicate")]
        manifest = self.root / "manifest.csv"
        output = self.root / "roster.csv"
        write_csv(manifest, ("round", "path", "normalized_sha256"), ((3, str(paths[0]).replace("/", "\\"), expected),))

        def save(path, content):
            (self.root / path).parent.mkdir(parents=True, exist_ok=True)
            (self.root / path).write_bytes(content)

        def status(expected_status, matched):
            verify(self.root, manifest, output)
            row = rows(output)[0]
            self.assertEqual(expected_status, row["status"])
            self.assertEqual(str(matched).lower(), row["matches"])

        status("missing", False)
        save(paths[1], original.replace(b"\n", b"\r\n"))
        status("relocated", True)
        save(paths[2], original)
        status("ambiguous", False)
        save(paths[0], b"class Case { int changed; }\n")
        status("changed", False)
        save(paths[0], original.replace(b"\n", b"\r\n"))
        status("exact", True)
        (self.root / paths[0]).unlink()
        (self.root / paths[2]).unlink()
        save(paths[1], b"class Case { int changed; }\n")
        status("relocated-changed", False)

    def run_historical_plan(self, profile, budget, remaining, preparation_failed=False):
        runtime = self.root / f"{profile}-{budget}-{remaining}-{preparation_failed}"
        runtime.mkdir()
        work = runtime / "work"
        work.mkdir()
        profiling = runtime / "profiling"
        profiling.mkdir()
        write_csv(runtime / "phases.csv", ("phase", "exit_code", "elapsed_seconds"))
        parser = argparse.ArgumentParser()
        add_options(parser)
        args = set_options(parser.parse_args(("--profile", profile, "--max-operations", str(budget), "--max-workers", "1000", "--max-entities", "2000")))
        run = SimpleNamespace(args=args,
                              results=runtime, root=runtime, work=work, profiling=profiling, deadline=time.monotonic() + remaining,
                              safe=lambda _: True, mutation_environment=lambda: {}, stage=lambda *args, **kwargs: True,
                              java_command=lambda _name, _cp, arguments, _flags: arguments, environment={}, process_options={}, failure=preparation_failed)

        with patch("campaign_workloads.subprocess.Popen", return_value=SimpleNamespace(poll=lambda: 0)), \
             patch("campaign_workloads.round_six_sample", return_value=(True, 1)), patch("campaign_workloads.stop"):
            passed = round_six(run, "classpath", historical=True)
        return passed, {row["phase"]: row for row in rows(runtime / "round6-plan.csv")}

    def test_unified_schedules_duration_alongside_historical_smoke(self):
        passed, plan = self.run_historical_plan("unified", 185_000_000, 1000)
        self.assertTrue(passed)
        self.assertEqual("4", plan["soak-smoke"]["target_seconds"])
        self.assertEqual("180", plan["soak"]["target_seconds"])
        self.assertEqual("exit-0", plan["soak"]["status"])
        self.assertGreater(int(plan["soak"]["budget"]), 90_000)
        passed, plan = self.run_historical_plan("unified", 185_000_000, 1000, preparation_failed=True)
        self.assertFalse(passed)
        self.assertEqual("preparation-failed", plan["soak"]["status"])

    def test_historical_only_budget_cutoff_and_deadline(self):
        passed, plan = self.run_historical_plan("round6", 3_000_000, 1000)
        self.assertTrue(passed)
        self.assertNotIn("soak", plan)
        passed, plan = self.run_historical_plan("unified", 90_000, 1000)
        self.assertFalse(passed)
        self.assertEqual("operation-budget", plan["soak"]["status"])
        passed, plan = self.run_historical_plan("unified", 185_000_000, 120)
        self.assertFalse(passed)
        self.assertEqual("campaign-deadline", plan["soak"]["status"])

    def test_report_preserves_smoke_and_requires_duration_and_reconciliation(self):
        phase_path = self.root / "phases.csv"
        columns = ("phase", "exit_code", "elapsed_seconds")
        write_csv(phase_path, columns, (("r6-soak-smoke", 0, 4),))
        plan = self.root / "round6-plan.csv"
        write_csv(plan, ("phase", "workload", "tier", "entities", "workers", "jvms", "gc", "budget", "target_seconds", "status"),
                  (("soak", "mixed", "distributed", 24, 4, 1, "G1GC", 100, 180, "exit-0"),))

        def result(phase, seconds, stop, reconciled=False):
            folder = self.root / "samples" / phase
            folder.mkdir(parents=True, exist_ok=True)
            log = folder / "jvm-0.log"
            calls = 100 if stop == "budget" else 25
            values = ("mixed", "distributed", 24, 4, 1, 1, seconds, 1, 100, calls, calls) + (0,) * 15 + (stop,)
            write_csv(log, FIELDS, (values,))
            if reconciled:
                with log.open("a", encoding="utf-8") as stream:
                    stream.write(f"authority_reconciled,POSTGRES,24,5,{calls}\nredis_cache_reconciled,23,24\nAuthority reconciliation passed: 24 durable entities and 5 committed increments\n")
                write_csv(folder / "jvm-0-memory.csv", ("checkpoint", "completed", "heap_used"),
                          (("initial-gc", 0, 1000), ("drained", calls, 1500), ("final-gc", calls, 1010)))
                profiling = self.root / "profiling"
                profiling.mkdir(exist_ok=True)
                (profiling / f"{phase}-jvm-0.jfr").touch()

        result("soak-smoke", 4, "duration")

        def report(status):
            process = subprocess.run([sys.executable, "-B", str(TEST / "round6/py/report.py"), str(self.root), "unified", "180"],
                                     check=False, capture_output=True, text=True, timeout=30)
            self.assertFalse(process.stderr, process.stderr)
            self.assertEqual(status, rows(self.root / "round6-soak-status.csv")[0]["status"])

        report("INCOMPLETE")
        self.assertEqual([], rows(self.root / "soak-results.csv"))
        append_csv(phase_path, ("r6-soak", 0, 181))
        result("soak", 180, "duration")
        report("INCOMPLETE")
        result("soak", 180, "budget", reconciled=True)
        report("INCOMPLETE")
        result("soak", 179.99, "duration", reconciled=True)
        report("INCOMPLETE")
        result("soak", 180, "duration", reconciled=True)
        report("PASS")
        self.assertEqual(["soak"], [row["phase"] for row in rows(self.root / "soak-results.csv")])
        write_csv(phase_path, columns, (("r6-soak-smoke", 0, 4), ("r6-soak", 125, 181)))
        report("INCOMPLETE")
        write_csv(phase_path, columns, (("r6-soak-smoke", 0, 4), ("r6-soak", 1, 181)))
        report("FAIL")

    def test_unified_propagates_round_six_gate_failure(self):
        def reporter(command, **kwargs):
            report = Path(command[2])
            if report == TEST / "round6/py/report.py":
                write_csv(self.root / "round6-verification-gate.csv", ("status",), (("INCOMPLETE",),))
                return SimpleNamespace(returncode=1)
            if report == HERE / "report.py":
                write_csv(self.root / "unified-round-scores.csv", ("round", "verdict"), (("Combined", "INCOMPLETE"),))
            if report == TEST / "round7/py/report.py":
                write_csv(self.root / "numerical-verification-gate.csv", ("status",), (("PASS",),))
            return SimpleNamespace(returncode=0)

        with patch("campaign.subprocess.run", side_effect=reporter):
            self.assertEqual(1, reports(TEST, self.root, "unified", 180))
            self.assertEqual(0, reports(TEST, self.root, "round6", 180))

    def test_reconstruction_requires_both_current_memory_invocations(self):
        scorer = load(HERE / "score-round-one-two.py", "reconstruction")
        report = self.root / "reconstructed"
        log = self.root / "existing.log"
        current = "memoryReservationFollowsItsRedisPayload"
        former = "liveOwnerKeepsMemoryReservationEvenWhenItsRedisPayloadIsMissing"
        archived = (TEST / "unified/round-one-two/etc/inputs/existing.log").read_text(encoding="utf-8")
        archived = [line for line in archived.splitlines() if line.startswith("round12_case,")]
        memory_cases = [line.replace(former, current) for line in archived if f",{former}," in line]
        self.assertEqual(2, len(memory_cases))
        other_cases = [line for line in archived if f",{former}," not in line]
        for cases, expected in ((memory_cases, "passed"), (memory_cases[:1], "unmet"),
                                ([line.replace(current, former) for line in memory_cases], "unmet")):
            with self.subTest(cases=cases):
                log.write_text("\n".join(other_cases + cases), encoding="utf-8")
                with patch("builtins.print"):
                    scorer.score(self.root, report)
                criteria = rows(report / "criterion-results.csv")
                self.assertEqual([expected, expected], [row["status"] for row in criteria if row["criterion"] == "Crash recovery"])

    def test_round_five_gate_is_independent_of_other_rounds(self):
        archived = TEST / "unified/round-one-two/etc/inputs"
        (self.root / "benchmark-reads.log").write_bytes((archived / "legacy-reads-diagnostic.log").read_bytes())
        (self.root / "benchmark-mutations.log").write_bytes((archived / "legacy-mutations.log").read_bytes())
        order, measurements = {}, {}
        names = ("execution_order", "revision", "commit", "workers", "run", "phase", "jfr")
        for row in rows(TEST / "unified/refactor/csv/warm-read-raw.csv"):
            phase = row["phase"]
            order[phase] = {name: row.pop(name) for name in names}
            measurements.setdefault(phase, []).append(row)
        for phase, entry in order.items():
            batch = measurements[phase]
            write_csv(self.root / f"{phase}.log", batch[0].keys(), (tuple(row.values()) for row in batch))
            recording = self.root / entry["jfr"]
            recording.parent.mkdir(exist_ok=True)
            recording.touch()
        write_csv(self.root / "warm-run-order.csv", next(iter(order.values())).keys(), (tuple(row.values()) for row in order.values()))
        phases = {phase: 0 for phase in (*order, "benchmark-reads", "benchmark-mutations", "retention", "jfr-summary")}
        phases.update({"reconstructed-report": 1, "campaign": 1})
        for local_status, expected in ((0, "PASS"), (1, "INCOMPLETE")):
            phases["retention"] = local_status
            write_csv(self.root / "phases.csv", ("phase", "exit_code"), phases.items())
            script = TEST / "py/report.py"
            with patch("campaign_runtime.baseline_passed", return_value=True), patch("campaign_runtime.current_features_passed", return_value=True), \
                 patch.object(sys, "argv", [str(script), str(self.root), "everything"]), patch("builtins.print"), self.assertRaises(SystemExit) as result:
                runpy.run_path(str(script), run_name="__main__")
            self.assertEqual(1, result.exception.code)
            self.assertEqual(expected, rows(self.root / "baseline-full-verification.csv")[0]["status"])

    def test_numerical_gate_attributes_only_numerical_phase_failures_in_combined_profiles(self):
        script = TEST / "round7/py/report.py"
        for local_status, expected in ((0, "UNVERIFIED"), (1, "FAILED")):
            write_csv(self.root / "phases.csv", ("phase", "exit_code"), (("campaign", 1), ("reconstructed-report", 1), ("numerical-integrity", local_status)))
            process = subprocess.run([sys.executable, "-B", str(script), str(self.root), "5", "everything"], capture_output=True, text=True, timeout=30)
            self.assertEqual(1, process.returncode, process.stderr)
            self.assertEqual(expected, rows(self.root / "numerical-verification-gate.csv")[0]["status"])

    def test_numerical_soak_requires_duration_and_a_drained_final_checkpoint(self):
        script = TEST / "round7/py/report.py"
        write_csv(self.root / "phases.csv", ("phase", "exit_code"), (("numerical-soak", 0),))
        for seconds, submitted, pending, failed, credited in ((5, 1000, 0, 0, True), (4.99, 1000, 0, 0, False),
                                                               (5, 999, 0, 0, False), (5, 0, 1000, 0, False), (5, 1000, 0, 1, False)):
            with self.subTest(seconds=seconds, submitted=submitted, pending=pending, failed=failed):
                (self.root / "numerical-soak.log").write_text(
                    "phase,seconds,submitted,pending,failed,used_heap,committed_heap,nonheap,platform_threads,gc_count,gc_ms\n"
                    "initial-gc,0,0,0,0,1000,1000,1000,4,1,1\n"
                    f"final-gc,5,{submitted},{pending},{failed},1000,1000,1000,4,2,2\n"
                    f"soak_reconciled,{seconds},1000,0,580,580\n", encoding="utf-8")
                process = subprocess.run([sys.executable, "-B", str(script), str(self.root), "5", "everything"], capture_output=True, text=True, timeout=30)
                self.assertEqual(1, process.returncode, process.stderr)
                report = (self.root / "numerical-verification-report.md").read_text(encoding="utf-8")
                self.assertIn(f"Steady-state soak: {'reconciled' if credited else 'unverified'}", report)

    def test_current_technical_scores_separate_rosters_and_require_independent_evidence(self):
        reporter = load(HERE / "report.py", "unified_report")
        found = {"engine-tests": 48, "numerical-previous-tests": 5, "numerical-integrity": 41, "historical-1": 5, "historical-2": 4,
                 "historical-3": 41, "historical-4": 44, "historical-shutdown-resources": 1, "historical-shutdown-resources-repeat": 1,
                 "historical-shutdown-ordering": 2, "historical-shutdown-ordering-repeat": 2, "archived-R4-converter": 6,
                 "query-correctness": case_roster("query").total(), "cache-correctness": case_roster("cache").total(), "added": 16}
        criteria = rows(reporter.CRITERIA / "round-one-two-criteria.csv")
        cases = rows(reporter.CRITERIA / "current-executable-cases.csv")
        affirmed = [{**row, "status": "passed", "unmet_requirements": ""} for row in criteria]
        phases = list(found) + ["maven-tests", "benchmark-reads", "benchmark-mutations", "reconstructed-report",
                                "numerical-lifecycle", "numerical-outages", "numerical-soak", "numerical-jfr-summary"]
        inputs = {
            "surefire.csv": [{"module": "Database-API", "tests": case_roster("reactor").total()}],
            "reactor-cases.csv": [{**row, "status": "passed"} for row in cases if row["scope"] == "reactor" for _ in range(int(row["invocations"]))],
            "current-executable-cases.csv": cases,
            "round-one-two-criteria.csv": criteria,
            "criterion-results.csv": affirmed,
            "phases.csv": [{"phase": phase, "exit_code": "0"} for phase in phases] + [{"phase": "archived-R3-converter", "exit_code": "1"}],
            "cache-verification.csv": [{"phase": phase, "status": "PASS"} for phase in ("query-correctness", "cache-correctness", "cache-benchmark", "postgres-retry-boundaries")],
            "lifecycle-retention.csv": [{"checkpoint": "closed", "redis_clients": "0", "pg_sessions": "0", "lease_queue": "0"}] * 10,
            "memory-retention.csv": [{"checkpoint": name, "local_entities": "0", "local_unique_keys": "0", "local_group_keys": "0",
                                       "key_lock_entries": "0", "in_flight_entries": "0"}
                                      for name in ("steady-initial-forced-gc", "steady-end-forced-gc", *["cycle-cleanup"] * 20)],
            "numerical-scores.csv": [{"criterion": name, "points": "10"} for name in (
                "Shutdown admission", "Scheduler, direct registration and cleanup", "Concurrent mutation accounting", *map(str, range(7)))],
            "numerical-persistence.csv": [{"verified_calls": 3_258_373, "result": "verified"}] * 35
                                          + [{"verified_calls": 3_258_385, "result": "verified"}],
        }
        logs = {"retention.log": "Verified 2000 persistent entities", "round6-lifecycle.log": "final-gc", "audit.txt": "container_cleanup_failed=0",
                "historical-shutdown-resources.log": "closed-holder-resources,attempts=3,postgres_table=false,redis_subscriptions=0",
                "historical-shutdown-resources-repeat.log": "closed-holder-resources,attempts=3,postgres_table=false,redis_subscriptions=0",
                "round6-faults.log": "2026,1,postgres,kill-start,true,1,1,1,passed\n2026,1,redis,kill-start,true,1,1,1,passed",
                "round6-network.log": "2026,redis,1,1,1,passed",
                "archived-R3-converter.log": "localUniqueIndexUsesTheSameConverterEqualityAsLookups,FAILED\nunchangedConvertedSnapshotAllowsRecoveryWithoutReplayingUpdate,FAILED"}
        for number in ("1", "2", "3", "4"):
            accepted = {"3", "4"} if number == "4" else {number}
            logs[f"historical-{number}.log"] = "\n".join(
                f"historical_case,{number},{row['class']},{row['method']},SUCCESSFUL"
                for row in cases if row["scope"] in accepted for _ in range(int(row["invocations"])))

        def junit(_, name):
            return [6, 4, 2, 0, 0] if name == "archived-R3-converter" else [found[name], found[name], 0, 0, 0]

        with patch.object(reporter, "csv_rows", side_effect=lambda path: inputs.get(path.name, [])), \
             patch.object(reporter, "read", side_effect=lambda path: logs.get(path.name, "")), \
             patch.object(reporter, "junit", side_effect=junit), \
             patch.object(reporter, "baseline_passed", return_value=True), \
             patch.object(reporter, "legacy", return_value=[{"attempts": 12_000, "errors": 0}] * 47 + [{"attempts": 16_000, "errors": 0}]), \
             patch.object(reporter, "warm", return_value=[{"classification": "measured", "workers": workers, "failed": 0} for workers in ("1", "1000") for _ in range(5)]), \
             patch.object(reporter, "round6", return_value=[{"failed": 0}] * 16), patch("builtins.print"):
            def run(expected_score, exit_code):
                self.assertEqual(exit_code, reporter.main(self.root))
                self.assertEqual(expected_score, rows(self.root / "unified-round-scores.csv")[-1]["current_score"])

            inputs["round6-soak-status.csv"] = [{"status": "PASS", "reason": "duration verified"}]
            for filename in ("baseline-full-verification.csv", "round6-verification-gate.csv", "numerical-verification-gate.csv"):
                inputs[filename] = [{"status": "PASS"}]
            inputs["unified-roster-match.csv"] = [{"round": number, "path": str(i), "matches": "true"}
                                                  for number, count in (("3", 35), ("4", 36)) for i in range(count)]
            run("700.0", 0)
            current = inputs["cache-verification.csv"].pop()
            self.assertEqual(1, reporter.main(self.root))
            self.assertNotEqual("700.0", rows(self.root / "unified-round-scores.csv")[-1]["current_score"])
            inputs["cache-verification.csv"].append(current)
            for row in inputs["unified-roster-match.csv"]:
                if int(row["path"]) < 7:
                    row["matches"] = "false"
            run("700.0", 0)
            self.assertEqual(["UNAVAILABLE", "UNAVAILABLE", "PARTIAL", "PARTIAL"],
                             [row["status"] for row in rows(self.root / "unified-historical-roster-preservation.csv")[:4]])

            criterion = next(row for row in affirmed if row["round"] == "1" and row["criterion"] == "Performance and stress")
            criterion["status"] = "unmet"
            run("691.67", 1)
            criterion["status"] = "passed"

            original = logs["historical-3.log"]
            first = original.splitlines()[0].split(",")
            logs["historical-3.log"] = original.replace(first[3], "unrelatedReplacement", 1)
            run("668.18", 1)
            logs["historical-3.log"] = original

            inputs["round6-soak-status.csv"] = []
            run("695.45", 1)
            inputs["round6-soak-status.csv"] = [{"status": "PASS", "reason": "duration verified"}]
            inputs["numerical-verification-gate.csv"] = [{"status": "FAILED"}]
            run("690.0", 1)


if __name__ == "__main__":
    unittest.main()
