#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
export LC_ALL=C TZ=UTC
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS MAVEN_ARGS MAVEN_OPTS

repo=https://github.com/TR4E/Foundation.git
baseline=343183b5aa4101470bb851f816f9266d848d628d
r3=92fd3c8ef2c410570f6cc5dab98c8108364141c8
r4=e717c6655f330a7ffee816ae45ed7398e8c292fb
ref=$baseline
output=$PWD
mode=tests-only
postgres_image=postgres@sha256:266d3c257594e195b309ae9d1805e54c788f1d7b375f56bf6c367aac6c917e7b
redis_image=redis@sha256:8da19c7399dca900c6822a1cf30f9d2285585e2c4b457ff4095b0f4500054d3f
limit=2700
min_mib=8192
min_disk_kib=$((10 * 1024 * 1024))
max_host_cpu=85

usage() {
    cat <<'HELP'
Usage: bash run-database-ubuntu.sh [--output DIR] [--ref COMMIT_OR_BRANCH] [--benchmarks]

Default: run only the 90-case regression suite on the verified six-module revision.
With --benchmarks: also run the 48 original phases, R3/R4 warm-read comparison,
and round-five retention. Run this mode in a production maintenance window.
If the selected compatible revision differs from R4, sustained runs measure
the selected revision and the historical comparison is marked unverified.

Needs Bash, Git, Maven, Docker Engine 28+ (already running), systemd, curl,
Python 3 and GNU tools. No service or daemon configuration is changed.
Uses a detected JDK 25 or downloads a checksum-verified portable Temurin 25.
Backend images are pinned. Production Docker resources are never selected by broad filters.
Output defaults to the current directory. No system packages are installed.
HELP
}

while (($#)); do
    case "$1" in
        --output) [[ $# -ge 2 ]] || { usage >&2; exit 2; }; output=$2; shift 2 ;;
        --ref) [[ $# -ge 2 ]] || { usage >&2; exit 2; }; ref=$2; shift 2 ;;
        --tests-only) mode=tests-only; shift ;;
        --benchmarks) mode=full; shift ;;
        --help|-h) usage; exit 0 ;;
        *) printf 'Unknown option: %s\n' "$1" >&2; usage >&2; exit 2 ;;
    esac
done

for command in git mvn docker curl python3 timeout tar sha256sum awk df lscpu mktemp flock nice ionice systemd-run systemctl; do
    command -v "$command" >/dev/null || { printf 'Missing command: %s\n' "$command" >&2; exit 2; }
done
[[ $(uname -s) == Linux ]] || { echo 'Run this script on Ubuntu/Linux.' >&2; exit 2; }
docker_endpoint=$(timeout 10s docker context inspect --format '{{.Endpoints.docker.Host}}')
if [[ $docker_endpoint != unix://* || ( -n ${DOCKER_HOST:-} && $DOCKER_HOST != unix://* ) ]]; then
    echo 'Use a local Docker Unix socket. The test clients connect to local loopback.' >&2
    exit 2
fi
# Pin every Docker invocation to the same local daemon, regardless of inherited context.
if [[ -n ${DOCKER_HOST:-} && $DOCKER_HOST != "$docker_endpoint" ]]; then
    echo 'Docker context and DOCKER_HOST disagree; refusing to run.' >&2; exit 2
fi
unset DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH
export DOCKER_HOST=$docker_endpoint
real_docker=$(command -v docker)
docker_info=$(timeout 20s docker info --format '{{.ServerVersion}}|{{.DockerRootDir}}') || {
    echo 'Verify the existing Docker daemon with docker info first.' >&2
    exit 2
}
IFS='|' read -r docker_version docker_root <<<"$docker_info"
if [[ ! $docker_version =~ ^([0-9]+)[.] || ${BASH_REMATCH[1]} -lt 28 ]]; then
    echo 'Docker Engine 28+ is required for localhost port isolation. No upgrade was attempted.' >&2
    exit 2
fi
[[ -d $docker_root && -f /sys/fs/cgroup/cgroup.controllers ]] || {
    echo 'A locally accessible Docker data root and cgroup v2 are required.' >&2
    exit 2
}
exec 9>/run/lock/foundation-database-verification.lock
flock -n 9 || { echo 'A Foundation Database verification is already running.' >&2; exit 2; }

mkdir -p -- "$output"
output=$(cd -- "$output" && pwd -P)
results=$(mktemp -d "$output/foundation-db-$(date -u +%Y%m%dT%H%M%SZ)-XXXXXXXX")
work=$(mktemp -d)
suffix=$(basename -- "$results")
pg=$suffix-pg
redis=$suffix-redis
network=$suffix-net
label=foundation.database.campaign
deadline=$((SECONDS + limit))
active_pid=
active_scope=
monitor_pid=
docker_resources_possible=0
commit=unresolved
export FOUNDATION_TEST_POSTGRES_PASSWORD FOUNDATION_TEST_REDIS_PASSWORD
FOUNDATION_TEST_POSTGRES_PASSWORD=$(tr -d '-' </proc/sys/kernel/random/uuid)
FOUNDATION_TEST_REDIS_PASSWORD=$(tr -d '-' </proc/sys/kernel/random/uuid)
printf 'phase,exit_code,elapsed_seconds\n' >"$results/phases.csv"
printf 'timestamp,phase,host_free_mib,host_cpu_pct,process_rss_kib,container,cpu_pct,memory\n' >"$results/resource-usage.csv"

stop_phase() {
    if [[ -n $active_scope ]]; then
        timeout 12s systemctl stop "$active_scope" >/dev/null 2>&1 || true
    fi
    if [[ -n $active_pid ]]; then
        kill -TERM "$active_pid" 2>/dev/null || true
        wait "$active_pid" 2>/dev/null || true
    fi
    if [[ -n $monitor_pid ]]; then
        kill "$monitor_pid" 2>/dev/null || true
        wait "$monitor_pid" 2>/dev/null || true
    fi
}

cleanup() {
    local status=$? container container_id network_id remaining cleanup_failed=0 archive
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    stop_phase
    # Never remove any existing Docker resource without this run's exact label.
    if ((docker_resources_possible)); then
        if ! timeout 10s docker info >/dev/null 2>&1; then
            cleanup_failed=1
        else
            for container in "$redis" "$pg"; do
                container_id=$(timeout 10s docker inspect -f '{{.Id}}' "$container" 2>/dev/null) || continue
                if [[ $(timeout 10s docker inspect -f "{{index .Config.Labels \"$label\"}}" "$container_id" 2>/dev/null) != "$suffix" ]]; then
                    cleanup_failed=1
                    continue
                fi
                timeout 10s docker logs --tail 300 "$container_id" >"$results/$container.log" 2>&1 || true
                timeout 20s docker rm -fv -- "$container_id" >/dev/null || cleanup_failed=1
            done
            network_id=$(timeout 10s docker network inspect -f '{{.Id}}' "$network" 2>/dev/null) || network_id=
            if [[ -n $network_id ]]; then
                if [[ $(timeout 10s docker network inspect -f "{{index .Labels \"$label\"}}" "$network_id" 2>/dev/null) == "$suffix" ]]; then
                    timeout 20s docker network rm "$network_id" >/dev/null || cleanup_failed=1
                else
                    cleanup_failed=1
                fi
            fi
            # Read-only audit of resources bearing the exact randomly generated label.
            remaining=$(timeout 10s docker ps -aq --filter "label=$label=$suffix") || cleanup_failed=1
            [[ -z $remaining ]] || cleanup_failed=1
            remaining=$(timeout 10s docker network ls -q --filter "label=$label=$suffix") || cleanup_failed=1
            [[ -z $remaining ]] || cleanup_failed=1
        fi
    fi
    if ((cleanup_failed)); then
        echo 'Could not clean up every campaign-owned container.' >&2
        status=1
    fi
    if [[ -f $work/report.py ]]; then
        python3 "$work/report.py" "$results" "$mode" || status=1
    fi
    printf 'exit_code=%s\nwall_seconds=%s\nmode=%s\ncommit=%s\ncontainer_cleanup_failed=%s\n' "$status" "$SECONDS" "$mode" "$commit" "$cleanup_failed" >"$results/run-status.txt"
    if [[ -f $results/chatgpt-evidence.txt ]]; then
        printf '\n--- run-status.txt ---\n' >>"$results/chatgpt-evidence.txt"
        cat "$results/run-status.txt" >>"$results/chatgpt-evidence.txt"
    fi
    # Surefire XML stays under the private scratch directory. Export only selected report fields.
    python3 - "$results" <<'PY'
import os
from pathlib import Path
import sys

root = Path(sys.argv[1])
secrets = [os.environ.get(name, "").encode() for name in ("FOUNDATION_TEST_POSTGRES_PASSWORD", "FOUNDATION_TEST_REDIS_PASSWORD")]
for secret in filter(None, secrets):
    for path in root.rglob("*"):
        if path.is_file() and path.suffix in (".txt", ".log", ".csv", ".json"):
            original = path.read_bytes()
            if secret in original:
                path.write_bytes(original.replace(secret, b"[redacted]"))
PY
    if (($?)); then
        echo 'Evidence redaction failed. Do not upload the result directory.' >&2
        exit 1
    fi
    rm -rf -- "$work"
    archive=$results.tar.gz
    nice -n 10 ionice -c 3 tar -czf "$archive" -C "$output" "$suffix" || status=1
    printf '\nEvidence directory: %s\nUpload archive: %s\n' "$results" "$archive"
    [[ ! -f $results/summary.txt ]] || cat "$results/summary.txt"
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

read_cpu() {
    awk '/^cpu / {print $2+$3+$4+$5+$6+$7+$8+$9, $5+$6; exit}' /proc/stat
}

check_headroom() {
    local phase=$1 free disk path
    free=$(awk '/^MemAvailable:/ {print int($2/1024); exit}' /proc/meminfo)
    if ((free < min_mib)); then
        printf '%s %s stopped: MemAvailable %s MiB\n' "$(date -u +%FT%TZ)" "$phase" "$free" >>"$results/safeguards.txt"
        return 1
    fi
    for path in "$work" "$output" "$docker_root"; do
        disk=$(df -Pk -- "$path" | awk 'NR==2 {print $4}')
        if [[ ! $disk =~ ^[0-9]+$ ]] || ((disk < min_disk_kib)); then
            printf '%s %s stopped: less than 10 GiB free on the filesystem for %s\n' "$(date -u +%FT%TZ)" "$phase" "$path" >>"$results/safeguards.txt"
            return 1
        fi
    done
}

monitor() {
    local name=$1 pid=$2 total idle old_total old_idle cpu free rss line timestamp busy_since=-1
    read -r old_total old_idle < <(read_cpu)
    while kill -0 "$pid" 2>/dev/null; do
        sleep 2
        kill -0 "$pid" 2>/dev/null || break
        free=$(awk '/^MemAvailable:/ {print int($2/1024); exit}' /proc/meminfo)
        if ! check_headroom "$name"; then
            timeout 12s systemctl stop "$suffix-$name.scope" >/dev/null 2>&1 || true
            kill -TERM "$pid" 2>/dev/null || true
            break
        fi
        read -r total idle < <(read_cpu)
        cpu=$(awk -v t="$((total-old_total))" -v i="$((idle-old_idle))" 'BEGIN {if(t>0) printf "%.2f",(t-i)*100/t; else print 0}')
        old_total=$total
        old_idle=$idle
        if ((${cpu%.*} >= max_host_cpu)); then
            if ((busy_since < 0)); then busy_since=$SECONDS; fi
            if ((SECONDS - busy_since >= 15)); then
                printf '%s %s stopped: sustained host CPU at or above %s%%\n' "$(date -u +%FT%TZ)" "$name" "$max_host_cpu" >>"$results/safeguards.txt"
                timeout 12s systemctl stop "$suffix-$name.scope" >/dev/null 2>&1 || true
                kill -TERM "$pid" 2>/dev/null || true
                break
            fi
        else
            busy_since=-1
        fi
        rss=$({ ps -o rss= --ppid "$pid" || true; } | awk '{sum+=$1} END {print sum+0}')
        timestamp=$(date -u +%FT%TZ)
        printf '%s,%s,%s,%s,%s,,,\n' "$timestamp" "$name" "$free" "$cpu" "$rss" >>"$results/resource-usage.csv"
        while IFS= read -r line; do
            printf '%s,%s,%s,%s,%s,%s\n' "$timestamp" "$name" "$free" "$cpu" "$rss" "$line" >>"$results/resource-usage.csv"
        done < <(timeout 5s docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}}' "$pg" "$redis" 2>/dev/null || true)
    done
}

run() {
    local phase=$1 cap=$2 started=$SECONDS status=0 available
    shift 2
    printf '\n[%s] %s\n' "$(date -u +%FT%TZ)" "$phase"
    if [[ -s $results/safeguards.txt ]] || ! check_headroom "$phase"; then
        cat "$results/safeguards.txt" >&2
        printf '%s,125,0\n' "$phase" >>"$results/phases.csv"
        return 125
    fi
    available=$((deadline - SECONDS))
    if ((available <= 0)); then
        printf '%s,124,0\n' "$phase" >>"$results/phases.csv"
        return 124
    fi
    if ((cap > available)); then cap=$available; fi
    active_scope=$suffix-$phase.scope
    timeout -k 8s "$cap" systemd-run --scope --quiet --collect --unit "$active_scope" \
        -p CPUQuota=200% -p MemoryMax=3G -p MemorySwapMax=0 -p TasksMax=384 \
        -- nice -n 10 ionice -c 3 "$@" >"$results/$phase.log" 2>&1 &
    active_pid=$!
    monitor "$phase" "$active_pid" &
    monitor_pid=$!
    wait "$active_pid" || status=$?
    active_pid=
    kill "$monitor_pid" 2>/dev/null || true
    wait "$monitor_pid" 2>/dev/null || true
    monitor_pid=
    # Stop only the transient scope created for this phase, including stray children.
    timeout 12s systemctl stop "$active_scope" >/dev/null 2>&1 || true
    active_scope=
    if [[ -s $results/safeguards.txt ]] && ((status == 0)); then status=125; fi
    printf '%s,%s,%s\n' "$phase" "$status" "$((SECONDS-started))" >>"$results/phases.csv"
    if ((status)); then printf 'Phase %s exited %s. See its log.\n' "$phase" "$status" >&2; fi
    return "$status"
}

jdk25() {
    [[ -x $1/bin/javac && -x $1/bin/jfr ]] && "$1/bin/javac" -version 2>&1 | grep -Eq '^javac 25([.[:space:]]|$)'
}

prepare_jdk() {
    local candidate arch url checksum
    if [[ -n $JAVA_HOME_VALUE ]] && jdk25 "$JAVA_HOME_VALUE"; then
        export JAVA_HOME=$JAVA_HOME_VALUE
    elif command -v javac >/dev/null && candidate=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")") && jdk25 "$candidate"; then
        export JAVA_HOME=$candidate
    else
        case $(uname -m) in
            x86_64) arch=x64 ;;
            aarch64) arch=aarch64 ;;
            *) echo 'Set JAVA_HOME to a Linux JDK 25 installation on this architecture.' >&2; return 1 ;;
        esac
        curl -fsSL --retry 2 --max-time 45 "https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture=$arch&image_type=jdk&os=linux&vendor=eclipse" -o "$work/jdk.json"
        read -r url checksum < <(python3 - "$work/jdk.json" <<'PY'
import json
import re
import sys

artifact = json.load(open(sys.argv[1]))[0]["binary"]["package"]
url, digest = artifact["link"], artifact["checksum"]
assert url.startswith("https://github.com/adoptium/") and re.fullmatch(r"[a-f0-9]{64}", digest)
print(url, digest)
PY
        )
        curl -fsSL --retry 2 --max-time 240 "$url" -o "$work/jdk.tar.gz"
        printf '%s  %s\n' "$checksum" "$work/jdk.tar.gz" | sha256sum -c -
        mkdir "$work/jdk"
        tar -xzf "$work/jdk.tar.gz" -C "$work/jdk" --strip-components=1
        export JAVA_HOME=$work/jdk
    fi
    jdk25 "$JAVA_HOME" || { echo 'JDK 25 validation failed.' >&2; return 1; }
    export PATH="$JAVA_HOME/bin:$PATH"
    java -version
    mvn -version
}

