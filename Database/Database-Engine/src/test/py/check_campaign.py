import argparse
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from campaign import PROFILES, add_options, reconstruction_phases, set_options, summarize_jfr
from campaign_runtime import Campaign, redact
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


class EvidenceTest(unittest.TestCase):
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


if __name__ == "__main__":
    unittest.main()
