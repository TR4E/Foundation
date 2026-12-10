import argparse
import csv
import json
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from campaign import PROFILES, add_options, cache_verification, reconstruction_phases, reports, set_options, summarize_jfr
from campaign_runtime import Campaign, baseline_passed, benchmark_passed, case_roster, read, redact, test_cases_passed, write_csv
from docker_backend import verify_owned
from jdk_metadata import package


class ConfigurationTest(unittest.TestCase):
    def test_all_profiles_have_bounded_defaults(self):
        for profile in PROFILES:
            with self.subTest(profile=profile):
                parser = argparse.ArgumentParser()
                add_options(parser)
                args = set_options(parser.parse_args(["--profile", profile]))
                self.assertGreater(args.limit, 0)
                self.assertLessEqual(args.max_workers, 100_000)
                self.assertLessEqual(args.max_operations, 1_000_000_000)

    def test_rejects_size_worker_and_soak_overrides_outside_profile_bounds(self):
        parser = argparse.ArgumentParser()
        add_options(parser)
        for arguments in (["--max-workers", "100001"], ["--max-entities", "1"], ["--profile", "numerical", "--soak-seconds", "3601"]):
            with self.subTest(arguments=arguments), self.assertRaises(ValueError):
                set_options(parser.parse_args(arguments))

    def test_everything_soak_uses_the_numerical_minimum_and_accepts_eight_hours(self):
        parser = argparse.ArgumentParser()
        add_options(parser)
        for duration in (5, 28_800):
            args = set_options(parser.parse_args(["--everything", "--soak-seconds", str(duration)]))
            self.assertEqual((args.profile, args.soak_seconds), ("everything", duration))
        with self.assertRaises(ValueError):
            set_options(parser.parse_args(["--everything", "--soak-seconds", "4"]))
        with self.assertRaises(ValueError):
            set_options(parser.parse_args(["--everything", "--soak-seconds", "28800", "--max-operations", "20000000"]))


class DockerOwnershipTest(unittest.TestCase):
    def setUp(self):
        self.environment = {"FOUNDATION_RUN_OWNER": "test-owner"}
        self.containers = {}
        for token, kind, scope, internal in (("a", "PG", "POSTGRES", 5432), ("b", "REDIS", "REDIS", 6379)):
            ident = token * 64
            name, port = f"test-{kind}", str(20000 + internal)
            self.environment.update({f"FOUNDATION_RUN_{kind}_ID": ident, f"FOUNDATION_TEST_{scope}_CONTAINER": name,
                                     f"FOUNDATION_TEST_{scope}_PORT": port})
            self.containers[ident] = {"Id": ident, "Name": "/" + name, "Config": {"Labels": {"foundation.database.campaign": "test-owner"}},
                                      "HostConfig": {"PortBindings": {f"{internal}/tcp": [{"HostIp": "127.0.0.1", "HostPort": port}]}}}

    def inspect(self, args, environment):
        self.assertEqual(args[:3], ("inspect", "--type", "container"))
        return subprocess.CompletedProcess(args, 0, json.dumps([self.containers[args[-1]]]), "")

    def test_allows_only_exact_owned_loopback_ids(self):
        with patch("docker_backend.docker", self.inspect):
            self.assertEqual(verify_owned(self.environment), {"PG": "a" * 64, "REDIS": "b" * 64})

    def test_denies_wrong_name_label_or_loopback(self):
        for key, change in (("Name", "/unrelated"), ("Config", {"Labels": {"foundation.database.campaign": "unrelated"}}),
                            ("HostConfig", {"PortBindings": {"5432/tcp": [{"HostIp": "0.0.0.0", "HostPort": "25432"}]}})):
            with self.subTest(key=key), patch("docker_backend.docker", self.inspect):
                original = self.containers["a" * 64][key]
                self.containers["a" * 64][key] = change
                with self.assertRaises(RuntimeError):
                    verify_owned(self.environment)
                self.containers["a" * 64][key] = original

    def test_rejects_resources_above_or_below_the_planned_backend_limits(self):
        self.environment.update(FOUNDATION_RUN_BACKEND_CPUS="4", FOUNDATION_RUN_BACKEND_MEMORY_MIB="4096")
        for container in self.containers.values():
            container["HostConfig"].update(NanoCpus=4_000_000_000, Memory=4096 * 1024**2, MemorySwap=4096 * 1024**2, PidsLimit=256)
        with patch("docker_backend.docker", self.inspect):
            verify_owned(self.environment)
            for name in ("NanoCpus", "Memory", "MemorySwap", "PidsLimit"):
                limit = self.containers["a" * 64]["HostConfig"]
                previous = limit[name]
                limit[name] += 1
                with self.subTest(name=name), self.assertRaises(RuntimeError):
                    verify_owned(self.environment)
                limit[name] = previous