emit_harness() {
    cat >"$1/RoundFiveWarmReads.java" <<'JAVA'
package me.trae.foundation.database.engine.integration;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.engine.registry.PropertyRegistry;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class RoundFiveWarmReads {

    static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

    private static final int DATASET_SIZE = 2_000;
    private static final int CALL_LIMIT = 750_000;
    private static final int WARMUP_LIMIT = 100_000;

    private static final ThreadMXBean ALLOCATION = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static final OperatingSystemMXBean PROCESS = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final List<GarbageCollectorMXBean> GC = ManagementFactory.getGarbageCollectorMXBeans();

    public static void main(final String[] arguments) throws Exception {
        final int workers = Integer.parseInt(arguments[0]);
        final Path profile = Path.of(arguments[1]);

        assertTrue(workers == 1 || workers == 1_000);

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final Recording recording = new Recording(Configuration.getConfiguration("profile"))) {
            final Node first = environment.open("benchmark", TIERS);
            final Node second = environment.open("benchmark", TIERS);
            final List<ItemHolder> holders = List.of(first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED), second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED));

            seed(first, environment.namespace, DATASET_SIZE);

            for (int index = 0; index < DATASET_SIZE; index++) {
                check(holders, index);
            }

            recording.setMaxSize(24L * 1024L * 1024L);
            recording.disable("jdk.InitialEnvironmentVariable");
            recording.disable("jdk.InitialSystemProperty");
            recording.disable("jdk.JVMInformation");
            recording.enable("jdk.ThreadPark").withThreshold(Duration.ofMillis(10L));
            recording.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ofMillis(5L));
            recording.enable("jdk.SocketRead").withThreshold(Duration.ofMillis(5L));
            recording.enable("jdk.SocketWrite").withThreshold(Duration.ofMillis(5L));

            System.out.println("classification,start_utc,end_utc,seconds,completed,successful,failed,ops_sec,mean_ms,p50_ms,p95_ms,p99_ms,max_ms,jvm_bytes_op,jvm_cpu_ns_op,gc_ms,gc_count,peak_heap_mib,peak_nonheap_mib,pg_peak_active,pg_peak_waiting,pg_total,redis_hget_delta,redis_connected_clients,system_cpu_percent,cap_reached");

            final int warmupErrors = measure("warm-up", workers, WARMUP_LIMIT, 2L, first, second, holders);

            assertEquals(0, warmupErrors);

            recording.start();

            final int measuredErrors = measure("measured", workers, CALL_LIMIT, 5L, first, second, holders);

            recording.stop();
            recording.dump(profile);

            assertEquals(0, measuredErrors);
        }
    }

    static void seed(final Node node, final String namespace, final int size) {
        final Map<UUID, Item> items = new LinkedHashMap<>();
        final PropertyRegistry<Item> registry = new PropertyRegistry<>(Item.class, Properties.class);
        final Storage<UUID, Item> storage = node.engine.getStorageProvider(Tier.POSTGRES).createEntityStorage(Item.class, namespace, registry.getPropertyMap(), TenantScope.SHARED);

        for (int index = 0; index < size; index++) {
            final Item item = RunDatabaseBenchmark.item(index);

            items.put(item.getId(), item);
        }

        storage.saveAll(items);
    }

    private static int measure(final String phase, final int workers, final int limit, final long seconds, final Node first, final Node second, final List<ItemHolder> holders) throws InterruptedException {
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(workers);
        final long[] latency = new long[limit];
        final long[] deadline = new long[1];
        final AtomicInteger errors = new AtomicInteger();
        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        final BenchmarkMeasurements memory = new BenchmarkMeasurements(List.of(RunDatabaseBenchmark.pool(first), RunDatabaseBenchmark.pool(second)));

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor(); final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor()) {
            for (int worker = 0; worker < workers; worker++) {
                final int offset = worker;

                executor.execute(() -> {
                    ready.countDown();

                    try {
                        start.await();

                        for (int index = offset; index < limit; index += workers) {
                            final long entered = System.nanoTime();

                            if (entered >= deadline[0] || Thread.currentThread().isInterrupted()) {
                                break;
                            }

                            try {
                                check(holders, index % DATASET_SIZE);
                            } catch (final RuntimeException | AssertionError failure) {
                                errors.incrementAndGet();
                                firstError.compareAndSet(null, failure);
                            } finally {
                                latency[index] = Math.max(1L, System.nanoTime() - entered);
                            }
                        }
                    } catch (final InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }

            try {
                assertTrue(ready.await(10L, TimeUnit.SECONDS), "Workers did not reach barrier");

                final long redisBefore = redisHgets(first);
                final long cpuBefore = PROCESS.getProcessCpuTime();
                final long bytesBefore = ALLOCATION.getTotalThreadAllocatedBytes();
                final long gcBefore = gcTime();
                final long collectionsBefore = gcCount();

                memory.start();
                sampler.scheduleAtFixedRate(memory::sample, 5L, 5L, TimeUnit.MILLISECONDS);

                final Instant startTime = Instant.now();
                final long started = System.nanoTime();

                deadline[0] = started + TimeUnit.SECONDS.toNanos(seconds);

                start.countDown();

                assertTrue(done.await(seconds + 12L, TimeUnit.SECONDS), "Workers did not drain");

                final double elapsed = (System.nanoTime() - started) / 1_000_000_000.0;
                final Instant endTime = Instant.now();
                final long cpuAfter = PROCESS.getProcessCpuTime();
                final long bytesAfter = ALLOCATION.getTotalThreadAllocatedBytes();
                final long gcMillis = gcTime() - gcBefore;
                final long collections = gcCount() - collectionsBefore;

                sampler.shutdown();

                assertTrue(sampler.awaitTermination(5L, TimeUnit.SECONDS));

                memory.finish();

                final long redisDelta = redisHgets(first) - redisBefore;
                final String clients = first.redis.getCommands().info("clients").lines().filter(line -> line.startsWith("connected_clients:")).findFirst().orElseThrow().split(":")[1];
                final long[] sorted = Arrays.stream(latency).filter(value -> value > 0L).sorted().toArray();
                final int completed = sorted.length;
                final int failed = errors.get();
                final int successful = completed - failed;

                assertTrue(completed > 0, "No operations completed");

                System.out.printf(Locale.ROOT, "%s,%s,%s,%.6f,%d,%d,%d,%.2f,%.6f,%.6f,%.6f,%.6f,%.6f,%.2f,%.2f,%d,%d,%.2f,%.2f,%d,%d,%d,%d,%s,%.2f,%b%n", phase, startTime, endTime, elapsed, completed, successful, failed, successful / elapsed, Arrays.stream(sorted).average().orElseThrow() / 1_000_000.0, percentile(sorted, 0.50), percentile(sorted, 0.95), percentile(sorted, 0.99), percentile(sorted, 1.0), bytesBefore < 0L || bytesAfter < 0L ? -1.0 : (double) (bytesAfter - bytesBefore) / completed, cpuBefore < 0L || cpuAfter < 0L ? -1.0 : (double) (cpuAfter - cpuBefore) / completed, gcMillis, collections, memory.getHeapPeak() / 1_048_576.0, memory.getNonHeapPeak() / 1_048_576.0, memory.getActivePeak(), memory.getPendingPeak(), memory.getAvailableConnections(), redisDelta, clients, PROCESS.getCpuLoad() * 100.0, completed == limit);

                if (firstError.get() != null) {
                    firstError.get().printStackTrace(System.err);
                }

                return failed;
            } finally {
                start.countDown();
                executor.shutdownNow();
            }
        }
    }

    private static void check(final List<ItemHolder> holders, final int index) {
        final UUID id = new UUID(0L, index);

        assertEquals(id, holders.get(index % 2).findById(id).orElseThrow().getId());
    }

    private static long redisHgets(final Node node) {
        return node.redis.getCommands().info("commandstats").lines()
                .filter(line -> line.startsWith("cmdstat_hget:calls="))
                .mapToLong(line -> Long.parseLong(line.split("[=,]")[1]))
                .findFirst().orElse(0L);
    }

    private static long gcTime() {
        return GC.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private static long gcCount() {
        return GC.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }

    private static double percentile(final long[] latency, final double quantile) {
        return latency[(int) Math.ceil(latency.length * quantile) - 1] / 1_000_000.0;
    }
}
JAVA
    cat >"$1/RoundFiveRetention.java" <<'JAVA'
package me.trae.foundation.database.engine.integration;

import com.sun.management.ThreadMXBean;
import com.zaxxer.hikari.HikariPoolMXBean;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;

import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class RoundFiveRetention {

    private static final int DATASET_SIZE = 2_000;
    private static final int WORKERS = 10;
    private static final int SECONDS = 180;
    private static final int CALLS_PER_WORKER = 9_000;
    private static final int CYCLE_SIZE = 100;
    private static final int CYCLES = 20;
    private static final int LIFECYCLES = 10;

    private static final ThreadMXBean ALLOCATION = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);

    public static void main(final String[] arguments) throws Exception {
        final Path evidence = Path.of(arguments[0]);

        try (final PrintWriter output = new PrintWriter(Files.newBufferedWriter(evidence.resolve("memory-retention.csv"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), true);
             final PrintWriter lifecycle = new PrintWriter(Files.newBufferedWriter(evidence.resolve("lifecycle-retention.csv"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), true)) {
            output.println("checkpoint,index,timestamp,operations,heap_used_bytes,heap_committed_bytes,last_gc_pool_sum_bytes,nonheap_bytes,jvm_total_allocated_bytes,gc_count,gc_ms,platform_threads,lease_queue,pg_pool_active,pg_pool_waiters,pg_pool_total,redis_clients,local_entities,local_unique_keys,local_group_keys,key_lock_entries,in_flight_entries");
            lifecycle.println("checkpoint,cycle,timestamp,redis_clients,pg_sessions,lease_queue,renewer_threads,platform_threads");

            try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                final Node first = environment.open("retention", RoundFiveWarmReads.TIERS);
                final Node second = environment.open("retention", RoundFiveWarmReads.TIERS);
                final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final ItemHolder reader = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

                RoundFiveWarmReads.seed(first, environment.namespace, DATASET_SIZE);

                for (int index = 0; index < DATASET_SIZE; index++) {
                    assertTrue(reader.findById(new UUID(0L, index)).isPresent());
                }

                final long writes = steady(output, first, second, writer, reader);
                final Integer total = first.postgres.getContext().fetchSingle("select count(*) from %s".formatted(environment.namespace)).get(0, Integer.class);
                final Long changes = first.postgres.getContext().fetchSingle("select sum(count) from %s".formatted(environment.namespace)).get(0, Long.class);

                assertEquals(DATASET_SIZE, total);
                assertEquals(writes, changes);

                System.out.printf(Locale.ROOT, "Verified %d persistent entities and %d committed increments%n", total, changes);
            }

            churn(output);
            lifecycle(lifecycle);
        }
    }

    private static long steady(final PrintWriter output, final Node first, final Node second, final ItemHolder writer, final ItemHolder reader) throws Exception {
        final LongAdder reads = new LongAdder();
        final LongAdder writes = new LongAdder();
        final CountDownLatch start = new CountDownLatch(1);
        final long[] deadline = new long[1];
        final List<Future<?>> futures = new ArrayList<>();

        System.gc();

        sample(output, "steady-initial-forced-gc", 0, 0L, first, second, reader);

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int worker = 0; worker < WORKERS; worker++) {
                final int offset = worker;

                futures.add(executor.submit(() -> {
                    start.await();

                    long due = System.nanoTime();

                    for (int operation = 0; operation < CALLS_PER_WORKER && !Thread.currentThread().isInterrupted(); operation++) {
                        final long now = System.nanoTime();

                        if (now >= deadline[0]) {
                            break;
                        }

                        final int index = (operation * WORKERS + offset) % DATASET_SIZE;
                        final UUID id = new UUID(0L, index);

                        if ((operation + offset) % 64 == 0) {
                            EngineIntegrationEnvironment.update(writer, new Item(id), item -> item.setCount(item.getCount() + 1));
                            writes.increment();
                        } else {
                            assertEquals(id, reader.findById(id).orElseThrow().getId());
                            reads.increment();
                        }

                        due = Math.max(due + TimeUnit.MILLISECONDS.toNanos(20L), now);

                        final long remaining = Math.min(due, deadline[0]) - System.nanoTime();

                        if (remaining > 0L) {
                            LockSupport.parkNanos(remaining);
                        }
                    }

                    return null;
                }));
            }

            try {
                final long began = System.nanoTime();

                deadline[0] = began + TimeUnit.SECONDS.toNanos(SECONDS);

                start.countDown();

                long previousGc = gcTime();

                for (int interval = 5; interval <= SECONDS; interval += 5) {
                    TimeUnit.NANOSECONDS.sleep(Math.max(0L, began + TimeUnit.SECONDS.toNanos(interval) - System.nanoTime()));

                    sample(output, "steady-active", interval, reads.sum() + writes.sum(), first, second, reader);

                    final long gc = gcTime();

                    assertTrue(gc - previousGc < 2_500L, "GC consumed at least half a sampling interval");

                    previousGc = gc;

                    for (final Future<?> future : futures) {
                        if (future.isDone()) {
                            future.get(1L, TimeUnit.SECONDS);
                        }
                    }
                }

                for (final Future<?> future : futures) {
                    future.get(15L, TimeUnit.SECONDS);
                }
            } finally {
                start.countDown();
                executor.shutdownNow();
            }
        }

        sample(output, "steady-end", SECONDS, reads.sum() + writes.sum(), first, second, reader);

        System.gc();

        sample(output, "steady-end-forced-gc", SECONDS, reads.sum() + writes.sum(), first, second, reader);

        System.out.printf(Locale.ROOT, "Steady-state workload: %d reads, %d acknowledged updates%n", reads.sum(), writes.sum());

        return writes.sum();
    }

    private static void churn(final PrintWriter output) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("churn", RoundFiveWarmReads.TIERS);
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final long redisBaseline = node.redis.getCommands().dbsize();

            System.gc();

            sample(output, "cycle-initial-forced-gc", 0, 0L, node, null, holder);

            for (int cycle = 1; cycle <= CYCLES; cycle++) {
                for (int index = 0; index < CYCLE_SIZE; index++) {
                    final Item item = RunDatabaseBenchmark.item(index);

                    item.setMemory("session");

                    EngineIntegrationEnvironment.save(holder, item);
                }

                for (int index = 0; index < CYCLE_SIZE; index++) {
                    final UUID id = new UUID(0L, index);
                    final Item found = holder.findById(id).orElseThrow();

                    assertEquals(id, found.getId());

                    EngineIntegrationEnvironment.update(holder, found, item -> {
                        item.setCode("updated-%d".formatted(id.getLeastSignificantBits()));
                        item.setGroup("after");
                        item.setCount(1);
                    });
                }

                for (final Tier tier : RoundFiveWarmReads.TIERS) {
                    assertEquals(CYCLE_SIZE, holder.findAllByProperty(Properties.GROUP, "after", tier).size());
                    assertEquals(new UUID(0L, 0L), holder.findByProperty(Properties.CODE, "updated-0", tier).orElseThrow().getId());
                }

                for (int index = 0; index < CYCLE_SIZE; index++) {
                    EngineIntegrationEnvironment.delete(holder, new Item(new UUID(0L, index)));
                }

                for (final Tier tier : RoundFiveWarmReads.TIERS) {
                    assertTrue(holder.findAllByProperty(Properties.GROUP, "after", tier).isEmpty());
                    assertTrue(holder.findByProperty(Properties.CODE, "updated-0", tier).isEmpty());
                }

                assertTrue(holder.findAllByProperty(Properties.MEMORY, "session", Tier.REDIS).isEmpty());

                for (final Object candidate : map(EntityHolder.class, holder, "storages").values()) {
                    assertEquals(0L, Storage.class.cast(candidate).size());
                }

                assertEquals(0, localKeys(holder, "uniqueIndexMap"));
                assertEquals(0, localKeys(holder, "groupIndexMap"));
                assertEquals(0, nestedSize(holder, "inFlight", "operationMap"));
                assertEquals(0, nestedSize(holder, "keyLock", "lockMap"));
                assertEquals(redisBaseline, node.redis.getCommands().dbsize(), "Redis keys did not return to the dedicated database baseline");

                sample(output, "cycle-cleanup", cycle, (long) cycle * CYCLE_SIZE * 4L, node, null, holder);

                if (cycle % 5 == 0) {
                    System.gc();

                    sample(output, "cycle-cleanup-forced-gc", cycle, (long) cycle * CYCLE_SIZE * 4L, node, null, holder);
                }
            }
        }
    }

    private static void lifecycle(final PrintWriter output) throws Exception {
        try (final EngineIntegrationEnvironment observerEnvironment = new EngineIntegrationEnvironment()) {
            final Node observer = observerEnvironment.open("observer", RoundFiveWarmReads.TIERS);
            final long ready = System.nanoTime() + TimeUnit.SECONDS.toNanos(6L);

            while (System.nanoTime() < ready && RunDatabaseBenchmark.pool(observer).getTotalConnections() < 4) {
                Thread.sleep(50L);
            }

            assertEquals(4, RunDatabaseBenchmark.pool(observer).getTotalConnections(), "Observer pool did not settle");

            final int redisBaseline = redisClients(observer);
            final int postgresBaseline = pgSessions(observer);

            lifecycleSample(output, "initial", 0, observer);

            for (int cycle = 1; cycle <= LIFECYCLES; cycle++) {
                try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                    final Node node = environment.open("lifecycle", RoundFiveWarmReads.TIERS);
                    final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                    final Item item = RunDatabaseBenchmark.item(0);

                    EngineIntegrationEnvironment.save(holder, item);

                    assertEquals(item.getId(), holder.findById(item.getId()).orElseThrow().getId());

                    lifecycleSample(output, "open", cycle, observer);
                }

                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7L);

                while (System.nanoTime() < deadline && (redisClients(observer) != redisBaseline || pgSessions(observer) != postgresBaseline)) {
                    Thread.sleep(100L);
                }

                lifecycleSample(output, "closed", cycle, observer);

                assertEquals(redisBaseline, redisClients(observer));
                assertEquals(postgresBaseline, pgSessions(observer));
            }

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25L);

            while (System.nanoTime() < deadline && renewal().getQueue().size() != 0) {
                Thread.sleep(250L);
            }

            lifecycleSample(output, "after-renewal-drain", LIFECYCLES, observer);

            assertTrue(renewal().getQueue().isEmpty());
            assertTrue(renewal().getPoolSize() <= 4);
        }
    }

    private static void sample(final PrintWriter output, final String phase, final int index, final long operations, final Node first, final Node second, final ItemHolder holder) throws Exception {
        final HikariPoolMXBean pool = RunDatabaseBenchmark.pool(first);
        final HikariPoolMXBean peer = second == null ? null : RunDatabaseBenchmark.pool(second);
        final int active = pool.getActiveConnections() + (peer == null ? 0 : peer.getActiveConnections());
        final int waiting = pool.getThreadsAwaitingConnection() + (peer == null ? 0 : peer.getThreadsAwaitingConnection());
        final int total = pool.getTotalConnections() + (peer == null ? 0 : peer.getTotalConnections());
        final long postGc = ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(bean -> bean.getType() == MemoryType.HEAP)
                .map(MemoryPoolMXBean::getCollectionUsage)
                .filter(usage -> usage != null)
                .mapToLong(usage -> usage.getUsed()).sum();

        output.printf(Locale.ROOT, "%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n", phase, index, Instant.now(), operations, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(), ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted(), postGc, ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed(), ALLOCATION.getTotalThreadAllocatedBytes(), ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum(), gcTime(), ManagementFactory.getThreadMXBean().getThreadCount(), renewal().getQueue().size(), active, waiting, total, redisClients(first), Storage.class.cast(map(EntityHolder.class, holder, "storages").get(Tier.LOCAL)).size(), localKeys(holder, "uniqueIndexMap"), localKeys(holder, "groupIndexMap"), nestedSize(holder, "keyLock", "lockMap"), nestedSize(holder, "inFlight", "operationMap"));
        output.flush();
    }

    private static void lifecycleSample(final PrintWriter output, final String phase, final int cycle, final Node observer) throws Exception {
        output.printf(Locale.ROOT, "%s,%d,%s,%d,%d,%d,%d,%d%n", phase, cycle, Instant.now(), redisClients(observer), pgSessions(observer), renewal().getQueue().size(), renewal().getPoolSize(), ManagementFactory.getThreadMXBean().getThreadCount());
        output.flush();
    }

    private static int redisClients(final Node node) {
        return node.redis.getCommands().info("clients").lines().filter(line -> line.startsWith("connected_clients:")).mapToInt(line -> Integer.parseInt(line.split(":")[1])).findFirst().orElseThrow();
    }

    private static int pgSessions(final Node node) {
        return node.postgres.getContext().fetchSingle("select count(*) from pg_stat_activity where usename = current_user and datname = current_database()").get(0, Integer.class);
    }

    private static long gcTime() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private static ScheduledThreadPoolExecutor renewal() throws ReflectiveOperationException {
        return ScheduledThreadPoolExecutor.class.cast(field(RedisStorageProvider.class, null, "RENEWER"));
    }

    private static int localKeys(final ItemHolder holder, final String indexes) throws ReflectiveOperationException {
        final Object registry = field(EntityHolder.class, holder, "indexRegistry");
        final Object stores = map(registry.getClass(), registry, indexes).get(Tier.LOCAL);

        int keys = 0;

        for (final Object store : Map.class.cast(stores).values()) {
            keys += map(store.getClass(), store, "map").size();
        }

        return keys;
    }

    private static int nestedSize(final ItemHolder holder, final String fieldName, final String mapName) throws ReflectiveOperationException {
        final Object outer = field(EntityHolder.class, holder, fieldName);

        return map(outer.getClass(), outer, mapName).size();
    }

    private static Map<?, ?> map(final Class<?> owner, final Object object, final String name) throws ReflectiveOperationException {
        return Map.class.cast(field(owner, object, name));
    }

    private static Object field(final Class<?> owner, final Object object, final String name) throws ReflectiveOperationException {
        final Field field = owner.getDeclaredField(name);

        field.setAccessible(true);

        return field.get(object);
    }
}
JAVA
    cat >"$1/RoundFiveIntegrityTest.java" <<'JAVA'
