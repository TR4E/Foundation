import argparse
import os
import platform
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
from contextlib import ExitStack
from datetime import datetime, timezone
from pathlib import Path

from campaign import add_options, reports, run_campaign, set_options
from campaign_runtime import MODULES, Campaign, read, redact, win_headroom, write_csv
from docker_backend import IMAGES, docker, verify_owned


LABEL = "foundation.database.campaign"


def fail_everything_gate(args):
    if args.profile == "everything":
        write_csv(args.results / "everything-verification-gate.csv", ("status", "scope"),
                  (("FAIL", "bounded" if args.verify_execution else "full"),))


def call(env, *args, timeout=20):
    result = docker(args, env, timeout)
    if result.returncode:
        message = result.stderr.strip()
        for name in ("FOUNDATION_TEST_POSTGRES_PASSWORD", "FOUNDATION_TEST_REDIS_PASSWORD"):
            if env.get(name):
                message = message.replace(env[name], "[redacted]")
        raise RuntimeError(f"Docker {args[0]} failed: {message}")
    return result.stdout.strip()


def ports(postgres, redis):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(2)]
        for sock, port in zip(sockets, (postgres, redis)):
            sock.bind(("127.0.0.1", port))
        return tuple(sock.getsockname()[1] for sock in sockets)


def configure(args, env, owner, backends, networks):
    for key in ("DOCKER_HOST", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "MAVEN_ARGS", "MAVEN_OPTS", "FOUNDATION_RUN_DOCKER", "FOUNDATION_R6_GUARD_BASH"):
        env.pop(key, None)
    context = call(env, "context", "show")
    endpoint = call(env, "context", "inspect", context, "--format", "{{.Endpoints.docker.Host}}")
    if not re.fullmatch(r"npipe:/{4}\./pipe/(?:dockerDesktopLinuxEngine|docker_engine)", endpoint, re.IGNORECASE):
        raise RuntimeError("Select the local Docker Desktop Linux-container context")
    env["DOCKER_CONTEXT"] = context
    version = call(env, "version", "--format", "{{.Server.Version}}|{{.Server.Os}}")
    if not re.match(r"^(?:2[89]|[3-9]\d)\..*\|linux$", version):
        raise RuntimeError("Docker Desktop Linux Engine 28 or later is required")
    env["FOUNDATION_REAL_DOCKER"] = shutil.which("docker") or "docker"
    pg_port, redis_port = ports(args.postgres_port, args.redis_port)
    env.update(FOUNDATION_RUN_OWNER=owner, FOUNDATION_RUN_LABEL=LABEL, FOUNDATION_TEST_POSTGRES_CONTAINER=owner + "-pg",
               FOUNDATION_TEST_REDIS_CONTAINER=owner + "-redis", FOUNDATION_TEST_POSTGRES_PORT=str(pg_port),
               FOUNDATION_TEST_REDIS_PORT=str(redis_port), FOUNDATION_TEST_POSTGRES_USER="foundation_test",
               FOUNDATION_TEST_POSTGRES_DATABASE="postgres", FOUNDATION_TEST_POSTGRES_PASSWORD=secrets.token_hex(24),
               FOUNDATION_TEST_REDIS_PASSWORD=secrets.token_hex(24))
    env.pop("FOUNDATION_TEST_REDIS_USERNAME", None)
    for image in IMAGES:
        if docker(("image", "inspect", image), env).returncode:
            if args.offline:
                raise RuntimeError(f"Pinned image unavailable in offline mode: {image}")
            call(env, "pull", image, timeout=240)
    net = call(env, "network", "create", "--driver", "bridge", "--label", f"{LABEL}={owner}", owner + "-net")
    networks.append(net)
    memory = 256 if args.integration_only or args.verify_execution else 512
    env.update(FOUNDATION_RUN_BACKEND_CPUS="1", FOUNDATION_RUN_BACKEND_MEMORY_MIB=str(memory))
    limits = ("--cpus", "1", "--memory", f"{memory}m", "--memory-swap", f"{memory}m", "--pids-limit", "256",
              "--ulimit", "fsize=3221225472", "--log-driver", "local", "--log-opt", "max-size=10m", "--log-opt", "max-file=2")
    common = ("run", "-d", "--pull", "never", "--network", net, "--label", f"{LABEL}={owner}", *limits)
    for kind, name, port, internal, image in (("PG", owner + "-pg", pg_port, 5432, IMAGES[0]), ("REDIS", owner + "-redis", redis_port, 6379, IMAGES[1])):
        if kind == "PG":
            command = ("-e", "POSTGRES_USER=foundation_test", "-e", "POSTGRES_PASSWORD", image)
            variables = env | {"POSTGRES_PASSWORD": env["FOUNDATION_TEST_POSTGRES_PASSWORD"]}
        else:
            command = (image, "redis-server", "--appendonly", "yes", "--appendfsync", "everysec", "--requirepass", env["FOUNDATION_TEST_REDIS_PASSWORD"])
            variables = env
        backends.append((None, name))
        ident = call(variables, *common, "--name", name, "-p", f"127.0.0.1:{port}:{internal}", *command, timeout=60)
        backends[-1] = (ident, name)
        env[f"FOUNDATION_RUN_{kind}_ID"] = ident
    verify_owned(env)
    probe = env | {"PGPASSWORD": env["FOUNDATION_TEST_POSTGRES_PASSWORD"], "REDISCLI_AUTH": env["FOUNDATION_TEST_REDIS_PASSWORD"]}
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        pg = docker(("exec", "-e", "PGPASSWORD", env["FOUNDATION_RUN_PG_ID"], "psql", "-h", "127.0.0.1", "-U", "foundation_test", "-d", "postgres", "-Atqc", "select 1"), probe, 4)
        cache = docker(("exec", "-e", "REDISCLI_AUTH", env["FOUNDATION_RUN_REDIS_ID"], "redis-cli", "ping"), probe, 4)
        if pg.returncode == cache.returncode == 0 and pg.stdout.strip() == "1" and cache.stdout.strip() == "PONG":
            return version
        time.sleep(0.5)
    raise RuntimeError("Disposable backends did not become ready")