class EvidenceTest(unittest.TestCase):
    def test_benchmark_needs_complete_distinct_error_free_measurements(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "benchmark.log"
            header = "phase,workers,attempts,errors\n"
            log.write_text(header + "cache-read,1,10,0\ncache-read,10,10,0\n", encoding="utf-8")
            self.assertTrue(benchmark_passed(log, 2, 20))
            self.assertFalse(benchmark_passed(log, 2, 21))
            for lines in ("", "cache-read,1,10,0\n", "cache-read,1,10,0\ncache-read,1,10,0\n", "cache-read,1,10,0\ncache-read,10,10,1\n"):
                log.write_text(header + lines, encoding="utf-8")
                self.assertFalse(benchmark_passed(log, 2, 20))

    def test_missing_replaced_or_skipped_tests_cannot_pass_current_gates(self):
        def results(scope):
            expected = case_roster(scope)
            count = expected.total()
            return ("\n".join(f"campaign_case,{owner},{method},SUCCESSFUL" for (owner, method), total in expected.items() for _ in range(total))
                    + "\n" + "\n".join(f"[ {amount} tests {state} ]" for state, amount in
                                           (("found", count), ("started", count), ("successful", count), ("failed", 0), ("aborted", 0), ("skipped", 0))))

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            query = root / "query-correctness.log"
            content = results("query")
            query.write_text(content, encoding="utf-8")
            self.assertTrue(test_cases_passed(query, case_roster("query")))
            for bad in ("", content.split("\n", 1)[1], content.replace("decimalMapEqualityMatchesEntriesOneToOneInLocalAndPostgres", "replacement", 1),
                        content.replace("0 tests skipped", "1 tests skipped"), content + "\n[ 0 tests failed ]"):
                with self.subTest(evidence=bad[:80]):
                    query.write_text(bad, encoding="utf-8")
                    self.assertFalse(test_cases_passed(query, case_roster("query")))

            (root / "engine-tests.log").write_text(results("engine"), encoding="utf-8")
            phase = {"maven-tests": 0, "engine-tests": 0}
            reactor = [(owner, method, "passed") for (owner, method), total in case_roster("reactor").items() for _ in range(total)]
            write_csv(root / "reactor-cases.csv", ("class", "method", "status"), reactor)
            self.assertTrue(baseline_passed(root, phase))
            self.assertFalse(baseline_passed(root, {**phase, "maven-tests": 1}))
            write_csv(root / "reactor-cases.csv", ("class", "method", "status"), reactor[:-1])
            self.assertFalse(baseline_passed(root, phase))

    def test_successful_cache_phase_exit_without_results_is_incomplete(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            write_csv(root / "phases.csv", ("phase", "exit_code"), (("cache-benchmark", 0), ("cache-correctness", 0)))
            rows = cache_verification(root, "ultimate")
            self.assertEqual({"INCOMPLETE"}, {status for _, _, status in rows})

    def test_reconstruction_translates_completed_phase_names_without_changing_statuses(self):
        contents = "phase,exit_code,elapsed_seconds\nengine-tests,0,3.5\nbenchmark-reads,1,2.2\nadded,0,1\n"
        self.assertEqual(reconstruction_phases(contents), contents + "existing,0,3.5\nlegacy-reads,1,2.2\n")

    def test_jfr_report_uses_the_checked_in_default_package(self):
        from unittest.mock import Mock

        run = Mock(java="java", profiling=Path("profiling"))
        summarize_jfr(run, "classes")
        run.run.assert_called_once_with("jfr-summary", 120, ("java", "-Xmx256m", "-cp", "classes", "SummarizeRoundFiveJfr", Path("profiling")))

    def test_failure_logs_are_redacted_without_discarding_phase_status(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "phase.log"
            path.write_text("125: connection rejected for ephemeral-value", encoding="utf-8")
            redact(path.parent, {"FOUNDATION_TEST_REDIS_PASSWORD": "ephemeral-value"})
            self.assertEqual(path.read_text(encoding="utf-8"), "125: connection rejected for [redacted]")


class ProcessLifecycleTest(unittest.TestCase):
    def test_overrunning_process_is_terminated_and_recorded(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = SimpleNamespace(root=root, results=root / "results", work=root / "work", limit=15)
            run = Campaign(args)
            with patch.object(run, "safe", return_value=True):
                self.assertFalse(run.run("timed", 2, (sys.executable, "-c", "import time; print('ready', flush=True); time.sleep(30)")))
            self.assertEqual((run.results / "timed.log").read_text(encoding="utf-8").strip(), "ready")
            self.assertIn("timed,124,", (run.results / "phases.csv").read_text(encoding="utf-8"))


class JdkMetadataTest(unittest.TestCase):
    def test_only_accepts_adoptium_release_links_and_sha256(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "meta.json"
            link = "https://github.com/adoptium/temurin25-binaries/releases/download/example/jdk.tar.gz"
            for given, digest, accepted in ((link, "f" * 64, True), ("https://example.org/jdk.tar.gz", "f" * 64, False), (link, "not-a-hash", False)):
                fixture.write_text(json.dumps([{"binary": {"package": {"link": given, "checksum": digest}}}]), encoding="utf-8")
                if accepted:
                    self.assertEqual(package(fixture), (given, digest))
                else:
                    with self.assertRaises(ValueError):
                        package(fixture)


def check_execution_evidence(source, profile):
    test = Path(__file__).resolve().parents[1]

    def gate(path, name):
        with (path / name).open(encoding="utf-8", newline="") as stream:
            return next(csv.DictReader(stream))["status"]

    def replace(path, pattern, replacement):
        original = path.read_text(encoding="utf-8")
        changed, count = re.subn(pattern, replacement, original, count=1, flags=re.MULTILINE)
        assert count == 1, path
        path.write_text(changed, encoding="utf-8")

    controls = [
        ("genuine", None, "PASS", "INCOMPLETE"),
        ("reconciliation", ("samples/soak/jvm-0.log", r"^authority_reconciled,.*\n", ""), "INCOMPLETE", "INCOMPLETE"),
        ("workload-failure", ("phases.csv", r"^r6-soak,0,", "r6-soak,1,"), "FAIL", "FAIL"),
        ("final-gc", ("samples/soak/jvm-0-memory.csv", r"^[^,]+,final-gc,.*\n", ""), "INCOMPLETE", "INCOMPLETE"),
        ("missing-jfr", ("profiling/soak-jvm-0.jfr", None, None), "INCOMPLETE", "INCOMPLETE"),
        ("missing-phase", ("phases.csv", r"^round6-network,.*\n", ""), "PASS", "INCOMPLETE"),
        ("substituted-phase", ("phases.csv", r"^round6-network,", "other-network,"), "PASS", "INCOMPLETE"),
        ("operation-total", ("samples/soak/jvm-0.log", r"^(authority_reconciled,[A-Z]+,\d+,\d+,)\d+$", r"\g<1>999999"), "INCOMPLETE", "INCOMPLETE"),
        ("invalid-duration", ("samples/soak/jvm-0.log", r"^(mixed,distributed,(?:\d+,){4})[\d.]+,", r"\g<1>nan,"), "INCOMPLETE", "INCOMPLETE"),
        ("missing-case", ("engine-tests.log", r"^campaign_case,.*\n", ""), "PASS", "INCOMPLETE"),
        ("skipped-case", ("engine-tests.log", r"\b0 tests skipped", "1 tests skipped"), "PASS", "INCOMPLETE"),
        ("aborted-case", ("engine-tests.log", r"\b0 tests aborted", "1 tests aborted"), "PASS", "INCOMPLETE"),
        ("cleanup", ("audit.txt", r"container_cleanup_failed=0", "container_cleanup_failed=1"), "PASS", "FAIL"),
        ("timeout", ("phases.csv", r"^r6-soak,0,", "r6-soak,124,"), "INCOMPLETE", "INCOMPLETE"),
        ("safeguard", ("phases.csv", r"^r6-soak,0,", "r6-soak,125,"), "INCOMPLETE", "INCOMPLETE"),
    ]
    if profile == "everything":
        controls.extend([
            ("missing-admission", ("phases.csv", r"^numerical-admission,.*\n", ""), "PASS", "INCOMPLETE"),
            ("missing-backlog", ("phases.csv", r"^cache-backlog,.*\n", ""), "PASS", "INCOMPLETE"),
            ("missing-reconstruction", ("reconstructed/criterion-results.csv", None, None), "PASS", "INCOMPLETE"),
            ("substituted-warm-variant", ("warm-run-order.csv", r",R3,", ",target,"), "PASS", "INCOMPLETE"),
        ])
    for name, edit, soak_status, full_status in controls:
        with tempfile.TemporaryDirectory(prefix="foundation-evidence-") as directory:
            root = Path(directory) / "results"
            shutil.copytree(source, root)
            if edit:
                filename, pattern, replacement = edit
                if pattern is None:
                    (root / filename).unlink()
                else:
                    replace(root / filename, pattern, replacement)
            assert reports(test, root, profile, 28_800, verify_execution=True) == int(edit is not None), name
            assert gate(root, "round6-bounded-soak-status.csv") == soak_status, name
            if profile == "everything":
                bounded_gate = gate(root, "everything-verification-gate.csv")
                assert (bounded_gate == "BOUNDED PASS") == (edit is None), name
            assert reports(test, root, profile, 28_800) == 1, name
            assert gate(root, "round6-verification-gate.csv") == full_status, name
            if profile == "everything":
                assert gate(root, "everything-verification-gate.csv") != "PASS", name
            for log in root.glob("report-*.log"):
                assert "Traceback (most recent call last)" not in read(log), (name, log.name)
            print(f"{profile},{name},{soak_status},{full_status}", flush=True)
    with tempfile.TemporaryDirectory(prefix="foundation-historical-evidence-") as directory:
        root = Path(directory) / "results"
        shutil.copytree(source, root)
        replace(root / "phases.csv", r"^r6-soak,.*\n", "")
        shutil.rmtree(root / "samples" / "soak")
        assert reports(test, root, "round6", 28_800) == 0
        assert gate(root, "round6-verification-gate.csv") == "UNVERIFIED"
        assert gate(root, "round6-soak-status.csv") == "UNVERIFIED"
        print(f"{profile},historical-without-soak,UNVERIFIED,UNVERIFIED", flush=True)
    with tempfile.TemporaryDirectory(prefix="foundation-scope-timeout-") as directory:
        root = Path(directory) / "results"
        shutil.copytree(source, root)
        replace(root / "phases.csv", r"^r6-soak,.*\n", "campaign,124,5.0\n")
        replace(root / "round6-plan.csv", r"^soak,.*?,exit-0\n", "")
        assert reports(test, root, profile, 28_800) == 1
        assert gate(root, "round6-soak-status.csv") == "INCOMPLETE"
        assert "timed out" in (root / "round6-soak-status.csv").read_text(encoding="utf-8")
        print(f"{profile},parent-scope-timeout,INCOMPLETE,INCOMPLETE", flush=True)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--execution-evidence" and sys.argv[2] in ("ultimate", "unified", "everything"):
        check_execution_evidence(Path(sys.argv[3]), sys.argv[2])
    else:
        unittest.main()