package me.trae.foundation.database.engine.integration;

import io.lettuce.core.KillArgs;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jooq.exception.DataAccessException;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(45)
final class RoundFiveIntegrityTest {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

    @Test
    void staleCallerCannotOverwriteConcurrentChangesToDifferentProperties() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("mixed", TIERS);
            final Node second = environment.open("mixed", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);
            final UUID id = caller.getId();

            EngineIntegrationEnvironment.save(writer, caller);

            final CountDownLatch start = new CountDownLatch(1);

            final Future<?> counts = executor.submit(() -> {
                await(start);

                for (int index = 0; index < 12; index++) {
                    EngineIntegrationEnvironment.update(writer, caller, item -> item.setCount(item.getCount() + 1));
                }
            });
            final Future<?> groups = executor.submit(() -> {
                await(start);

                for (int index = 0; index < 12; index++) {
                    final String group = "group-%d".formatted(index);

                    EngineIntegrationEnvironment.update(peer, caller, item -> item.setGroup(group));
                }
            });

            start.countDown();

            counts.get(20L, TimeUnit.SECONDS);
            groups.get(20L, TimeUnit.SECONDS);

            assertEquals(0, caller.getCount());
            assertEquals("before", caller.getGroup());
            assertEquals(12, peer.findById(id).orElseThrow().getCount());

