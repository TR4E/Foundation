import csv
import ctypes
import hashlib
import math
import os
import re
import shutil
import signal
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path


PACKAGE = "me.trae.foundation.database.engine.integration."
FLAGS = ("-Xms256m", "-Xmx1g", "-XX:+UseG1GC")
MODULES = ("API", "Local", "Redis", "Postgres", "Concurrency", "Engine")
CASE_ROSTER = Path(__file__).resolve().parents[1] / "unified/csv/current-executable-cases.csv"
CASE_PHASES = {"engine-tests": "engine", "query-correctness": "query", "cache-correctness": "cache"}


def append_csv(path, row):
    with path.open("a", encoding="utf-8", newline="") as stream:
        csv.writer(stream).writerow(row)


def write_csv(path, header, rows=()):
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(header)
        writer.writerows(rows)


def read(path):
    return path.read_text(encoding="utf-8-sig", errors="replace") if path.is_file() else ""


def case_roster(scope):
    return Counter({(row["class"], row["method"]): int(row["invocations"])
                    for row in csv.DictReader(read(CASE_ROSTER).splitlines()) if row["scope"] == scope})


def reactor_passed(results):
    cases = list(csv.DictReader(read(results / "reactor-cases.csv").splitlines()))
    expected = case_roster("reactor")
    actual = Counter((row["class"], row["method"].split("(", 1)[0]) for row in cases if row["status"] == "passed")
    return bool(expected) and actual == expected and len(cases) == expected.total()


def case_phase_passed(results, phase):
    return test_cases_passed(results / f"{phase}.log", case_roster(CASE_PHASES[phase]))


def test_cases_passed(log, expected):
    actual = Counter(re.findall(r"(?m)^campaign_case,([^,]+),([^,]+),SUCCESSFUL$", read(log)))
    return bool(expected) and actual == expected and junit_passed(log, expected.total())


def baseline_passed(results, phases):
    return (all(str(phases.get(phase)) == "0" for phase in ("maven-tests", "engine-tests"))
            and reactor_passed(results) and case_phase_passed(results, "engine-tests"))


def current_features_passed(results, phases):
    return all(str(phases.get(phase)) == "0" and case_phase_passed(results, phase)
               for phase in ("query-correctness", "cache-correctness"))


def phases_passed(phases):
    # The archived R3 replay deliberately confirms the two converter regression failures.
    return bool(phases) and all(str(code) == ("1" if phase == "archived-R3-converter" else "0")
                                for phase, code in phases.items())


def numerical_soak_passed(log, target):
    lines = log.splitlines()
    soak = [line for line in lines if line.startswith("soak_reconciled,")]
    match = re.fullmatch(r"soak_reconciled,(\d+(?:\.\d+)?),([1-9]\d*),0,(-?\d+),\3", soak[0]) if len(soak) == 1 else None
    if not match or (target is not None and (float(match[1]) < target or int(match[2]) != target * 200)):
        return False
    initial = [line.split(",")[2:5] for line in lines if line.startswith("initial-gc,")]
    final = [line.split(",")[2:5] for line in lines if line.startswith("final-gc,")]
    return initial == [["0", "0", "0"]] and final == [[match[2], "0", "0"]]


def benchmark_passed(log, expected, attempts=None):
    lines = [line for line in read(log).splitlines() if re.match(r"^phase,workers,|^[a-z][a-z-]+,\d+,\d+,", line)]
    if not lines or not {"phase", "workers", "attempts", "errors"} <= set(lines[0].split(",")):
        return False
    rows = list(csv.DictReader(lines))
    return (len(rows) == expected and len({(row["phase"], row["workers"]) for row in rows}) == expected
            and all(row["errors"] == "0" and (row["attempts"] or "").isdigit() and int(row["attempts"]) > 0 for row in rows)
            and (attempts is None or sum(int(row["attempts"]) for row in rows) == attempts))


