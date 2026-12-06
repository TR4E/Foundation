import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "py"))

import windows
from campaign import run_campaign


def focused(run):
    if run.args.profile != "tests-only":
        raise ValueError("Use the tests-only profile for the focused recheck")
    run_campaign(run)
    if run.failure:
        return

    source = run.test / "round6"
    cp = run.compile("round6", sorted(source.glob("*.java")), run.classes["integration"])
    guard = run.test / "py/docker_backend.py"
    run.run("round6-guard-denial", 40, (sys.executable, guard, "guard-self-check"))
    run.stage("postgres-retry-boundaries", "RoundSixPostgresRetryChecks", cp, limit=90)
    run.stage("postgres-restarts-50", "RoundSixPostgresRecovery", cp, (50,), limit=900, extra={
        "FOUNDATION_R6_GUARD_BASH": sys.executable,
        "FOUNDATION_R6_GUARD_PATH": str(guard),
    })
    run.stage("lifecycle-100", "RoundSixLifecycle", cp, (100,), limit=840)


if __name__ == "__main__":
    windows.run_campaign = focused
    sys.exit(windows.main())