            for (final Tier tier : Set.of(Tier.REDIS, Tier.POSTGRES)) {
                final Item stored = peer.findById(id, tier).orElseThrow();

                assertEquals(12, stored.getCount());
                assertEquals("group-11", stored.getGroup());
                assertTrue(peer.findAllByProperty(Properties.GROUP, "before", tier).isEmpty());
                assertEquals(id, peer.findByProperty(Properties.GROUP, "group-11", tier).orElseThrow().getId());
                assertEquals(id, peer.findByProperty(Properties.CODE, "code-0", tier).orElseThrow().getId());
            }

            final Long revision = first.postgres.getContext().fetchSingle("select revision from %s".formatted(environment.namespace)).get(0, Long.class);

            assertEquals(25L, revision);
        }
    }

    @Test
    void rejectedConsumerNeverExposesItsWorkingCopyToWarmPeerReads() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("rejection", TIERS);
            final Node second = environment.open("rejection", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder reader = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);
            final UUID id = caller.getId();

            caller.setMemory("original-memory");

            EngineIntegrationEnvironment.save(writer, caller);

            assertEquals("original-memory", reader.findById(id).orElseThrow().getMemory());

            final CountDownLatch changed = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final IllegalArgumentException rejection = new IllegalArgumentException("Injected consumer rejection");
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Future<?> updating = executor.submit(() -> writer.update(caller, item -> {
                item.setCode("discarded");
                item.setGroup("discarded");
                item.setMemory("discarded");
                item.setCount(99);

                changed.countDown();

                await(release);

                throw rejection;
            }, () -> fail("Rejected consumer completed successfully"), failure::set));

            try {
                await(changed);

                final Future<?> reading = executor.submit(() -> {
                    for (int attempt = 0; attempt < 20; attempt++) {
                        assertOriginal(reader.findById(id).orElseThrow());
                    }
                });

                reading.get(4L, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }

            updating.get(10L, TimeUnit.SECONDS);

            assertSame(rejection, failure.get());
            assertOriginal(caller);
            assertOriginal(reader.findById(id).orElseThrow());
            assertOriginal(reader.findById(id, Tier.REDIS).orElseThrow());

            final Item persisted = reader.findById(id, Tier.POSTGRES).orElseThrow();

            assertEquals("code-0", persisted.getCode());
            assertEquals(0, persisted.getCount());
            assertTrue(reader.findByProperty(Properties.CODE, "discarded").isEmpty());

            EngineIntegrationEnvironment.update(reader, caller, item -> {
                item.setCode("discarded");
                item.setCount(1);
            });

            assertEquals(id, writer.findByProperty(Properties.CODE, "discarded").orElseThrow().getId());
            assertEquals(1, writer.findById(id, Tier.POSTGRES).orElseThrow().getCount());
        }
    }

    @Test
    void deleteFollowingAnInFlightUpdateRemovesTheCommittedEntityAndIndexes() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("delete", TIERS);
            final Node second = environment.open("delete", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);

            EngineIntegrationEnvironment.save(writer, caller);

            assertTrue(peer.findById(caller.getId()).isPresent());

            final CountDownLatch changed = new CountDownLatch(1);
            final CountDownLatch deleting = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final Future<?> update = executor.submit(() -> EngineIntegrationEnvironment.update(writer, caller, item -> {
                item.setCode("changed");
                item.setGroup("changed");

                changed.countDown();

                await(release);
            }));

            try {
                await(changed);

                final Future<?> delete = executor.submit(() -> {
                    deleting.countDown();

                    EngineIntegrationEnvironment.delete(peer, caller);
                });

                await(deleting);

                assertTrue(awaitAdvisoryWait(first), "Delete did not contend for the writer's advisory lock");

                release.countDown();

                update.get(12L, TimeUnit.SECONDS);
                delete.get(12L, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }

            assertTrue(writer.findById(caller.getId()).isEmpty());
            assertTrue(peer.findById(caller.getId(), Tier.POSTGRES).isEmpty());
            assertTrue(peer.findByProperty(Properties.CODE, "code-0").isEmpty());
            assertTrue(peer.findByProperty(Properties.CODE, "changed").isEmpty());
            assertTrue(peer.findAllByProperty(Properties.GROUP, "changed").isEmpty());

            final Item replacement = new Item(UUID.randomUUID());

            replacement.setCode("changed");

            EngineIntegrationEnvironment.save(writer, replacement);

            assertEquals(replacement.getId(), peer.findByProperty(Properties.CODE, "changed", Tier.REDIS).orElseThrow().getId());
        }
    }

    @Test
    void repeatedConnectionInterruptionsAllowLaterIndexedMutations() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node first = environment.open("reconnect", TIERS);
            final Node second = environment.open("reconnect", TIERS);
            final ItemHolder writer = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = second.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item caller = RunDatabaseBenchmark.item(0);
            final UUID id = caller.getId();

            EngineIntegrationEnvironment.save(writer, caller);

            for (int cycle = 1; cycle <= 3; cycle++) {
                final long clientId = first.redis.getCommands().clientId();

                assertEquals(1L, second.redis.getCommands().clientKill(new KillArgs().id(clientId)));
                assertNotEquals(clientId, first.redis.getCommands().clientId());

                final int pid = first.postgres.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);

                assertEquals(Boolean.TRUE, second.postgres.getContext().fetchSingle("select pg_terminate_backend(?, 3000)", pid).get(0, Boolean.class));

                assertNotEquals(pid, backendPidAfterReconnect(first));

                verifyRecoveredMutation(writer, peer, caller, cycle);
            }
        }
    }

    private static boolean awaitAdvisoryWait(final Node node) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4L);

        while (System.nanoTime() < deadline) {
            final Boolean waiting = node.postgres.getContext().fetchSingle("select exists(select 1 from pg_locks where locktype = 'advisory' and not granted and database = (select oid from pg_database where datname = current_database()))").get(0, Boolean.class);

            if (Boolean.TRUE.equals(waiting)) {
                return true;
            }

            Thread.sleep(10L);
        }

        return false;
    }

    private static int backendPidAfterReconnect(final Node node) {
        try {
            return node.postgres.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);
        } catch (final DataAccessException exception) {
            return node.postgres.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);
        }
    }

    private static void verifyRecoveredMutation(final ItemHolder writer, final ItemHolder peer, final Item caller, final int cycle) {
        final String previous = cycle == 1 ? "code-0" : "recovered-%d".formatted(cycle - 1);
        final String code = "recovered-%d".formatted(cycle);

        assertEquals(cycle - 1, writer.findById(caller.getId(), Tier.POSTGRES).orElseThrow().getCount());

        EngineIntegrationEnvironment.update(writer, caller, item -> {
            item.setCount(item.getCount() + 1);
            item.setCode(code);
        });

        for (final Tier tier : Set.of(Tier.REDIS, Tier.POSTGRES)) {
            assertTrue(peer.findByProperty(Properties.CODE, previous, tier).isEmpty());
            assertEquals(cycle, peer.findByProperty(Properties.CODE, code, tier).orElseThrow().getCount());
        }
    }

    private static void assertOriginal(final Item item) {
        assertEquals("code-0", item.getCode());
        assertEquals("before", item.getGroup());
        assertEquals("original-memory", item.getMemory());
        assertEquals(0, item.getCount());
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(8L, TimeUnit.SECONDS), "Timed out waiting for test barrier");
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            fail("Interrupted waiting for test barrier", exception);
        }
    }
}
JAVA
    cat >"$1/SummarizeRoundFiveJfr.java" <<'JAVA'
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