def round_six_sample(results, plan, checkpoints=False):
    name, workload, tier, entities, workers, jvms, _, budget, _ = plan
    entities, workers, jvms, budget = map(int, (entities, workers, jvms, budget))
    authority = "POSTGRES" if tier in ("distributed", "postgres") else tier.upper()
    directory = results / "samples" / name
    logs = sorted(directory.glob("jvm-*.log"))
    if len(logs) != jvms:
        return False, 0
    total = 0
    for index in range(jvms):
        stem = f"jvm-{index}"
        log = read(directory / f"{stem}.log")
        lines = [line for line in log.splitlines() if line.startswith(("workload,tiers,", f"{workload},{tier},"))]
        rows = list(csv.DictReader(lines))
        shard = tuple(value // jvms + int(index < value % jvms) for value in (entities, workers, budget))
        if len(rows) != 1 or not (results / "profiling" / f"{name}-{stem}.jfr").is_file():
            return False, 0
        row = rows[0]
        try:
            attempted = int(row["attempted"])
            elapsed = float(row["seconds"])
            if tuple(int(row[key]) for key in ("dataset", "workers", "budget")) != shard or (
                    int(row["jvm_index"]), int(row["jvms"])) != (index + 1, jvms):
                return False, 0
            if not 0 < attempted <= shard[2] or int(row["successful"]) != attempted or int(row["failed"]) != 0 or (
                    row["stop_reason"] not in ("duration", "budget")):
                return False, 0
            if not math.isfinite(elapsed) or elapsed <= 0 or (row["stop_reason"] == "budget" and attempted != shard[2]):
                return False, 0
        except (KeyError, TypeError, ValueError):
            return False, 0
        reconciled = re.findall(r"(?m)^authority_reconciled,([A-Z]+),(\d+),(\d+),(\d+)$", log)
        if len(reconciled) != 1:
            return False, 0
        actual_authority, count, increments, completed = reconciled[0]
        if (actual_authority, int(count), int(completed)) != (authority, shard[0], attempted) or not 0 <= int(increments) <= attempted:
            return False, 0
        if f"Authority reconciliation passed: {count} durable entities and {increments} committed increments" not in log:
            return False, 0
        if tier == "distributed":
            cache = re.findall(r"(?m)^redis_cache_reconciled,(\d+),(\d+)$", log)
            if len(cache) != 1 or int(cache[0][1]) != shard[0] or int(cache[0][0]) > shard[0]:
                return False, 0
        memory = list(csv.DictReader(read(directory / f"{stem}-memory.csv").splitlines()))
        expected = {"drained": attempted}
        if checkpoints:
            expected.update({"initial-gc": 0, "final-gc": attempted})
        for checkpoint, completed in expected.items():
            if [sample.get("completed") for sample in memory if sample.get("checkpoint") == checkpoint] != [str(completed)]:
                return False, 0
        total += attempted
    return True, total


def fingerprint(root, output):
    files = sorted((root / "Database").glob("Database-*/src/main/**/*"))
    write_csv(output, ("path", "normalized_sha256"), (
        (file.relative_to(root).as_posix(), hashlib.sha256(file.read_bytes().replace(b"\r\n", b"\n")).hexdigest())
        for file in files if file.is_file()
    ))


def win_headroom(path):
    class Memory(ctypes.Structure):
        _fields_ = [("length", ctypes.c_uint32), ("load", ctypes.c_uint32), ("total", ctypes.c_uint64),
                    ("available", ctypes.c_uint64), ("rest", ctypes.c_uint64 * 5)]

    memory = Memory()
    memory.length = ctypes.sizeof(memory)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory)):
        raise OSError("Could not measure host memory")
    return memory.available // (1024 ** 2), shutil.disk_usage(path).free // (1024 ** 2)


def win_cpu_ticks():
    from ctypes import wintypes

    idle, kernel, user = (wintypes.FILETIME() for _ in range(3))
    if not ctypes.windll.kernel32.GetSystemTimes(ctypes.byref(idle), ctypes.byref(kernel), ctypes.byref(user)):
        raise OSError("Could not measure host CPU")
    ticks = [(value.dwHighDateTime << 32) | value.dwLowDateTime for value in (idle, kernel, user)]
    return ticks[0], ticks[1] + ticks[2]


def stop(process):
    if os.name == "nt":
        if process.poll() is not None:
            return
        try:
            subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], capture_output=True, timeout=12)
        except (OSError, subprocess.TimeoutExpired):
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)
            raise
    else:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            return
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        if os.name == "nt":
            process.kill()
    finally:
        if os.name != "nt":
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        process.wait(timeout=5)


