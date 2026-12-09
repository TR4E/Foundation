import argparse
import os
import re
import subprocess
import sys
import tempfile
from collections import Counter
from pathlib import Path

from campaign import add_options, set_options
from campaign_runtime import Campaign, FLAGS, benchmark_passed, case_roster, read, test_cases_passed


ENTRIES = ("integration", "reads", "mutations", "reconstruction-existing", "reconstruction-added")


def main():
    parser = argparse.ArgumentParser(description="Launch one shared suite after Maven has produced its reactor reports")
    add_options(parser)
    parser.add_argument("--entry", choices=ENTRIES, default="integration")
    parser.add_argument("--java-home", type=Path)
    parser.add_argument("--java-option", action="append", default=[])
    args = set_options(parser.parse_args())
    args.root = Path(__file__).resolve().parents[5]
    args.maven_repo = args.maven_settings = None
    if args.java_home:
        os.environ["JAVA_HOME"] = str(args.java_home.resolve())
    with tempfile.TemporaryDirectory(prefix="foundation-suite-") as scratch:
        args.work = Path(scratch) / "work"
        args.results = Path(scratch) / "results"
        run = Campaign(args)
        version = subprocess.check_output([run.javac, "-version"], env=run.environment, stderr=subprocess.STDOUT, text=True, timeout=20)
        if not re.match(r"^javac 25(?:\.|\s|$)", version):
            parser.error("Set JAVA_HOME to JDK 25")
        run.aggregate()
        sources = list((run.test / "integration").glob("*.java"))
        extra = {}
        params = ()
        if args.entry in ("reads", "mutations"):
            main_class = "RunDatabaseBenchmark" if args.entry == "reads" else "RunMutationBenchmark"
        else:
            sources += [run.test / "round5/RoundFiveIntegrityTest.java"]
            if args.entry.startswith("reconstruction-"):
                sources += list((run.test / "unified").glob("UnifiedLegacy*Test.java")) + [run.test / "unified/RunRoundOneTwoVerification.java"]
                main_class = "RunRoundOneTwoVerification"
                params = (args.entry.removeprefix("reconstruction-"),)
            else:
                main_class = "RunEngineIntegration"
            backends = tuple(run.environment.get(f"FOUNDATION_TEST_{backend}_CONTAINER") for backend in ("POSTGRES", "REDIS"))
            if any(backends):
                if not all(backends):
                    parser.error("Configure both disposable backend identities for restart tests")
                if os.name != "nt":
                    parser.error("Use the Ubuntu orchestrator for owned backend restart tests")
                extra = run.mutation_environment()
            elif args.entry != "reconstruction-added":
                print("Docker restart cases excluded because this fixture run does not own the supplied backends.")
            if args.entry == "integration":
                params = ("all" if extra else "without-restarts",)
            elif args.entry == "reconstruction-existing" and not extra:
                params = ("existing-without-restarts",)
        cp = run.compile("single-suite", sorted(sources), run.classpath)
        passed = run.stage("suite", main_class, cp, params, flags=(*args.java_option, *FLAGS), limit=720, extra=extra)
        log = args.results / "suite.log"
        if args.entry in ("reads", "mutations"):
            passed &= benchmark_passed(log, 24, 556_000 if args.entry == "reads" else 24_000)
        else:
            expected = case_roster("added" if args.entry == "reconstruction-added" else "engine")
            if args.entry == "integration":
                expected.update(case_roster("query"))
            if not extra:
                expected = Counter({case: count for case, count in expected.items() if not case[0].endswith(".DockerBackendRestartTest")})
            passed &= test_cases_passed(log, expected)
        sys.stdout.write(read(log))
        if not passed:
            print("The suite did not produce all required passing results.", file=sys.stderr)
        return int(not passed)


if __name__ == "__main__":
    sys.exit(main())