def cleanup(env, owner, backends, networks, results):
    failed = False
    import json

    for ident, name in reversed(backends):
        try:
            response = docker(("inspect", "--type", "container", ident or name), env)
            if response.returncode and ident is None and "No such" in response.stderr:
                continue
            if response.returncode:
                raise RuntimeError("Could not verify a candidate backend for cleanup")
            item, = json.loads(response.stdout)
            if (ident and item["Id"] != ident) or item["Name"] != "/" + name or item["Config"].get("Labels", {}).get(LABEL) != owner:
                raise RuntimeError("Cleanup refused a backend whose identity no longer matches")
            ident = item["Id"]
            (results / f"{name}.log").write_text(docker(("logs", "--tail", 300, ident), env).stdout, encoding="utf-8")
            call(env, "rm", "-fv", "--", ident)
        except (RuntimeError, subprocess.SubprocessError, ValueError, KeyError) as error:
            failed = True
            print(error, file=sys.stderr)
    for ident in networks:
        try:
            item, = json.loads(call(env, "network", "inspect", ident))
            if item["Id"] != ident or item["Labels"].get(LABEL) != owner:
                raise RuntimeError("Cleanup refused a network whose identity no longer matches")
            call(env, "network", "rm", ident)
        except (RuntimeError, subprocess.SubprocessError, ValueError, KeyError) as error:
            failed = True
            print(error, file=sys.stderr)
    if backends or networks:
        try:
            label = f"label={LABEL}={owner}"
            remaining_containers = call(env, "ps", "-aq", "--filter", label)
            remaining_networks = call(env, "network", "ls", "-q", "--filter", label)
            failed |= bool(remaining_containers or remaining_networks)
        except (RuntimeError, subprocess.SubprocessError) as error:
            failed = True
            print(error, file=sys.stderr)
    return failed