public final class SummarizeRoundFiveJfr {

    private static final Set<String> EVENTS = Set.of("jdk.ExecutionSample", "jdk.ObjectAllocationSample", "jdk.GarbageCollection", "jdk.GCPhasePause", "jdk.CPULoad", "jdk.ThreadCPULoad", "jdk.JavaMonitorEnter", "jdk.ThreadPark", "jdk.SocketRead", "jdk.SocketWrite", "jdk.VirtualThreadPinned", "jdk.ThreadStart", "jdk.ThreadEnd", "jdk.GCHeapSummary");
    private static final List<String> FRAMES = List.of("PropertyRegistry.matchesValue", "PropertyRegistry.changes", "CodeConverter.serialize", "PropertyRegistry.copy", "RedisEntityCodec.decode", "RedisStorage.get", "EntityHolder.findById", "InFlight.execute", "KeyLock.execute", "io.lettuce", "io.netty");

    public static void main(final String[] arguments) throws Exception {
        final List<Path> paths;

        try (final Stream<Path> files = Files.list(Path.of(arguments[0]))) {
            paths = files.filter(file -> file.getFileName().toString().endsWith(".jfr")).sorted().toList();
        }

        System.out.println("recording,event,stack_filter,samples,sum_event_duration_ms,sum_allocation_sample_weight");

        for (final Path path : paths) {
            summarize(path);
        }
    }

    private static void summarize(final Path path) throws Exception {
        final List<String> events = EVENTS.stream().sorted().toList();
        final long[][] counts = new long[events.size()][FRAMES.size() + 1];
        final long[][] durations = new long[events.size()][FRAMES.size() + 1];
        final long[][] allocation = new long[events.size()][FRAMES.size() + 1];

        try (final RecordingFile file = new RecordingFile(path)) {
            while (file.hasMoreEvents()) {
                final RecordedEvent entry = file.readEvent();
                final int event = events.indexOf(entry.getEventType().getName());

                if (event < 0) {
                    continue;
                }

                final long duration = entry.getDuration().toNanos();
                final long weight = entry.hasField("weight") ? entry.getLong("weight") : 0L;

                counts[event][0]++;
                durations[event][0] += duration;
                allocation[event][0] += weight;

                final RecordedStackTrace trace = entry.getStackTrace();
                if (trace == null) {
                    continue;
                }

                final List<String> frames = trace.getFrames().stream().map(frame -> frame.getMethod().getType().getName() + "." + frame.getMethod().getName()).toList();

                for (int index = 0; index < FRAMES.size(); index++) {
                    final String filter = FRAMES.get(index);

                    if (frames.stream().anyMatch(frame -> frame.contains(filter))) {
                        counts[event][index + 1]++;
                        durations[event][index + 1] += duration;
                        allocation[event][index + 1] += weight;
                    }
                }
            }
        }

        for (int index = 0; index < events.size(); index++) {
            for (int frame = 0; frame <= FRAMES.size(); frame++) {
                if (frame > 0 && counts[index][frame] == 0L) {
                    continue;
                }

                System.out.printf(Locale.ROOT, "%s,%s,%s,%d,%.6f,%d%n", path.getFileName(), events.get(index), frame == 0 ? "all" : FRAMES.get(frame - 1), counts[index][frame], durations[index][frame] / 1_000_000.0, allocation[index][frame]);
            }
        }
    }
}
JAVA
}

cat >"$work/report.py" <<'PY'
import csv
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

