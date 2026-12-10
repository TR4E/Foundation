import csv
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

from campaign_runtime import FLAGS, append_csv, case_roster, fingerprint, read, round_six_sample, stop, write_csv


ROUND_SIX_HISTORICAL = (("read", "read", "distributed"), ("hot", "hot", "distributed"), ("mixed", "mixed", "distributed"),
                        ("cold", "cold", "distributed"), ("missing", "missing", "distributed"), ("unique", "unique", "distributed"),
                        ("group", "group", "distributed"), ("indexed", "indexed", "distributed"), ("count", "count", "distributed"),
                        ("local", "mixed", "local"), ("redis", "mixed", "redis"), ("postgres", "mixed", "postgres"),
                        ("payload", "read", "distributed"), ("soak-smoke", "mixed", "distributed"))
ROUND_SIX_ADVANCED = tuple((f"{tier}-{kind}", kind, tier) for tier in ("local", "redis", "postgres", "distributed")
                           for kind in ("read", "mixed") if (tier, kind) != ("distributed", "read")) + tuple(
                           ("distributed-" + kind, kind, "distributed") for kind in ("hot", "cold", "missing", "unique", "group", "indexed", "count"))


def round_six(run, cp, historical=False, allowance=0):
    a = run.args
    results = run.results
    plan = results / "round6-plan.csv"
    write_csv(plan, ("phase", "workload", "tier", "entities", "workers", "jvms", "gc", "budget", "target_seconds", "status"))
    write_csv(results / "round6-rubric.csv", ("gate", "required_evidence"), (
        ("regression", f"{case_roster('reactor').total() + case_roster('engine').total()} baseline automated tests passed"),
        ("integrity", "5 seeded model and concurrency cases"),
        ("recovery", "owned abrupt stops and indexed recovery"), ("renewal", "immediate cancellation and empty queues"),
        ("soak", "target duration and authoritative reconciliation"), ("scalability", "measured progression and explicit caps"),
        ("performance", "latency and bounded JFR"), ("operational_safety", "ownership guard and cleanup")))
    everything = a.profile == "everything"
    numerical_reserve = a.soak_seconds * 200 if everything and not a.verify_execution else 0
    budget = max(0, a.max_operations - allowance - numerical_reserve)
    if historical and not everything:
        budget = min(budget, 2_000_000)
    verify = a.verify_execution
    size, workers = min(a.max_entities, 4 if verify else 2000), min(a.max_workers, 2 if verify else 10)
    seconds, rate = (1, min(a.rate, 12)) if verify else (a.sample_seconds, a.rate)
    soak_seconds = 5 if verify else a.soak_seconds
    max_workers = min(a.max_workers, 2) if verify else a.max_workers
    max_entities = min(a.max_entities, 8) if verify else a.max_entities
    accounting = results / "round6-operation-budget.csv"
    write_csv(accounting, ("phase", "available", "reserved", "charged", "remaining"))

    def sample(name, workload, tier, size, workers, seconds, rate, amount=None, forks=1, gc=("G1GC",), payload=0, checkpoints=False):
        nonlocal budget
        amount = min(rate * seconds if amount is None else amount, budget)
        if workload == "cold":
            amount = min(amount, size)
        line = (name, workload, tier, size, workers, forks, "/".join(gc), amount, seconds)
        if amount < forks:
            append_csv(plan, (*line, "operation-budget" if everything else "capped"))
            return not everything
        if size < forks * 2 or workers < forks or rate < forks or size > max_entities or workers > max_workers:
            append_csv(plan, (*line, "capped"))
            return True
        append_csv(plan, (*line, "scheduled"))
        directory = results / "samples" / name
        directory.mkdir(parents=True, exist_ok=True)
        barrier = run.work / f"barrier-{name}"
        barrier.mkdir()
        env = {"FOUNDATION_R6_BARRIER": str(barrier), "FOUNDATION_R6_PAYLOAD_BYTES": str(payload), "FOUNDATION_R6_CHECKPOINTS": str(int(checkpoints)),
               "FOUNDATION_R6_EXPIRE_SENTINEL": str(int(verify and name == "soak"))}
        deadline = min(time.monotonic() + seconds + min(1800, size / 20 + 100), run.deadline)
        started = time.monotonic()
        children = []
        code = 1
        try:
            if not run.safe("r6-" + name):
                code = 125
                return False
            for index in range(forks):
                def shard(value):
                    return value // forks + int(index < value % forks)

                path = directory / f"jvm-{index}"
                arguments = (workload, tier, shard(size), shard(workers), seconds, shard(amount), shard(rate), path, "true", index, forks)
                flags = ("-Xms64m", "-Xmx192m" if verify and forks > 1 else "-Xmx512m", "-XX:+Use" + gc[index % len(gc)])
                log = path.with_suffix(".log").open("w", encoding="utf-8")
                try:
                    child = subprocess.Popen([str(x) for x in run.java_command("RoundSixBenchmark", cp, arguments, flags)],
                                             cwd=run.root, env=run.environment | env, stdout=log, stderr=subprocess.STDOUT, **run.process_options)
                except BaseException:
                    log.close()
                    raise
                children.append((child, log))
            while True:
                if not run.safe("r6-" + name):
                    code = 125
                    break
                codes = [child.poll() for child, _ in children]
                failed = next((status for status in codes if status not in (None, 0)), None)
                if failed is not None:
                    code = 128 - failed if failed < 0 else failed
                    break
                if all(status == 0 for status in codes):
                    code = 0
                    break
                if time.monotonic() > deadline:
                    code = 124
                    break
                if not (barrier / "start").exists() and all((barrier / f"{i}.ready").exists() for i in range(forks)):
                    (barrier / "start").touch()
                time.sleep(0.5)
        finally:
            for child, log in children:
                try:
                    stop(child)
                except (OSError, subprocess.SubprocessError) as error:
                    print(f"Could not confirm JVM cleanup: {error}", file=log)
                    code = 1
                finally:
                    log.close()
            root_log = results / ("r6-" + name + ".log")
            root_log.write_text("\n".join(read(path) for path in sorted(directory.glob("*.log"))), encoding="utf-8")
            for recording in directory.glob("*.jfr"):
                shutil.move(recording, run.profiling / (name + "-" + recording.name))
            if code == 0:
                valid, attempted = round_six_sample(results, line, checkpoints)
                code = 0 if valid else 1
                if not valid:
                    with root_log.open("a", encoding="utf-8") as stream:
                        print("Required shard measurements, reconciliation, checkpoints or JFR evidence are invalid.", file=stream)
            charged = attempted if code == 0 else amount
            append_csv(accounting, (name, budget, amount, charged, budget - charged))
            budget -= charged
            append_csv(results / "phases.csv", ("r6-" + name, code, f"{time.monotonic()-started:.3f}"))
            append_csv(plan, (*line, f"exit-{code}"))
            run.failure |= code != 0
        return code == 0

    ok = run.stage("round6-integrity", "RunRoundSixIntegration", cp, limit=150)
    if historical:
        for name, workload, tier in ROUND_SIX_HISTORICAL:
            duration = seconds if verify else 4 if name == "soak-smoke" else 2
            dataset, lanes, calls_per_second = (min(max_entities, 6), workers, min(rate, 8)) if verify and everything else (size, workers, rate) if verify else (24, 4, 120)
            ok = sample(name, workload, tier, dataset, lanes, duration, calls_per_second, amount=dataset if name == "cold" else None,
                        payload=4096 if name == "payload" else 0, checkpoints=name == "soak-smoke") and ok
        dataset, lanes, duration, calls_per_second = (min(max_entities, 6), workers, seconds, min(rate, 8)) if verify and everything else (size, workers, seconds, rate) if verify else (32, 4, 2, 120)
        ok = sample("jvms-2", "read", "distributed", dataset, lanes, duration, calls_per_second, forks=2, gc=("G1GC", "ZGC")) and ok
    if not historical or everything:
        for name, workload, tier in ROUND_SIX_ADVANCED:
            ok = sample(name, workload, tier, size, workers, seconds, rate, amount=size if workload == "cold" else None) and ok
        if a.profile in ("ultimate", "everything"):
            for group_workers in (1, 2) if verify else (1, 100):
                ok = sample(f"distributed-group-{group_workers}", "group", "distributed", size, group_workers, seconds, rate) and ok
        ok = sample("payload-4096", "read", "distributed", size, workers, seconds, rate, payload=4096) and ok
        ok = sample("zmixed", "mixed", "distributed", size, workers, seconds, rate, gc=("ZGC",)) and ok
        levels_by_axis = (((1, 2, 10), "workers"), ((4, 2000), "entities"), ((2, 5), "jvms")) if verify else (
                            ((1, 10, 100, 500, 1_000, 2_500, 5_000, 10_000, 25_000, 50_000, 100_000), "workers"),
                             ((2_000, 10_000, 100_000, 1_000_000, 10_000_000), "entities"),
                             ((1, 2, 5, 10, 25, 50, 100), "jvms"))
        for levels, axis in levels_by_axis:
            for level in levels:
                lanes = level if axis == "workers" else max(workers, level if axis == "jvms" else workers)
                count = level if axis == "entities" else size
                forks = level if axis == "jvms" else 1
                capped = lanes > min(max_workers, a.scope_memory_mib * 8) or count > min(max_entities, a.scope_memory_mib * 10) or forks > min(a.max_jvms, 10, max(1, a.scope_memory_mib // 768), rate, count // 2)
                if capped:
                    append_csv(plan, (f"{axis}-{level}", "read", "distributed", count, lanes, forks, "G1GC", 0, seconds, "capped"))
                    continue
                names = [f"{axis}-{level}-{n}" for n in ((1,) if verify else (1, 2, 3))] if axis == "workers" else [f"{axis}-{level}"]
                for name in names:
                    gc = ("G1GC", "ZGC") if verify and forks == 2 and not everything else ("G1GC",)
                    phase = f"scale-{name}" if everything and axis == "jvms" else name
                    ok = sample(phase, "read", "distributed", count, lanes, seconds, rate, forks=forks, gc=gc) and ok
                log = read(results / f"r6-{phase}.log")
                if any(float(row[17]) >= 750 for row in csv.reader(log.splitlines()) if len(row) > 17 and row[0] == "read" and row[9].isdigit()):
                    with (results / "round6-escalation.log").open("a", encoding="utf-8") as out:
                        print(f"{names[-1]} P99 reached 750 ms; remaining {axis} levels stopped", file=out)
                    break
    if verify:
        ok = sample("budget-boundary", "read", "distributed", size, 1, 2, rate, amount=2) and ok
    faults = 1 if verify or (historical and not everything) else max(a.fault_cycles, 3) if everything else a.fault_cycles
    lifecycle = 1 if verify else 3 if historical and not everything else max(a.lifecycle_cycles, 3) if everything else a.lifecycle_cycles
    if everything:
        write_csv(results / "round6-control-plan.csv", ("phase", "cycles"), (("round6-faults", faults), ("round6-lifecycle", lifecycle)))
    ok = run.stage("round6-faults", "RoundSixFaults", cp, (faults,), limit=75 * faults + 30,
                   extra=run.mutation_environment()) and ok
    ok = run.stage("round6-network", "RoundSixRedisNetwork", cp, (15,), limit=100) and ok
    ok = run.stage("round6-lifecycle", "RoundSixLifecycle", cp, (lifecycle,), limit=lifecycle * 8 + 40) and ok
    if not historical or a.profile in ("unified", "everything"):
        if not verify and (not ok or run.failure):
            append_csv(plan, ("soak", "mixed", "distributed", size, workers, 1, "G1GC", 0, soak_seconds, "preparation-failed"))
            return False
        if everything and not verify and time.monotonic() < run.deadline:
            run.deadline += soak_seconds + 240
        elif a.profile == "ultimate" and not verify and time.monotonic() < run.deadline:
            run.deadline = time.monotonic() + soak_seconds + 240
        soak_budget = soak_seconds * rate + 1
        if budget < soak_budget:
            append_csv(plan, ("soak", "mixed", "distributed", size, workers, 1, "G1GC", budget, soak_seconds, "operation-budget"))
            return False
        if run.deadline - time.monotonic() < soak_seconds + 100:
            append_csv(plan, ("soak", "mixed", "distributed", size, workers, 1, "G1GC", budget, soak_seconds, "campaign-deadline"))
            return False
        ok = sample("soak", "mixed", "distributed", size, workers, soak_seconds, rate, amount=soak_budget, checkpoints=True) and ok
    return ok


def numerical_workload_probe(run, cp):
    flags = (*FLAGS, "-XX:ActiveProcessorCount=4")
    ok = run.stage("numerical-increment-1", "NumericalBenchmark", cp, ("increment", "uniform", 4, 1, 8, 10, "distributed"), flags=flags, limit=45)
    return run.stage("numerical-soak", "NumericalSoak", cp, (5, 8), flags=flags, limit=45) and ok


def round_seven(run, cp, allowance=0):
    a = run.args
    results = run.results
    budget = max(0, a.max_operations - allowance)
    plan = results / "numerical-plan.csv"
    write_csv(plan, ("phase", "mode", "distribution", "dataset", "workers", "operation_budget", "wall_budget_seconds", "status"))
    fingerprint(run.root, results / "numerical-source-fingerprints.csv")
    flags = (*FLAGS, "-XX:ActiveProcessorCount=4")
    ok = run.stage("numerical-integrity", "RunNumericalIntegration", cp, flags=flags, limit=230)
    everything = a.profile == "everything"
    bounded = everything and a.verify_execution
    if a.verify_execution and not everything:
        ok = run.stage("numerical-lifecycle", "NumericalLifecycle", cp, (1, 1), flags=flags, limit=65) and ok
        ok = run.stage("numerical-outages", "NumericalOutages", cp, flags=flags, limit=95) and ok
        return numerical_workload_probe(run, cp) and ok
    ok = run.stage("numerical-lifecycle", "NumericalLifecycle", cp, (1, 1) if bounded else (a.lifecycle_cycles, 10), flags=flags, limit=65 if bounded else 250) and ok
    ok = run.stage("numerical-outages", "NumericalOutages", cp, flags=flags, limit=130) and ok
    size = min(a.max_entities, 8 if bounded else 128)
    soak_seconds = 5 if bounded else a.soak_seconds
    soak_budget = soak_seconds * 200
    if soak_seconds >= 5 and size >= 8 and soak_budget <= budget:
        budget -= soak_budget
        if everything and not bounded and ok and not run.failure and time.monotonic() < run.deadline:
            run.deadline += soak_seconds + 240
        if not everything or bounded or (ok and not run.failure and run.deadline - time.monotonic() >= soak_seconds + 90):
            ok = run.stage("numerical-soak", "NumericalSoak", cp, (soak_seconds, size), flags=flags, limit=soak_seconds + 90) and ok
        else:
            ok = False
    else:
        append_csv(plan, ("soak", "soak", "skewed", size, 10, soak_budget, soak_seconds, "configured-limit"))
        ok = not everything and ok

    def measure(name, mode, distribution, size, workers, calls, seconds, tier):
        nonlocal budget
        row = (name, mode, distribution, size, workers, calls, seconds)
        if workers > min(a.max_workers, a.scope_memory_mib * 40) or calls > budget or not run.safe(name):
            append_csv(plan, (*row, "configured-limit"))
            return True
        budget -= calls
        profile = ()
        if name in ("increment-10", "buffer-active-10"):
            recording = run.profiling / f"numerical-{name}.jfr"
            profile = (f"-XX:StartFlightRecording=filename={recording},maxsize=32m,settings=profile,dumponexit=true,jdk.InitialEnvironmentVariable#enabled=false,jdk.InitialSystemProperty#enabled=false,jdk.JVMInformation#enabled=false",)
        success = run.stage("numerical-" + name, "NumericalBenchmark", cp, (mode, distribution, size, workers, calls, seconds, tier), flags=(*flags, *profile), limit=seconds + 90)
        append_csv(plan, (*row, "exit-0" if success else "exit-1"))
        return success

    duration = a.sample_seconds * 4
    for mode in ("update", "increment", "decrement", "buffer-increment", "buffer-decrement", "buffer-mixed", "buffer-active"):
        for workers in ((1, 2) if bounded and mode in ("increment", "buffer-active") else (1,) if bounded else (1, 10)):
            calls = max(8, workers * 4) if bounded else 100_000 if mode.startswith("buffer-") else 240
            name = f"{mode}-{10 if bounded and workers == 2 else workers}"
            ok = measure(name, mode, "uniform", min(4 if bounded else 24, a.max_entities), workers, calls, duration, "distributed") and ok
    if bounded:
        ok = measure("workers-1", "buffer-active", "hot", 1, 1, 8, duration, "local") and ok
        ok = measure("volume-1000000", "buffer-active", "random", 4, 2, 8, duration, "local") and ok
        ok = measure("volume-10000000", "buffer-active", "skewed", 4, 2, 8, duration, "local") and ok
    for workers in () if bounded else (1, 10, 100, 200, 500, 1000, 2500, 5000, 10000, 25000, 50000, 100000):
        ok = measure(f"workers-{workers}", "buffer-active", "hot", 1, workers, 100_000, duration, "local") and ok
    for calls in () if bounded else (1_000_000, 10_000_000, 100_000_000):
        ok = measure(f"volume-{calls}", "buffer-active", "random" if calls == 1_000_000 else "skewed",
                     min(a.max_entities, 2000), min(a.max_workers, 100), calls, 180, "local") and ok
    for name, count, tier, size, workers in (() if bounded else (("random", 4, "local", 2000, 100), ("distributed", 3, "distributed", 24, 10))):
        if min(a.max_workers, 100) < 100 or a.max_entities < 2000:
            append_csv(plan, (f"debug-{name}", "buffer-active", name, size, workers, 0, 60, "configured-limit"))
            continue
        for i in range(1, count + 1):
            ok = measure(f"debug-{name}-{i}", "buffer-active", "random" if tier == "local" else "uniform", size, workers,
                         1_000_000 if tier == "local" else 100_000, 60 if tier == "local" else 30, tier) and ok

    simulations = [("minecraft", 4, 2, 1, "local"), ("website", 4, 2, 1, "distributed"), ("website", 8, 2, 1, "local")] if bounded else [
        *(("minecraft", size, 20, delay, "local") for size in (200, 1000, 10000) for delay in (50, 1)),
        *(("website", size, 2, 50, "distributed" if size == 200 else "local") for size in (200, 10000, 100000, 1000000)),
    ]
    for mode, size, ticks, delay, tier in simulations:
        calls = size * ticks
        name = f"{mode}-{size}" + (f"-{delay}" if mode == "minecraft" else "")
        row = (name, mode, tier, size, 1, calls, 210)
        if size > min(a.max_entities, a.scope_memory_mib * 100) or calls > budget:
            append_csv(plan, (*row, "configured-limit"))
            continue
        budget -= calls
        success = run.stage("numerical-" + name, "NumericalSimulation", cp, (mode, size, ticks, delay, tier), flags=flags, limit=210)
        append_csv(plan, (*row, "exit-0" if success else "exit-1"))
        ok = success and ok

    count = 20 if bounded else min(600_000, budget // 85)
    if bounded or (a.max_workers >= 100 and count >= 5000):
        registry = run.test.parent / "main/java/me/trae/foundation/database/engine/registry/BufferedMutationRegistry.java"
        warmup = max(2, count * 5 // 12)
        success = run.run("numerical-admission", 300, (sys.executable, run.test / "round7/py/admission-comparison.py", registry,
                                                       run.work / "admission-comparison", results, cp, count, warmup, *((1,) if bounded else ())))
        append_csv(plan, ("admission-lock", "admission", "hot-and-disjoint", 100, 100, (8 if bounded else 60) * (count + warmup), 300,
                          "exit-0" if success else "exit-1"))
        ok = success and ok
    else:
        append_csv(plan, ("admission-lock", "admission", "hot-and-disjoint", 100, 100, 0, 300, "configured-limit"))
    return ok
