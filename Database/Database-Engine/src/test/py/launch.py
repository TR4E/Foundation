import argparse
import os
import sys
import tempfile
from pathlib import Path

from campaign import add_options, set_options
from campaign_runtime import Campaign, FLAGS, read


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
            if any(run.environment.get(f"FOUNDATION_TEST_{backend}_CONTAINER") for backend in ("POSTGRES", "REDIS")):
                if os.name != "nt":
                    parser.error("Use the Ubuntu orchestrator for owned backend restart tests")
                extra = run.mutation_environment()
        cp = run.compile("single-suite", sorted(sources), run.classpath)
        passed = run.stage("suite", main_class, cp, params, flags=tuple(args.java_option) or FLAGS, limit=720, extra=extra)
        sys.stdout.write(read(args.results / "suite.log"))
        return int(not passed)


if __name__ == "__main__":
    sys.exit(main())