root = Path(sys.argv[1])
mode = sys.argv[2]

def read(name):
    path = root / name
    return path.read_text(encoding="utf-8-sig", errors="replace") if path.exists() else ""

def table(name):
    return list(csv.DictReader(read(name).splitlines()))

def write(name, data):
    if not data:
        return
    fieldnames = list(dict.fromkeys(key for row in data for key in row))
    with (root / name).open("w", newline="") as stream:
        out = csv.DictWriter(stream, fieldnames=fieldnames)
        out.writeheader()
        out.writerows(data)

stages = {row["phase"]: int(row["exit_code"]) for row in table("phases.csv")}
integration_log = read("engine-tests.log")
junit = {}
for state in ("found", "started", "successful", "failed", "skipped", "aborted"):
    matches = re.findall(r"\[\s*(\d+)\s+tests?\s+" + state + r"\s*\]", integration_log)
    junit[state] = int(matches[-1]) if matches else None
write("engine-integration.csv", [junit])

modules = defaultdict(lambda: dict(tests=0, passed=0, failed=0, skipped=0))
for row in table("surefire.csv"):
    counters = modules[row["module"]]
    count = int(row.get("tests") or row["cases"])
    faults = int(row["failures"]) + int(row["errors"])
    skipped = int(row["skipped"])
    for key, value in dict(tests=count, passed=count-faults-skipped, failed=faults, skipped=skipped).items():
        counters[key] += value
surefire = sum(row["tests"] for row in modules.values())
if junit["found"] is not None:
    engine = modules["Database-Engine"]
    for key, state in (("tests", "found"), ("passed", "successful"), ("failed", "failed"), ("skipped", "skipped")):
        engine[key] += junit[state] or 0
    if junit["aborted"]:
        engine["aborted"] = junit["aborted"]
test_clean = (
    surefire == 42 and junit["found"] == 48 and junit["successful"] == 48
    and stages.get("maven-tests") == 0 and stages.get("engine-tests") == 0
    and all(row["tests"] == row["passed"] for row in modules.values())
)
for row in modules.values():
    row["verified_score"] = "10/10" if test_clean else "NOT SCORED"
write("module-results.csv", [{"module": module, **row} for module, row in sorted(modules.items())])

legacy = []
for name in ("benchmark-reads", "benchmark-mutations"):
    lines = [line for line in read(name + ".log").splitlines() if re.match(r"^phase,workers,|^[a-z][a-z-]+,\d+,\d+,", line)]
    rows = list(csv.DictReader(lines))
    write(name + ".csv", rows)
    legacy.extend(rows)

warm = []
ordered = table("warm-run-order.csv")
for order in ordered:
    lines = [line for line in read(order["phase"] + ".log").splitlines() if re.match(r"^(classification|measured|warm-up),", line)]
    warm.extend(dict(order, **row) for row in csv.DictReader(lines))
write("warm-read-raw.csv", warm)
measured = [row for row in warm if row["classification"] == "measured"]
groups = defaultdict(list)
for row in measured:
    groups[row["revision"], row["workers"]].append(row)
stats = []
for (revision, workers), rows in groups.items():
    for metric in ("ops_sec", "p99_ms", "jvm_bytes_op", "jvm_cpu_ns_op", "gc_ms"):
        values = sorted(float(row[metric]) for row in rows if row[metric] and float(row[metric]) >= 0)
        if not values:
            continue
        mean = statistics.mean(values)
        sd = statistics.stdev(values) if len(values) > 1 else None
        quartiles = statistics.quantiles(values, n=4, method="inclusive") if len(values) > 1 else [values[0]] * 3
        stats.append(dict(revision=revision, workers=workers, metric=metric, runs=len(values), median=statistics.median(values), mean=mean, min=values[0], max=values[-1], sample_sd=sd, iqr=quartiles[2]-quartiles[0], cv_percent=100*sd/mean if sd is not None and mean else None))
write("warm-read-summary.csv", stats)
pairs = defaultdict(dict)
for row in measured:
    pairs[row["workers"], row["run"]][row["revision"]] = row
comparison = []
for (workers, run), pair in pairs.items():
    if not {"R3", "R4"} <= pair.keys():
        continue
    for metric in ("ops_sec", "p99_ms", "jvm_bytes_op", "jvm_cpu_ns_op", "gc_ms"):
        old, new = [float(pair[label][metric]) for label in ("R3", "R4")]
        comparison.append(dict(workers=workers, run=run, metric=metric, r3=old, r4=new, delta=new-old, percent=100*(new-old)/old if old > 0 else None))
write("warm-read-pairs.csv", comparison)
profile_rows = [line for line in read("jfr-summary.log").splitlines() if line.startswith("recording,") or re.match(r"^warm-[^,]+[.]jfr,", line)]
if profile_rows:
    (root / "jfr-event-summary.csv").write_text("\n".join(profile_rows) + "\n")
host_rows = [row for row in table("resource-usage.csv") if not row["container"]]
if host_rows:
    stats_host = [
        f"Minimum sampled available host memory, MiB: {min(int(row['host_free_mib']) for row in host_rows)}",
        f"Peak sampled host CPU, percent: {max(float(row['host_cpu_pct']) for row in host_rows)}",
        f"Peak sampled sum of immediate child RSS, KiB: {max(int(row['process_rss_kib']) for row in host_rows)}",
    ]
    (root / "resource-summary.txt").write_text("\n".join(stats_host) + "\n")

legacy_calls = sum(int(row["attempts"]) for row in legacy)
legacy_errors = sum(int(row["errors"]) for row in legacy)
warm_calls = sum(int(row["completed"]) for row in measured)
warm_errors = sum(int(row["failed"]) for row in measured)
expected_warm = 20 if not ordered or any(row["revision"] in ("R3", "R4") for row in ordered) else 10
full_clean = (
    len(legacy) == 48 and legacy_calls == 580000 and legacy_errors == 0
    and len(measured) == expected_warm and warm_errors == 0
    and all(stages.get(row["phase"]) == 0 and (root / row["jfr"]).is_file() for row in ordered)
    and all(stages.get(name) == 0 for name in ("benchmark-reads", "benchmark-mutations", "retention", "jfr-summary"))
)
gate = test_clean and (mode == "tests-only" or full_clean)
categories = (
    "Functional correctness", "Data integrity", "Thread safety", "Distributed concurrency",
    "Cache consistency", "Index correctness", "Tenant isolation", "Serialization and ValueConverters",
    "Fault tolerance", "Crash recovery", "Resource management",
)
score = "100/100" if test_clean and mode == "full" and full_clean else "NOT SCORED"
write("verified-scores.csv", [{"category": name, "score": score} for name in (*categories, "Overall")])
test_passed = sum(row["passed"] for row in modules.values())
test_failed = sum(row["failed"] for row in modules.values())
test_skipped = sum(row["skipped"] + row.get("aborted", 0) for row in modules.values())
test_blocked = max(0, 90 - sum(row["tests"] for row in modules.values()))
warmup_calls = sum(int(row["completed"]) for row in warm if row["classification"] == "warm-up")
summary = [
    f"Mode: {mode}",
    f"Tested gate: {'PASS' if gate else 'FAIL OR INCOMPLETE'}",
    f"Tests: passed {test_passed}, failed {test_failed}, skipped/aborted {test_skipped}, expected cases missing {test_blocked}",
    f"Original benchmark matrix: {len(legacy)}/48 phases, {legacy_calls} attempted calls, {legacy_errors if legacy_calls else 'not measured'} errors",
    f"Sustained warm: {len(measured)}/{expected_warm} measured runs, {warm_calls} calls, {warm_errors if warm_calls else 'not measured'} errors; warm-ups excluded ({warmup_calls} calls)",
    "Historical controlled comparison: " + ("20 measured R3/R4 runs" if len(measured) == 20 and comparison else "not verified"),
    f"Retention and lifecycle: {'PASS' if stages.get('retention') == 0 else 'failed or not run'}",
    f"Verified technical score ({'full' if mode == 'full' else 'regression-only'} scope): {score}",
    "Scores summarize the predefined checks. Dedicated-server capacity and multi-day reliability are not scored.",
]
(root / "summary.txt").write_text("\n".join(summary) + "\n")
packet = ["Foundation Database dedicated-server evidence", ""]
for name in (
    "summary.txt", "environment.txt", "phases.csv", "module-results.csv", "surefire.csv",
    "engine-integration.csv", "verified-scores.csv", "benchmark-reads.csv", "benchmark-mutations.csv",
    "warm-read-raw.csv", "warm-read-summary.csv", "warm-read-pairs.csv",
    "memory-retention.csv", "lifecycle-retention.csv", "resource-summary.txt", "safeguards.txt",
):
    content = read(name).strip()
    if content:
        packet.extend((f"--- {name} ---", content, ""))
for name, status in stages.items():
    if status:
        packet.extend((f"--- {name}.log (exit {status}, last 100 lines) ---", "\n".join(read(name + ".log").splitlines()[-100:]), ""))
(root / "chatgpt-evidence.txt").write_text("\n".join(packet))
sys.exit(0 if gate else 1)
PY

check_headroom bootstrap
JAVA_HOME_VALUE=${JAVA_HOME:-}
prepare_jdk >"$results/jdk.log" 2>&1 || { cat "$results/jdk.log" >&2; exit 1; }
{
    date -u +start_utc=%FT%TZ
    printf 'Repository: %s\nRequested ref: %s\n' "$repo" "$ref"
    uname -srmo
    grep -E '^(NAME|VERSION)=' /etc/os-release
    lscpu
    grep -E '^(MemTotal|MemAvailable):' /proc/meminfo
    df -h "$output"
    java -version
    mvn -version
    docker info --format 'Docker {{.ServerVersion}}, CPUs {{.NCPU}}, memory bytes {{.MemTotal}}'
    printf 'Standalone integration JVMs use explicit Mockito premain; guarded test Docker restart; fail-fast preflight.\n'
    printf 'JVM: -Xms256m -Xmx1g -XX:+UseG1GC\nRunner scope: 2 CPUs, 3 GiB, 384 tasks, no swap, low CPU and idle I/O priority\nBackends: 1 CPU and 2 GiB per container, no swap, private bridge, authenticated explicitly bound loopback ports (stable across restarts); PostgreSQL 4 connections per Engine; Redis AOF everysec\n'
    printf 'Host abort thresholds: below 8 GiB available RAM, below 10 GiB free on a working filesystem, or sustained host CPU at or above 85%% for 15 seconds\n'
    printf 'Original matrix: 48 fixed-work phases, 1/10/100/1000 workers. Sustained warm phases: 5 seconds or 750000 calls, 1/1000 virtual workers. Retention: 180 seconds, 10 workers, 2000 entities, 20 churn cycles, 10 lifecycles.\n'
} >"$results/environment.txt" 2>&1