def main():
    parser = argparse.ArgumentParser(description="Run the shared campaign on Windows with Docker Desktop")
    add_options(parser)
    parser.add_argument("--java-home", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--postgres-port", type=int, default=0)
    parser.add_argument("--redis-port", type=int, default=0)
    parser.add_argument("--integration-only", action="store_true", help="Run the legacy reactor and Engine suite, optionally with the original fixed benchmarks")
    args = parser.parse_args()
    if args.integration_only and (args.verify_execution or args.profile not in ("tests-only", "benchmarks")):
        parser.error("--integration-only supports tests-only and benchmarks")
    try:
        set_options(args)
    except ValueError as error:
        parser.error(str(error))
    if os.name != "nt":
        parser.error("Use the dedicated Ubuntu launcher on Linux")
    args.root = Path(__file__).resolve().parents[5]
    args.output = (args.output or args.root / "target/database-verification").resolve()
    reactor = args.root / "Database"
    clean_targets = [reactor / "target", *(reactor / f"Database-{module}" / "target" for module in MODULES)]
    if any(args.output.is_relative_to(target.resolve()) for target in clean_targets):
        parser.error("--output must be outside the Database reactor's Maven clean directories")
    args.maven_repo = args.maven_settings = None
    args.commit = "working-tree"
    if args.java_home:
        os.environ["JAVA_HOME"] = str(args.java_home.resolve())
    env = os.environ.copy()
    if env.get("JAVA_HOME"):
        env["PATH"] = str(Path(env["JAVA_HOME"]) / "bin") + os.pathsep + env["PATH"]
    java = subprocess.check_output([shutil.which("javac", path=env["PATH"]) or "javac", "-version"], env=env, text=True, timeout=20)
    if not re.match(r"^javac 25(?:\.|\s|$)", java):
        parser.error("Set JAVA_HOME to JDK 25")
    if not shutil.which("mvn.cmd", path=env["PATH"]):
        parser.error("Maven must be on PATH")
    args.output.mkdir(parents=True, exist_ok=True)
    free, disk = win_headroom(args.output)
    if free < 8192 or disk < 10240:
        parser.error("At least 8 GiB available RAM and 10 GiB free disk are required")
    owner = f"foundation-db-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}-{secrets.token_hex(4)}".lower()
    args.results = args.output.resolve() / owner
    args.results.mkdir()
    backends, networks = [], []
    started = time.monotonic()
    status = 1
    with tempfile.TemporaryDirectory(prefix=owner + "-") as work:
        args.work = Path(work)
        try:
            version = configure(args, env, owner, backends, networks)
            postgres = call(env, "exec", env["FOUNDATION_RUN_PG_ID"], "postgres", "--version")
            redis = call(env, "exec", env["FOUNDATION_RUN_REDIS_ID"], "redis-server", "--version")
            (args.results / "environment.txt").write_text(
                f"{platform.platform()}\n{platform.processor()}, {os.cpu_count()} logical processors\n{java}Docker {version}\n"
                f"{postgres}\n{redis}\nRoot: {args.root}\nWindows loopback backends: 1 CPU, {env['FOUNDATION_RUN_BACKEND_MEMORY_MIB']} MiB each.\n",
                encoding="utf-8")
            run = Campaign(args, env)
            run_campaign(run)
            status = int(run.failure)
        except KeyboardInterrupt:
            status = 130
        except Exception as error:
            message = f"{type(error).__name__}: {error}"
            for key in ("FOUNDATION_TEST_POSTGRES_PASSWORD", "FOUNDATION_TEST_REDIS_PASSWORD"):
                if env.get(key):
                    message = message.replace(env[key], "[redacted]")
            print(message, file=sys.stderr)
            (args.results / "campaign-error.txt").write_text(message + "\n", encoding="utf-8")
        finally:
            owned_cleanup_failed = cleanup(env, owner, backends, networks, args.results)
            (args.results / "audit.txt").write_text(f"container_cleanup_failed={int(owned_cleanup_failed)}\n", encoding="utf-8")
            if (args.results / "phases.csv").exists():
                mode = ("integration" if args.profile == "tests-only" else "integration-benchmarks") if args.integration_only else args.profile
                report_status = reports(args.root / "Database/Database-Engine/src/test", args.results, mode, args.soak_seconds, args.verify_execution)
                status = status or report_status
            status = status or int(owned_cleanup_failed)
            gate = read(args.results / "everything-verification-gate.csv").splitlines()
            if status and any(row.startswith(("PASS,", "BOUNDED PASS,")) for row in gate):
                fail_everything_gate(args)
            status_path = args.results / "run-status.txt"
            timing = f"wall_seconds={time.monotonic()-started:.1f}\nmode={args.profile}\n"
            status_path.write_text(f"exit_code={status}\n{timing}", encoding="utf-8")
            try:
                redact(args.results, env)
            except OSError:
                fail_everything_gate(args)
                status_path.write_text(f"exit_code=1\n{timing}redaction_failed=1\n", encoding="utf-8")
                print("Evidence redaction failed. Use the local results to diagnose it.", file=sys.stderr)
                return 1
    archive = args.results.with_suffix(".tar.gz")
    partial = archive.with_suffix(".partial")
    try:
        with tarfile.open(partial, "w:gz") as bundle:
            bundle.add(args.results, arcname=owner)
        partial.replace(archive)
    except (OSError, tarfile.TarError):
        fail_everything_gate(args)
        status_path.write_text(f"exit_code=1\n{timing}archive_failed=1\n", encoding="utf-8")
        partial.unlink(missing_ok=True)
        print(f"Evidence archive failed. Use the evidence directory: {args.results}", file=sys.stderr)
        return 1
    print(f"Evidence: {args.results}\nArchive: {archive}")
    return status


if __name__ == "__main__":
    sys.exit(main())
