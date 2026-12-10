import csv
import hashlib
import os
import statistics
import subprocess
import sys
from pathlib import Path


def main(source, work, output, classpath, operations, warmup, bounded=0):
    original = source.read_bytes().replace(b"\r\n", b"\n")
    acquire = b"        this.lifecycleLock.readLock().lock();\n"
    release = b"            this.lifecycleLock.readLock().unlock();\n"
    if original.count(acquire) != 1 or original.count(release) != 1:
        print("Admission isolation unavailable: expected one acquire and one release on the read path.")
        raise SystemExit(1)

    work.mkdir()
    classes = work / "classes"
    classes.mkdir()
    control = work / source.name
    control.write_bytes(original.replace(acquire, b"").replace(release, b""))
    fingerprints = {
        "production": hashlib.sha256(original).hexdigest(),
        "no-read-lock-control": hashlib.sha256(control.read_bytes()).hexdigest(),
    }
    environment = os.environ.copy()
    environment.pop("JDK_JAVA_OPTIONS", None)
    compiler = environment.get("FOUNDATION_JAVAC", "javac")
    java = environment.get("FOUNDATION_JAVA", "java")
    subprocess.run([compiler, "-J-Xmx256m", "--release", "25", "-proc:none", "-cp", classpath,
                    "-d", str(classes), str(control)], env=environment, check=True, timeout=25)
    class_name = "me.trae.foundation.database.engine.integration.LifecycleAdmissionBenchmark"
    flags = ["-Xms128m", "-Xmx256m", "-XX:+UseG1GC", "-XX:ActiveProcessorCount=4"]
    raw = []
    summary = []
    header = ("order", "pair", "variant", "keys", "workers", "warmup", "accepted", "seconds",
              "accepted_per_sec", "cpu_ns_per_call", "allocated_bytes_per_call", "normalized_source_sha256")
    with (output / "numerical-admission-lock.csv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(header)
        for keys in ("hot", "disjoint"):
            for workers in ((1, 2) if bounded else (1, 10, 100)):
                runs = {"production": [], "no-read-lock-control": []}
                for pair in range(1, 2 if bounded else 6):
                    variants = ("production", "no-read-lock-control")
                    if pair % 2 == 0:
                        variants = variants[::-1]
                    for variant in variants:
                        active_cp = classpath if variant == "production" else str(classes) + os.pathsep + classpath
                        proc = subprocess.run([java, *flags, "-cp", active_cp, class_name, variant, keys,
                                               str(workers), str(operations), str(warmup)], env=environment, check=True,
                                              text=True, capture_output=True, timeout=45)
                        row, = (line.split(",")[1:] for line in proc.stdout.splitlines() if line.startswith("admission,"))
                        assert row[:5] == [variant, keys, str(workers), str(warmup), str(operations)], row
                        raw.append(row)
                        writer.writerow([len(raw), pair, *row, fingerprints[variant]])
                        stream.flush()
                        runs[variant].append(float(row[6]))
                product = runs["production"]
                reference = runs["no-read-lock-control"]
                median = statistics.median(product)
                control_median = statistics.median(reference)
                summary.append([keys, workers, min(reference), control_median, max(reference), min(product),
                                median, max(product), round(100 * (median / control_median - 1), 2)])
    with (output / "numerical-admission-lock-summary.csv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(("keys", "workers", "control_min", "control_median", "control_max", "production_min",
                         "production_median", "production_max", "production_throughput_delta_pct"))
        writer.writerows(summary)
    print(f"Completed {len(raw)} isolated admission measurements.")


if __name__ == "__main__":
    sizes = tuple(map(int, sys.argv[5:])) or (600000, 250000)
    main(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), sys.argv[4], *sizes)