src=$work/Foundation
run clone 240 git clone --quiet --no-checkout "$repo" "$src"
run checkout 120 git -C "$src" checkout --detach "$ref"
commit=$(git -C "$src" rev-parse HEAD)
printf 'Tested commit: %s\n' "$commit" >>"$results/environment.txt"
for artifact in benchmark-environment.txt benchmark-results.csv benchmark-mutations.csv; do
    historical_path=Database/Database-Engine/src/test/$artifact
    if git -C "$src" cat-file -e "$r4:$historical_path" 2>/dev/null; then
        git -C "$src" show "$r4:$historical_path" >"$results/windows-round4-$artifact"
    fi
done
fixture=$src/Database/Database-Engine/src/test/integration
for file in RunEngineIntegration.java RunDatabaseBenchmark.java RunMutationBenchmark.java EngineIntegrationEnvironment.java; do
    [[ -f $fixture/$file ]] || { echo 'This revision does not have the six-module benchmark harness.' >&2; exit 2; }
done

timeout 10s docker image inspect "$postgres_image" >/dev/null 2>&1 || run pull-postgres 240 docker pull "$postgres_image"
timeout 10s docker image inspect "$redis_image" >/dev/null 2>&1 || run pull-redis 240 docker pull "$redis_image"
docker_resources_possible=1
run create-network 30 docker network create --driver bridge --opt com.docker.network.bridge.gateway_mode_ipv4=nat --label "$label=$suffix" "$network"
container_limits=(--memory 2g --memory-swap 2g --cpus 1 --pids-limit 256 --log-driver local --log-opt max-size=10m --log-opt max-file=2)
# Ask the kernel for two distinct unused loopback ports, then publish explicit
# host ports. Docker's omitted host-port syntax may reallocate on restart.
# If another process wins the bind race, docker run fails; never stop that process.
port_pair=$(python3 - <<'PYPORTS'
import socket
with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as pg, socket.socket(socket.AF_INET, socket.SOCK_STREAM) as redis:
    pg.bind(("127.0.0.1", 0))
    redis.bind(("127.0.0.1", 0))
    print(pg.getsockname()[1], redis.getsockname()[1])
PYPORTS
)
read -r pg_port redis_port <<<"$port_pair"
[[ $pg_port =~ ^[0-9]+$ && $redis_port =~ ^[0-9]+$ && $pg_port != "$redis_port" ]] || { echo 'Could not select distinct backend ports.' >&2; exit 1; }
export POSTGRES_PASSWORD=$FOUNDATION_TEST_POSTGRES_PASSWORD
run start-postgres 45 docker run -d --label "$label=$suffix" --name "$pg" --network "$network" "${container_limits[@]}" -p "127.0.0.1:$pg_port:5432" -e POSTGRES_USER=foundation_test -e POSTGRES_PASSWORD "$postgres_image"
unset POSTGRES_PASSWORD
printf 'appendonly yes\nappendfsync everysec\nrequirepass %s\n' "$FOUNDATION_TEST_REDIS_PASSWORD" >"$work/redis.conf"
chmod 0444 "$work/redis.conf"
run start-redis 45 docker run -d --label "$label=$suffix" --name "$redis" --network "$network" "${container_limits[@]}" -p "127.0.0.1:$redis_port:6379" --mount "type=bind,src=$work/redis.conf,dst=/tmp/foundation-redis.conf,readonly" "$redis_image" redis-server /tmp/foundation-redis.conf
export REDISCLI_AUTH=$FOUNDATION_TEST_REDIS_PASSWORD PGPASSWORD=$FOUNDATION_TEST_POSTGRES_PASSWORD
ready=0
for ((try=0; try<40; try++)); do
    if [[ $(timeout 3s docker exec -e PGPASSWORD "$pg" psql -h 127.0.0.1 -U foundation_test -d postgres -Atqc "select 1" 2>/dev/null) == 1 ]] &&
        [[ $(timeout 3s docker exec -e REDISCLI_AUTH "$redis" redis-cli ping) == PONG ]]; then
        ready=1
        break
    fi
    sleep 1
done
unset REDISCLI_AUTH PGPASSWORD
((ready)) || { echo 'Disposable databases did not become ready.' >&2; exit 1; }

export FOUNDATION_TEST_POSTGRES_CONTAINER=$pg FOUNDATION_TEST_REDIS_CONTAINER=$redis
export FOUNDATION_TEST_POSTGRES_USER=foundation_test FOUNDATION_TEST_POSTGRES_DATABASE=postgres
FOUNDATION_TEST_POSTGRES_PORT=$(timeout 10s docker port "$pg" 5432/tcp | awk -F: '/^127[.]0[.]0[.]1:/ {print $NF}')
FOUNDATION_TEST_REDIS_PORT=$(timeout 10s docker port "$redis" 6379/tcp | awk -F: '/^127[.]0[.]0[.]1:/ {print $NF}')
[[ $FOUNDATION_TEST_POSTGRES_PORT =~ ^[0-9]+$ && $FOUNDATION_TEST_REDIS_PORT =~ ^[0-9]+$ ]] || { echo 'Missing disposable loopback port mapping.' >&2; exit 1; }
[[ $FOUNDATION_TEST_POSTGRES_PORT != "$FOUNDATION_TEST_REDIS_PORT" ]] || { echo 'Unexpected duplicate backend port.' >&2; exit 1; }
[[ $FOUNDATION_TEST_POSTGRES_PORT == "$pg_port" && $FOUNDATION_TEST_REDIS_PORT == "$redis_port" ]] || { echo 'Docker did not preserve requested explicit port bindings.' >&2; exit 1; }
for owned in "$pg" "$redis"; do
    [[ $(docker inspect -f "{{index .Config.Labels \"$label\"}}" "$owned") == "$suffix" ]] || { echo 'Unexpected backend ownership.' >&2; exit 1; }
done
# Verify persisted HostConfig, not merely the current dynamic mapping.
for spec in "$pg:5432:$pg_port" "$redis:6379:$redis_port"; do
    IFS=: read -r owned internal expected <<<"$spec"
    binding=$(timeout 10s docker inspect -f "{{json (index .HostConfig.PortBindings \"$internal/tcp\")}}" "$owned")
    python3 - "$binding" "$expected" <<'PYBIND'
import json, sys
assert json.loads(sys.argv[1]) == [{"HostIp": "127.0.0.1", "HostPort": sys.argv[2]}], "Unexpected persistent Docker port configuration"
PYBIND
done
export FOUNDATION_TEST_POSTGRES_PORT FOUNDATION_TEST_REDIS_PORT
unset FOUNDATION_TEST_REDIS_USERNAME
{
    printf 'Disposable backend ports: PostgreSQL=%s Redis=%s (loopback only)\n' "$FOUNDATION_TEST_POSTGRES_PORT" "$FOUNDATION_TEST_REDIS_PORT"
    timeout 10s docker exec "$pg" postgres --version
    timeout 10s docker exec "$redis" redis-server --version
    timeout 10s docker image inspect -f '{{.Id}} {{json .RepoDigests}}' "$postgres_image" "$redis_image"
} >>"$results/environment.txt"

mkdir -p "$work/embedded" "$work/classes"
emit_harness "$work/embedded"
export MAVEN_OPTS='-Xmx768m -XX:+UseG1GC'
printf '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"/>\n' >"$work/settings.xml"
maven=(mvn -B -ntp -s "$work/settings.xml" -gs "$work/settings.xml" "-Dmaven.repo.local=$work/m2" -f "$src/Database/pom.xml")
failed=0
run maven-tests 480 "${maven[@]}" -fae '-DargLine=-Xmx1g -XX:+UseG1GC' test || failed=1
python3 - "$src" "$work" "$results" <<'PY'
import csv, os, sys
from pathlib import Path
import xml.etree.ElementTree as ET

src, work, output = map(Path, sys.argv[1:])
entries = []
with (output / "surefire.csv").open("w", newline="") as stream:
    out = csv.writer(stream)
    out.writerow(("module", "suite", "tests", "failures", "errors", "skipped"))
    for module in "API Local Redis Postgres Concurrency Engine".split():
        for report in sorted((src / "Database" / f"Database-{module}" / "target/surefire-reports").glob("TEST-*.xml")):
            root = ET.parse(report).getroot()
            out.writerow((f"Database-{module}", root.get("name"), *(root.get(key, "0") for key in ("tests", "failures", "errors", "skipped"))))
            prop = root.find("./properties/property[@name='surefire.test.class.path']")
            if prop is not None:
                entries.extend(prop.get("value").split(os.pathsep))
main_outputs = [str(src / "Database" / f"Database-{module}" / "target/classes") for module in "API Local Redis Postgres Concurrency Engine".split()]
if not all(Path(path).is_dir() for path in main_outputs):
    raise SystemExit("One or more reactor output directories are missing")
entries = list(dict.fromkeys([*main_outputs, *(entry for entry in entries if entry)]))
engine = next((Path(entry) for entry in entries if Path(entry).name.startswith("junit-platform-engine-")), None)
if engine is None:
    raise SystemExit("No usable Surefire classpath. See maven-tests.log.")
version = engine.name.removeprefix("junit-platform-engine-").removesuffix(".jar")
launcher = engine.parents[2] / "junit-platform-launcher" / version / f"junit-platform-launcher-{version}.jar"
(work / "classpath").write_text(os.pathsep.join([*entries, str(launcher)]))
(work / "launcher").write_text(str(launcher))
(work / "junit-version").write_text(version)
PY
classpath=$(<"$work/classpath")
if [[ ! -f $(<"$work/launcher") ]]; then
    run junit-launcher 120 "${maven[@]}" -N dependency:get "-Dartifact=org.junit.platform:junit-platform-launcher:$(<"$work/junit-version")" -Dtransitive=false