class Campaign:
    def __init__(self, args, environment=None):
        self.args = args
        self.root = args.root.resolve()
        self.results = args.results.resolve()
        self.work = args.work.resolve()
        self.test = self.root / "Database/Database-Engine/src/test"
        self.deadline = time.monotonic() + args.limit
        self.environment = dict(os.environ if environment is None else environment)
        self.jdk = Path(self.environment["JAVA_HOME"]) / "bin" if self.environment.get("JAVA_HOME") else None
        self.java = self.tool("java")
        self.javac = self.tool("javac")
        self.environment.update(FOUNDATION_JAVA=self.java, FOUNDATION_JAVAC=self.javac, PYTHONDONTWRITEBYTECODE="1")
        self.process_options = {"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP} if os.name == "nt" else {"start_new_session": True}
        self.failure = False
        self.classes = {}
        self.classpath = ""
        self.agent = None
        self.host_sample = None
        self.host_busy_since = None
        self.results.mkdir(parents=True, exist_ok=True)
        self.work.mkdir(parents=True, exist_ok=True)
        self.profiling = self.results / "profiling"
        self.profiling.mkdir(exist_ok=True)
        if not (self.results / "phases.csv").exists():
            write_csv(self.results / "phases.csv", ("phase", "exit_code", "elapsed_seconds"))
        if not (self.results / "resource-usage.csv").exists():
            write_csv(self.results / "resource-usage.csv", ("timestamp", "phase", "host_free_mib", "host_cpu_pct", "process_rss_kib", "container", "cpu_pct", "memory"))

    def tool(self, name):
        if self.jdk:
            path = self.jdk / (name + (".exe" if os.name == "nt" else ""))
            if path.is_file():
                return str(path)
        return shutil.which(name, path=self.environment.get("PATH")) or name

    def safe(self, phase):
        if (self.results / "safeguards.txt").exists():
            return False
        if os.name == "nt":
            from datetime import datetime, timezone

            now = time.monotonic()
            if self.host_sample and now - self.host_sample[0] < 2:
                return True
            free, disk = win_headroom(self.work)
            _, output_disk = win_headroom(self.results)
            idle, total = win_cpu_ticks()
            cpu = ""
            if self.host_sample and now - self.host_sample[0] < 12 and total > self.host_sample[2]:
                _, prior_idle, prior_total = self.host_sample
                cpu = round(100 * (1 - (idle - prior_idle) / (total - prior_total)), 2)
            self.host_sample = (now, idle, total)
            append_csv(self.results / "resource-usage.csv", (datetime.now(timezone.utc).isoformat(), phase, free, cpu, "", "", "", ""))
            if free < 8192 or min(disk, output_disk) < 10240:
                (self.results / "safeguards.txt").write_text(f"{phase}: available {free} MiB RAM, {min(disk, output_disk)} MiB disk\n", encoding="utf-8")
                return False
            if cpu != "" and cpu >= 85:
                self.host_busy_since = now if self.host_busy_since is None else self.host_busy_since
                if now - self.host_busy_since >= 15:
                    (self.results / "safeguards.txt").write_text(f"{phase}: sustained host CPU at or above 85 percent\n", encoding="utf-8")
                    return False
            else:
                self.host_busy_since = None
        return True

    def run(self, name, seconds, command, extra=None, expected=0):
        start = time.monotonic()
        cap = min(start + seconds, self.deadline)
        code = 125
        if self.safe(name) and cap > start:
            print(f"[{name}]", flush=True)
            with (self.results / (name + ".log")).open("w", encoding="utf-8") as output:
                try:
                    with subprocess.Popen([str(arg) for arg in command], cwd=self.root, env=self.environment | (extra or {}),
                                          stdout=output, stderr=subprocess.STDOUT, **self.process_options) as child:
                        try:
                            while child.poll() is None:
                                remaining = cap - time.monotonic()
                                if remaining <= 0:
                                    code = 124
                                    break
                                try:
                                    child.wait(timeout=min(5, remaining))
                                except subprocess.TimeoutExpired:
                                    if not self.safe(name):
                                        break
                            else:
                                code = child.returncode
                        finally:
                            stop(child)
                except (OSError, subprocess.SubprocessError) as error:
                    print(error, file=output)
                    if code not in (124, 125):
                        code = 126
        elif cap <= start:
            code = 124
        append_csv(self.results / "phases.csv", (name, code, f"{time.monotonic()-start:.3f}"))
        if expected != 0:
            expectations = self.results / "expected-exits.csv"
            if not expectations.exists():
                write_csv(expectations, ("phase", "expected_exit", "observed_exit"))
            append_csv(expectations, (name, expected, code))
        self.failure |= code != expected
        return code == expected

    def compile(self, name, files, cp):
        output = self.work / name
        output.mkdir(exist_ok=True)
        args = self.work / (name + ".args")
        arguments = ("--release", "25", "-cp", cp, "-processorpath", self.classpath, "-processor",
                     "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", output, *files)
        args.write_text("\n".join('"' + str(value).replace("\\", "\\\\").replace('"', '\\"') + '"' for value in arguments), encoding="utf-8")
        if not self.run(name + "-compile", 100, (self.javac, "-J-Xmx512m", "@" + str(args))):
            raise RuntimeError(f"Compile failed: {name}")
        self.classes[name] = os.pathsep.join((str(output), cp))
        return self.classes[name]

    def java_command(self, main, cp, args=(), flags=FLAGS):
        # The environment property also configures crash-test child JVMs.
        return (self.java, *flags, "-cp", cp, PACKAGE + main, *args)

    def stage(self, name, main, cp, args=(), flags=FLAGS, limit=120, extra=None):
        return self.run(name, limit, self.java_command(main, cp, args, flags), extra)

    def mutation_environment(self):
        if os.name != "nt":
            return {}
        from docker_backend import verify_owned

        targets = verify_owned(self.environment)
        # Windows CreateProcess does not resolve a .cmd PATH shim for Java. Pass
        # only the two validated immutable IDs to the legacy fault fixtures.
        return {"FOUNDATION_TEST_POSTGRES_CONTAINER": targets["PG"], "FOUNDATION_TEST_REDIS_CONTAINER": targets["REDIS"]}

    def aggregate(self):
        entries = []
        suites = []
        cases = []
        for module in MODULES:
            module_name = "Database-" + module
            target = self.root / "Database" / module_name / "target"
            entries.append(str(target / "classes"))
            for report in sorted((target / "surefire-reports").glob("TEST-*.xml")):
                suite = ET.parse(report).getroot()
                suites.append((module_name, suite.get("name"), *(suite.get(key, "0") for key in ("tests", "failures", "errors", "skipped"))))
                element = suite.find("properties/property[@name='surefire.test.class.path']")
                if element is not None:
                    entries.extend(element.get("value").split(os.pathsep))
                for case in suite.findall("testcase"):
                    raw = case.get("name")
                    state = next((name for name in ("failure", "error", "skipped") if case.find(name) is not None), "passed")
                    cases.append(("reactor", module_name, case.get("classname"), raw.split("[", 1)[0], raw, state))
        write_csv(self.results / "surefire.csv", ("module", "suite", "tests", "failures", "errors", "skipped"), suites)
        write_csv(self.results / "reactor-cases.csv", ("suite", "module", "class", "method", "invocation", "status"), cases)
        entries = list(dict.fromkeys(entry for entry in entries if entry))
        engine = next((Path(entry) for entry in entries if Path(entry).name.startswith("junit-platform-engine-")), None)
        if engine is None:
            raise RuntimeError("Surefire classpath unavailable")
        version = engine.parent.name
        launcher = engine.parents[2] / "junit-platform-launcher" / version / f"junit-platform-launcher-{version}.jar"
        if not launcher.is_file() and not self.run("junit-launcher", 120, (*self.maven(), "-N", "dependency:get", f"-Dartifact=org.junit.platform:junit-platform-launcher:{version}", "-Dtransitive=false")):
            raise RuntimeError("Could not resolve the reactor's JUnit launcher")
        self.classpath = os.pathsep.join([*entries, str(launcher)])
        agent = next(entry for entry in entries if Path(entry).name.startswith("mockito-core-") and entry.endswith(".jar"))
        self.environment["JDK_JAVA_OPTIONS"] = '-javaagent:"' + agent + '"'
        return reactor_passed(self.results)

    def maven(self):
        executable = "mvn.cmd" if os.name == "nt" else "mvn"
        command = [shutil.which(executable, path=self.environment.get("PATH")) or executable, "-B", "-ntp"]
        if self.args.offline:
            command.append("-o")
        if self.args.maven_repo:
            command.append(f"-Dmaven.repo.local={self.args.maven_repo}")
        if self.args.maven_settings:
            command.extend(("-s", self.args.maven_settings, "-gs", self.args.maven_settings))
        return (*command, "-f", str(self.root / "Database/pom.xml"))


def junit_passed(path, expected):
    log = read(path)
    return expected > 0 and all(re.findall(r"\[\s*(\d+)\s+tests?\s+" + state + r"\s*\]", log) == [str(count)]
                                for state, count in (("found", expected), ("started", expected), ("successful", expected),
                                                     ("failed", 0), ("aborted", 0), ("skipped", 0)))


def redact(results, environment=None):
    variables = os.environ if environment is None else environment
    secrets = [variables.get(name, "").encode() for name in ("FOUNDATION_TEST_POSTGRES_PASSWORD", "FOUNDATION_TEST_REDIS_PASSWORD")]
    for path in results.rglob("*"):
        if not path.is_file() or path.suffix not in (".txt", ".log", ".csv", ".json", ".md"):
            continue
        original = path.read_bytes()
        sanitized = original
        for secret in filter(None, secrets):
            sanitized = sanitized.replace(secret, b"[redacted]")
        if sanitized != original:
            path.write_bytes(sanitized)