fi
files=("$fixture"/*.java "$work/embedded"/RoundFive*.java)
run integration-compile 100 javac -J-Xmx512m --release 25 -cp "$classpath" -processorpath "$classpath" -processor 'lombok.launch.AnnotationProcessorHider$AnnotationProcessor' -d "$work/classes" "${files[@]}"
cp_test=$work/classes:$classpath
# Surefire can attach Mockito in its own JVM; standalone integration JVMs and the
# crash-test child must not depend on Linux ptrace/self-attach permissions.
mockito_agent=$(python3 - "$classpath" <<'PYAGENT'
import os, sys, zipfile
from pathlib import Path
paths = [Path(x) for x in sys.argv[1].split(os.pathsep) if Path(x).name.startswith("mockito-core-") and x.endswith(".jar")]
if len(paths) != 1:
    raise SystemExit(f"Expected exactly one Mockito core jar, found {len(paths)}")
with zipfile.ZipFile(paths[0]) as jar:
    manifest = jar.read("META-INF/MANIFEST.MF").decode()
    if "Premain-Class:" not in manifest:
        raise SystemExit("Mockito jar has no premain agent")
print(paths[0])
PYAGENT
)
export JDK_JAVA_OPTIONS="-javaagent:$mockito_agent"
# Only the test-owned containers may be restarted by the integration harness.
# The controller continues using the original Docker CLI and verified local socket.
mkdir -p "$work/test-bin"
export FOUNDATION_RUN_DOCKER=$real_docker FOUNDATION_RUN_LABEL=$label FOUNDATION_RUN_OWNER=$suffix
FOUNDATION_RUN_PG_ID=$(docker inspect -f '{{.Id}}' "$pg")
FOUNDATION_RUN_REDIS_ID=$(docker inspect -f '{{.Id}}' "$redis")
[[ $FOUNDATION_RUN_PG_ID =~ ^[a-f0-9]{64}$ && $FOUNDATION_RUN_REDIS_ID =~ ^[a-f0-9]{64}$ ]]
export FOUNDATION_RUN_PG_ID FOUNDATION_RUN_REDIS_ID
cat >"$work/test-bin/docker" <<'DOCKERGUARD'
#!/usr/bin/env bash
set -Eeuo pipefail
[[ $# == 5 && $1 == restart && $2 == --timeout && $3 == 5 && $4 == -- ]] || { echo 'Test Docker guard: command denied' >&2; exit 125; }
case "$5" in
    "$FOUNDATION_TEST_POSTGRES_CONTAINER") id=$FOUNDATION_RUN_PG_ID; internal=5432; port=$FOUNDATION_TEST_POSTGRES_PORT ;;
    "$FOUNDATION_TEST_REDIS_CONTAINER") id=$FOUNDATION_RUN_REDIS_ID; internal=6379; port=$FOUNDATION_TEST_REDIS_PORT ;;
    *) echo 'Test Docker guard: container denied' >&2; exit 125 ;;
esac
[[ $("$FOUNDATION_RUN_DOCKER" inspect -f "{{index .Config.Labels \"$FOUNDATION_RUN_LABEL\"}}" "$id") == "$FOUNDATION_RUN_OWNER" ]] || exit 125
[[ $("$FOUNDATION_RUN_DOCKER" port "$id" "$internal/tcp") == "127.0.0.1:$port" ]] || exit 125
"$FOUNDATION_RUN_DOCKER" restart --timeout 5 -- "$id"
[[ $("$FOUNDATION_RUN_DOCKER" port "$id" "$internal/tcp") == "127.0.0.1:$port" ]] || { echo 'Disposable backend port changed after restart' >&2; exit 125; }
DOCKERGUARD
chmod 0700 "$work/test-bin/docker"
# Scope PATH override to Java test commands, not the campaign controller.
test_java=(env "PATH=$work/test-bin:$PATH" java)
flags=(-Xms256m -Xmx1g -XX:+UseG1GC)
package=me.trae.foundation.database.engine.integration
# Smoke test the exact integration classpath, Mockito agent, host ports and providers.
cat >"$work/embedded/RunnerPreflight.java" <<'JAVASMOKE'
package me.trae.foundation.database.engine.integration;
import java.util.Set;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.coherence.CoherenceScope;
public final class RunnerPreflight {
    public static void main(String[] args) {
        try (var environment = new EngineIntegrationEnvironment()) {
            var node = environment.open("preflight", Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES));
            if (!"PONG".equals(node.redis.getCommands().ping())) throw new IllegalStateException("Redis preflight failed");
            if (!Integer.valueOf(1).equals(node.postgres.getContext().fetchSingle("select 1").get(0, Integer.class))) throw new IllegalStateException("PostgreSQL preflight failed");
            var holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            var item = RunDatabaseBenchmark.item(0);
            EngineIntegrationEnvironment.save(holder, item);
            if (holder.findById(item.getId()).isEmpty()) throw new IllegalStateException("Holder preflight failed");
            EngineIntegrationEnvironment.delete(holder, item);
            System.out.println("Integration preflight passed");
        }
    }
}
JAVASMOKE
run preflight-compile 60 javac -J-Xmx512m --release 25 -proc:none -cp "$cp_test" -d "$work/classes" "$work/embedded/RunnerPreflight.java"
run integration-preflight 60 "${test_java[@]}" "${flags[@]}" -cp "$cp_test" "$package.RunnerPreflight" || { echo 'Integration preflight failed. See integration-preflight.log; benchmarks not started.' >&2; exit 1; }
run engine-tests 210 "${test_java[@]}" "${flags[@]}" -cp "$cp_test" "$package.RunEngineIntegration" || { echo 'Engine regression failed; benchmarks not started.' >&2; exit 1; }
((failed == 0)) || { echo 'Maven regression failed; benchmarks not started.' >&2; exit 1; }
python3 - "$results" <<'PYCHECK'
import csv, re, sys
from pathlib import Path
root = Path(sys.argv[1])
rows = list(csv.DictReader((root / "surefire.csv").open()))
if sum(int(r["tests"]) for r in rows) != 42 or any(int(r[k]) for r in rows for k in ("failures", "errors", "skipped")):
    raise SystemExit("Maven regression incomplete; benchmarks not started")
log = (root / "engine-tests.log").read_text(errors="replace")
for state, expected in (("found", 48), ("successful", 48), ("failed", 0), ("skipped", 0), ("aborted", 0)):
    matches = re.findall(r"\[\s*(\d+)\s+tests?\s+" + state + r"\s*\]", log)
    if not matches or int(matches[-1]) != expected:
        raise SystemExit(f"Engine regression incomplete ({state}); benchmarks not started")
PYCHECK
if [[ $mode == tests-only ]]; then exit "$failed"; fi
[[ ! -s $results/safeguards.txt ]] || exit 1

run benchmark-reads 600 "${test_java[@]}" "${flags[@]}" -cp "$cp_test" "$package.RunDatabaseBenchmark" || exit 1
[[ ! -s $results/safeguards.txt ]] || exit 1
sleep 3
run benchmark-mutations 600 "${test_java[@]}" "${flags[@]}" -cp "$cp_test" "$package.RunMutationBenchmark" || exit 1
[[ ! -s $results/safeguards.txt ]] || exit 1

mkdir -p "$results/profiling"
variants=(target)
if git -C "$src" cat-file -e "$r4^{commit}" 2>/dev/null &&
    git -C "$src" diff --quiet "$r4" "$commit" -- ':(glob)Database/**/src/main/**' ':(glob)Database/**/pom.xml' pom.xml lombok.config &&
    git -C "$src" cat-file -e "$r3^{commit}" 2>/dev/null; then
    mapfile -t historical < <(git -C "$src" diff --name-only "$r3" "$r4" -- ':(glob)Database/**/src/main/**' ':(glob)Database/**/pom.xml' pom.xml lombok.config)
    if [[ ${#historical[@]} -eq 2 && ${historical[0]:-} == */IndexRegistry.java && ${historical[1]:-} == */PropertyRegistry.java ]]; then
        mkdir "$work/r3-source" "$work/r3-classes"
        for file in "${historical[@]}"; do
            git -C "$src" show "$r3:$file" >"$work/r3-source/$(basename -- "$file")"
        done
        run round3-compile 90 javac -J-Xmx512m --release 25 -cp "$classpath" -processorpath "$classpath" -processor 'lombok.launch.AnnotationProcessorHider$AnnotationProcessor' -d "$work/r3-classes" "$work/r3-source/"*.java
        variants=(R3 R4)
    fi
fi
printf 'Sustained warm-read variants: %s\n' "${variants[*]}" >>"$results/environment.txt"
printf 'execution_order,revision,commit,workers,run,phase,jfr\n' >"$results/warm-run-order.csv"
order=0
for workers in 1 1000; do
    for repetition in 1 2 3 4 5; do
        for variant in "${variants[@]}"; do
            sleep 3
            order=$((order+1))
            phase=warm-$workers-$repetition-$variant
            profile=profiling/$phase.jfr
            phase_cp=$cp_test
            phase_commit=$commit
            case $variant in
                R3) phase_cp=$work/r3-classes:$cp_test; phase_commit=$r3 ;;
                R4) phase_commit=$r4 ;;
            esac
            printf '%s,%s,%s,%s,%s,%s,%s\n' "$order" "$variant" "$phase_commit" "$workers" "$repetition" "$phase" "$profile" >>"$results/warm-run-order.csv"
            run "$phase" 100 "${test_java[@]}" "${flags[@]}" -cp "$phase_cp" "$package.RoundFiveWarmReads" "$workers" "$results/$profile" || exit 1
            [[ ! -s $results/safeguards.txt ]] || exit 1
            ((SECONDS < deadline)) || exit 124
        done
    done
done

sleep 3
run retention 650 "${test_java[@]}" "${flags[@]}" -cp "$cp_test" "$package.RoundFiveRetention" "$results" || failed=1
if compgen -G "$results/profiling/*.jfr" >/dev/null; then
    run jfr-summary 90 java -Xmx256m "$work/embedded/SummarizeRoundFiveJfr.java" "$results/profiling" || failed=1
fi
exit "$failed"
