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
ref_supplied=0
output=$PWD
mode=tests-only
postgres_image=postgres@sha256:266d3c257594e195b309ae9d1805e54c788f1d7b375f56bf6c367aac6c917e7b
redis_image=redis@sha256:8da19c7399dca900c6822a1cf30f9d2285585e2c4b457ff4095b0f4500054d3f
limit=2700
min_mib=8192
min_disk_kib=$((10 * 1024 * 1024))
max_host_cpu=85
max_workers=1000
max_entities=10000
max_jvms=2
sample_seconds=5
soak_seconds=0
max_operations=0
rate=500
scope_cpu=200
scope_memory_mib=3072
scope_tasks=384
backend_cpu=1
backend_memory_mib=2048
disk_budget_mib=3072
lifecycle_cycles=0
fault_cycles=0

usage() {
    cat <<'HELP'
Usage: bash run-database-ubuntu.sh [--output DIR] [--ref COMMIT_OR_BRANCH] [PROFILE]

Default: run only the 90-case regression suite on the current six-module revision.
With --benchmarks: also run the 48 original phases, R3/R4 warm-read comparison,
and round-five retention. Run this mode in a production maintenance window.
With --comprehensive: run the current revision, extra integrity tests, workload
and saturation sweeps, recovery and lifecycle checks, with a 30-minute soak.
With --extreme: schedule extended checks and a one-hour soak within six hours.
With --ultimate: schedule the extended checks and a separately bounded 24-hour soak.
Advanced plans stop escalating on headroom, timeout, verification or latency gates.

Advanced options (positive decimal integers):
  --max-workers N (1000, ceiling 100000) --max-entities N (10000, ceiling 10000000)
  --max-jvms N (2, ceiling 100) --sample-seconds N (5) --soak-seconds N
  --max-operations N --rate N (500 per second for paced phases)
  --scope-cpu-percent N (200) --scope-memory-mib N (3072) --scope-tasks N (384)
  --backend-cpus N (1) --backend-memory-mib N (2048) --disk-budget-mib N (3072)
  --lifecycle-cycles N --fault-cycles N
The JVM count and dataset ceilings are reduced explicitly by capacity gates.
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
        --ref) [[ $# -ge 2 ]] || { usage >&2; exit 2; }; ref=$2; ref_supplied=1; shift 2 ;;
        --tests-only) mode=tests-only; shift ;;
        --benchmarks) mode=full; shift ;;
        --comprehensive|--extreme|--ultimate) mode=${1#--}; shift ;;
        --max-workers|--max-entities|--max-jvms|--sample-seconds|--soak-seconds|--max-operations|--rate|--scope-cpu-percent|--scope-memory-mib|--scope-tasks|--backend-cpus|--backend-memory-mib|--disk-budget-mib|--lifecycle-cycles|--fault-cycles)
            [[ $# -ge 2 && $2 =~ ^[1-9][0-9]{0,9}$ ]] || { echo "Expected a positive decimal integer for $1" >&2; exit 2; }
            parameter=${1#--}
            case "$parameter" in
                scope-cpu-percent) parameter=scope-cpu ;;
                backend-cpus) parameter=backend-cpu ;;
            esac
            printf -v "${parameter//-/_}" '%s' "$2"
            shift 2 ;;
        --help|-h) usage; exit 0 ;;
        *) printf 'Unknown option: %s\n' "$1" >&2; usage >&2; exit 2 ;;
    esac
done

advanced=0
case "$mode" in
    comprehensive) advanced=1; limit=5400; default_soak=1800; default_operations=3000000; default_lifecycle=25; default_faults=1 ;;
    extreme) advanced=1; limit=21000; default_soak=3600; default_operations=10000000; default_lifecycle=100; default_faults=3 ;;
    ultimate) advanced=1; limit=2700; default_soak=86400; default_operations=50000000; default_lifecycle=100; default_faults=3 ;;
esac
if ((advanced)); then
    if ((!ref_supplied)); then ref=origin/HEAD; fi
    ((soak_seconds > 0)) || soak_seconds=$default_soak
    ((max_operations > 0)) || max_operations=$default_operations
    ((lifecycle_cycles > 0)) || lifecycle_cycles=$default_lifecycle
    ((fault_cycles > 0)) || fault_cycles=$default_faults
fi
if [[ $mode == tests-only ]] && ((!ref_supplied)); then ref=origin/HEAD; fi
if ((max_workers > 100000 || max_entities < 2 || max_entities > 10000000 || max_jvms > 100 || sample_seconds > 60 ||
     max_operations > 1000000000 || soak_seconds > 86400 || rate > 1000000 || lifecycle_cycles > 3000 || fault_cycles > 30 ||
     scope_memory_mib < 1024 || backend_memory_mib < 256 || scope_tasks < 64)); then
    echo 'One or more limits are outside supported bounds.' >&2
    exit 2
fi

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
        timeout -k 5s 60s python3 "$work/report.py" "$results" "$mode" || status=1
    fi
    if ((advanced)) && [[ -f $work/round6-report.py ]]; then
        printf 'container_cleanup_failed=%s\n' "$cleanup_failed" >"$results/audit.txt"
        timeout -k 5s 90s python3 "$work/round6-report.py" "$results" "$mode" "$soak_seconds" || status=1
    fi
    printf 'exit_code=%s\nwall_seconds=%s\nmode=%s\ncommit=%s\ncontainer_cleanup_failed=%s\n' "$status" "$SECONDS" "$mode" "$commit" "$cleanup_failed" >"$results/run-status.txt"
    if [[ -f $results/chatgpt-evidence.txt ]]; then
        printf '\n--- run-status.txt ---\n' >>"$results/chatgpt-evidence.txt"
        cat "$results/run-status.txt" >>"$results/chatgpt-evidence.txt"
    fi
    # Surefire XML stays under the private scratch directory. Export only selected report fields.
    timeout -k 5s 60s python3 - "$results" <<'PY'
import os
from pathlib import Path
import sys

root = Path(sys.argv[1])
secrets = [os.environ.get(name, "").encode() for name in ("FOUNDATION_TEST_POSTGRES_PASSWORD", "FOUNDATION_TEST_REDIS_PASSWORD")]
for secret in filter(None, secrets):
    for path in root.rglob("*"):
        if path.is_file() and path.suffix in (".txt", ".log", ".csv", ".json", ".md"):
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
    timeout -k 10s 180s nice -n 10 ionice -c 3 tar -czf "$archive" -C "$output" "$suffix" || status=1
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

check_campaign_disk() {
    local measured container id
    measured=$(du -sk -- "$work" "$results" | awk '{sum+=$1} END{print sum+0}')
    for container in "$pg" "$redis"; do
        case "$container" in
            "$pg") id=${FOUNDATION_RUN_PG_ID:-} ;;
            "$redis") id=${FOUNDATION_RUN_REDIS_ID:-} ;;
        esac
        [[ $id =~ ^[a-f0-9]{64}$ ]] || continue
        if [[ $(timeout 4s docker inspect -f "{{index .Config.Labels \"$label\"}}" "$id" 2>/dev/null) == "$suffix" ]]; then
            local storage
            storage=$(timeout 4s docker exec "$id" du -sk /var/lib/postgresql/data /data 2>/dev/null | awk '{sum+=$1} END{print sum+0}' || true)
            measured=$((measured + ${storage:-0}))
        fi
    done
    if ((measured > disk_budget_mib * 1024)); then
        printf '%s stopped: campaign disk budget exceeded (%s KiB)\n' "$(date -u +%FT%TZ)" "$measured" >>"$results/safeguards.txt"
        return 1
    fi
}

monitor() {
    local name=$1 pid=$2 total idle old_total old_idle cpu free rss line timestamp busy_since=-1 sampled_at=-30
    read -r old_total old_idle < <(read_cpu)
    while kill -0 "$pid" 2>/dev/null; do
        sleep 2
        kill -0 "$pid" 2>/dev/null || break
        free=$(awk '/^MemAvailable:/ {print int($2/1024); exit}' /proc/meminfo)
        if ! check_headroom "$name" || { ((SECONDS - sampled_at >= 30)) && ! check_campaign_disk; }; then
            timeout 12s systemctl stop "$suffix-$name.scope" >/dev/null 2>&1 || true
            kill -TERM "$pid" 2>/dev/null || true
            break
        fi
        if ((SECONDS - sampled_at >= 30)); then sampled_at=$SECONDS; fi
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
        -p "CPUQuota=$scope_cpu%" -p "MemoryMax=${scope_memory_mib}M" -p MemorySwapMax=0 -p "TasksMax=$scope_tasks" -p "LimitFSIZE=${disk_budget_mib}M" \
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
        run jdk-metadata 50 curl -fsSL --retry 2 --max-time 45 "https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture=$arch&image_type=jdk&os=linux&vendor=eclipse" -o "$work/jdk.json" || return 1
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
        run jdk-download 250 curl -fsSL --retry 2 --max-time 240 "$url" -o "$work/jdk.tar.gz" || return 1
        printf '%s  %s\n' "$checksum" "$work/jdk.tar.gz" | sha256sum -c - || return 1
        mkdir "$work/jdk"
        run jdk-unpack 90 tar -xzf "$work/jdk.tar.gz" -C "$work/jdk" --strip-components=1 || return 1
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
gate = test_clean and (mode != "full" or full_clean)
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

# BEGIN ROUND SIX BUNDLE
if ((advanced)); then
    mkdir -p "$work/round6-java"
    cat >"$work/round6-java/RoundSixBenchmark.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import com.zaxxer.hikari.HikariPoolMXBean;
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
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.jooq.impl.DSL;

import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixBenchmark {

    private static final int MAX_SECONDS = 86_400;
    private static final long MAX_CALLS = 1_000_000_000L;

    public static void main(final String[] arguments) throws Exception {
        final String workload = arguments[0];
        final String setup = arguments[1];
        final int size = Integer.parseInt(arguments[2]);
        final int workers = Integer.parseInt(arguments[3]);
        final int seconds = Integer.parseInt(arguments[4]);
        final long budget = Long.parseLong(arguments[5]);
        final int rate = Integer.parseInt(arguments[6]);
        final Path evidence = Path.of(arguments[7]);
        final boolean profile = Boolean.parseBoolean(arguments[8]);
        final int jvmIndex = Integer.parseInt(arguments[9]);
        final int jvms = Integer.parseInt(arguments[10]);

        assertTrue(size >= 2 && size <= 10_000_000 && workers > 0 && workers <= 100_000);
        assertTrue(seconds > 0 && seconds <= MAX_SECONDS && budget > 0L && budget <= MAX_CALLS);
        assertTrue(jvmIndex >= 0 && jvmIndex < jvms && jvms <= 100 && rate > 0 && Path.of(arguments[7]).getParent() != null);
        assertTrue(Set.of("read", "hot", "mixed", "cold", "missing", "unique", "group", "indexed", "count").contains(workload));

        final Set<Tier> tiers = switch (setup) {
            case "local" -> Set.of(Tier.LOCAL);
            case "redis" -> Set.of(Tier.REDIS);
            case "postgres" -> Set.of(Tier.POSTGRES);
            case "distributed" -> Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
            default -> throw new IllegalArgumentException(setup);
        };

        assertTrue(!workload.equals("cold") || setup.equals("distributed"));

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final PrintWriter resources = new PrintWriter(Files.newBufferedWriter(Path.of(evidence + "-memory.csv")), true)) {
            final Node node = environment.open("load", tiers);
            final CoherenceScope coherence = setup.equals("distributed") ? CoherenceScope.DISTRIBUTED : CoherenceScope.STANDALONE;
            final ItemHolder writer = node.holder(TenantScope.SHARED, coherence);
            final Node readNode = setup.equals("distributed") ? environment.open("load", tiers) : node;
            final ItemHolder reader = setup.equals("distributed") ? readNode.holder(TenantScope.SHARED, coherence) : writer;

            seed(environment, node, writer, reader, size, workload.equals("cold"));

            resources.println("time,checkpoint,completed,heap_used,heap_committed,non_heap,native_rss_kib,platform_threads,writer_locks,writer_inflight,reader_locks,reader_inflight,renewal_queue,local_entries,local_unique_keys,local_group_keys,pg_active,pg_waiting,pg_total,redis_clients,redis_used_memory,redis_aof_bytes,redis_commands,allocated_bytes,gc_count,gc_ms");

            final long warmStarted = System.nanoTime();
            final long warmup = workload.equals("cold") ? 0L : warm(reader, size);

            System.err.printf(Locale.ROOT, "setup=%s dataset=%d workers=%d jvm=%d/%d warmup_calls=%d warmup_seconds=%.6f pool_per_engine=%d engines=%d%n", setup, size, workers, jvmIndex + 1, jvms, warmup, (System.nanoTime() - warmStarted) / 1_000_000_000.0, node.postgres == null ? 0 : 4, node == readNode ? 1 : 2);

            final boolean checkpoints = "1".equals(System.getenv("FOUNDATION_R6_CHECKPOINTS"));

            final long callBudget = workload.equals("cold") ? Math.min(size, budget) : budget;
            final RoundSixMetrics metrics = new RoundSixMetrics();
            final LongAdder updates = new LongAdder();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final String prefix = "%s,%s,%d,%d,%d,%d,".formatted(workload, setup, size, workers, jvmIndex + 1, jvms);

            if (checkpoints) {
                System.gc();

                sample(resources, "initial-gc", metrics, node, readNode, writer, reader);
            }

            awaitPeers(jvmIndex);

            try (final Recording recording = profile ? recording() : null) {
                if (recording != null) {
                    recording.start();
                }

                System.out.println(RoundSixMetrics.HEADER);

                final double elapsed = measure(workload, size, workers, seconds, callBudget, rate, writer, reader, metrics, updates, failure, resources, node, readNode, environment.namespace);
                final String stop = metrics.errors() > 0L || failure.get() != null ? "error" : metrics.completed() >= callBudget ? "budget" : "duration";
                final String row = metrics.finish(elapsed, stop);

                System.out.println(prefix + row.replaceFirst(",", "," + warmup + "," + callBudget + ","));

                if (recording != null) {
                    recording.stop();
                    recording.dump(Path.of(evidence + ".jfr"));
                }
            }

            if (failure.get() != null) {
                throw new IllegalStateException("First workload failure", failure.get());
            }

            assertEquals(0L, metrics.errors());
            assertEquals(0, RoundSixData.entries(writer, "inFlight", "operationMap"));
            assertEquals(0, RoundSixData.entries(writer, "keyLock", "lockMap"));
            assertEquals(0, RoundSixData.entries(reader, "inFlight", "operationMap"));
            assertEquals(0, RoundSixData.entries(reader, "keyLock", "lockMap"));
            verifyCounts(environment.namespace, node, writer, size, updates.sum());

            if (checkpoints) {
                System.gc();

                sample(resources, "final-gc", metrics, node, readNode, writer, reader);
            }

            System.err.printf(Locale.ROOT, "Authority reconciliation passed: %d durable entities and %d committed increments%n", size, updates.sum());
        }
    }

    private static double measure(final String workload, final int size, final int workers, final int seconds, final long budget, final int rate, final ItemHolder writer, final ItemHolder reader, final RoundSixMetrics metrics, final LongAdder updates, final AtomicReference<Throwable> failure, final PrintWriter resources, final Node node, final Node peer, final String table) throws Exception {
        final AtomicLong issued = new AtomicLong();
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        final long[] began = new long[1];
        final List<Future<?>> jobs = new ArrayList<>(workers);

        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int worker = 0; worker < workers; worker++) {
                    final int slot = worker;

                    jobs.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();

                        operate(workload, size, budget, rate, seconds, slot, began[0], issued, writer, reader, metrics, updates, failure);

                        return null;
                    }));
                }

                assertTrue(ready.await(15L, TimeUnit.SECONDS), "Workers failed to reach the start barrier");

                final long started = System.nanoTime();

                began[0] = started;
                metrics.start();
                start.countDown();

                long nextSample = started;
                long nextVerification = started + TimeUnit.SECONDS.toNanos(30L);

                while (jobs.stream().anyMatch(job -> !job.isDone())) {
                    final long now = System.nanoTime();

                    if (now - started > TimeUnit.SECONDS.toNanos(seconds + 30L)) {
                        throw new IllegalStateException("Workers failed to drain before the workload deadline");
                    }

                    if (now >= nextSample) {
                        metrics.sample();
                        sample(resources, "active", metrics, node, peer, writer, reader);

                        nextSample = now + TimeUnit.SECONDS.toNanos(5L);
                    }

                    if (now >= nextVerification) {
                        verifySentinel(table, node, writer);

                        nextVerification = now + TimeUnit.SECONDS.toNanos(30L);
                    }

                    Thread.sleep(50L);
                }

                if (metrics.completed() < budget && failure.get() == null) {
                    TimeUnit.NANOSECONDS.sleep(Math.max(0L, started + TimeUnit.SECONDS.toNanos(seconds) - System.nanoTime()));
                }

                final double elapsed = (System.nanoTime() - started) / 1_000_000_000.0;

                for (final Future<?> job : jobs) {
                    job.get(1L, TimeUnit.SECONDS);
                }

                sample(resources, "drained", metrics, node, peer, writer, reader);

                return elapsed;
            } finally {
                start.countDown();

                executor.shutdownNow();
            }
        }
    }

    private static void operate(final String workload, final int size, final long budget, final int rate, final int seconds, final int slot, final long started, final AtomicLong issued, final ItemHolder writer, final ItemHolder reader, final RoundSixMetrics metrics, final LongAdder updates, final AtomicReference<Throwable> failure) {
        final SplittableRandom random = new SplittableRandom(0x61daba5eL + slot);
        final long deadline = started + TimeUnit.SECONDS.toNanos(seconds);
        final Item transientItem = new Item(new UUID(1L, slot));
        boolean present = false;

        try {
            while (!Thread.currentThread().isInterrupted() && failure.get() == null) {
                final long ticket = issued.getAndIncrement();
                final long scheduled = started + ticket * 1_000_000_000L / rate;

                if (ticket >= budget || scheduled >= deadline || System.nanoTime() >= deadline) {
                    break;
                }

                while (!Thread.currentThread().isInterrupted() && System.nanoTime() < scheduled) {
                    LockSupport.parkNanos(scheduled - System.nanoTime());
                }

                if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) {
                    break;
                }

                final int key = workload.equals("cold") ? (int) ticket : workload.equals("hot") ? 1 : random.nextInt(1, size);
                final UUID id = new UUID(0L, key);
                final long began = System.nanoTime();

                try {
                    if (workload.equals("mixed") && ticket % 5L == 0L) {
                        if (present) {
                            EngineIntegrationEnvironment.delete(writer, transientItem);
                        } else {
                            transientItem.setCode("churn-" + slot);
                            transientItem.setCount(0);

                            EngineIntegrationEnvironment.save(writer, transientItem);
                        }

                        present = !present;
                    } else {
                        perform(workload, ticket, id, writer, reader, updates);
                    }

                    metrics.record(System.nanoTime() - began, true);
                } catch (final Exception | AssertionError error) {
                    metrics.record(System.nanoTime() - began, false);
                    failure.compareAndSet(null, error);

                    break;
                }
            }
        } finally {
            if (present && !Thread.currentThread().isInterrupted()) {
                EngineIntegrationEnvironment.delete(writer, transientItem);
            }
        }
    }

    private static void perform(final String workload, final long ticket, final UUID id, final ItemHolder writer, final ItemHolder reader, final LongAdder updates) {
        switch (workload) {
            case "missing" -> assertTrue(reader.findById(new UUID(-1L, ticket)).isEmpty());
            case "unique" -> assertEquals(id, reader.findByProperty(Properties.CODE, "code-" + id.getLeastSignificantBits()).orElseThrow().getId());
            case "group" -> assertFalse(reader.findAllByProperty(Properties.GROUP, "before").isEmpty());
            case "indexed", "count" -> increment(writer, id, workload.equals("indexed"), updates);
            case "hot", "mixed" -> {
                if (ticket % 4L == 0L) {
                    increment(writer, id, workload.equals("mixed"), updates);
                } else {
                    assertEquals(id, reader.findById(id).orElseThrow().getId());
                }
            }
            default -> assertEquals(id, reader.findById(id).orElseThrow().getId());
        }
    }

    private static void increment(final ItemHolder writer, final UUID id, final boolean indexed, final LongAdder updates) {
        EngineIntegrationEnvironment.update(writer, new Item(id), entry -> {
            entry.setCount(entry.getCount() + 1);

            if (indexed) {
                entry.setGroup(entry.getCount() % 2 == 0 ? "before" : "after");
            }
        });

        updates.increment();
    }

    private static void seed(final EngineIntegrationEnvironment environment, final Node node, final ItemHolder writer, final ItemHolder reader, final int size, final boolean cold) throws ReflectiveOperationException {
        if (node.postgres != null && cold) {
            final Storage<UUID, Item> storage = RoundSixData.store(writer, Tier.POSTGRES);

            for (int index = 0; index < size; index++) {
                final Item item = RunDatabaseBenchmark.item(index);

                storage.save(item.getId(), item);
            }

            return;
        }

        final int payloadBytes = Integer.parseInt(System.getenv().getOrDefault("FOUNDATION_R6_PAYLOAD_BYTES", "0"));

        assertTrue(payloadBytes >= 0 && payloadBytes <= 4096);

        final String payload = payloadBytes == 0 ? null : "x".repeat(payloadBytes);

        for (int index = 0; index < size; index++) {
            final Item item = RunDatabaseBenchmark.item(index);

            item.setMemory(payload);

            EngineIntegrationEnvironment.save(writer, item);

            if (reader != writer) {
                assertEquals(item.getId(), reader.findById(item.getId()).orElseThrow().getId());
            }
        }
    }

    private static long warm(final ItemHolder holder, final int size) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
        long calls = 0L;

        while (calls < 2_000L && System.nanoTime() < deadline) {
            assertTrue(holder.findById(new UUID(0L, calls % size)).isPresent());

            calls++;
        }

        return calls;
    }

    private static void verifySentinel(final String table, final Node node, final ItemHolder writer) throws ReflectiveOperationException {
        final UUID sentinel = new UUID(0L, 0L);

        if (node.postgres != null) {
            assertEquals(0, node.postgres.getContext().fetchSingle("select count from {0} where id = {1}", DSL.name(table), DSL.val(sentinel)).get(0, Integer.class));
        } else {
            final Tier tier = node.redis == null ? Tier.LOCAL : Tier.REDIS;

            assertEquals(0, RoundSixData.store(writer, tier).get(sentinel).orElseThrow().getCount());
        }
    }

    private static void verifyCounts(final String table, final Node node, final ItemHolder writer, final int size, final long updates) throws ReflectiveOperationException {
        for (final Tier tier : node.tiers) {
            if (tier == Tier.POSTGRES) {
                final long count = node.postgres.getContext().fetchSingle("select count(*) from {0}", DSL.name(table)).get(0, Long.class);
                final long sum = node.postgres.getContext().fetchSingle("select coalesce(sum(count), 0) from {0}", DSL.name(table)).get(0, Long.class);

                assertEquals(size, count);
                assertEquals(updates, sum);
            } else if (node.tiers.size() == 1 || updates > 0L) {
                final Storage<UUID, Item> storage = RoundSixData.store(writer, tier);

                if (node.tiers.size() == 1 || tier == Tier.REDIS) {
                    assertEquals(size, storage.size());
                    long sum = 0L;

                    for (int offset = 0; offset < size; offset += 256) {
                        final List<UUID> keys = new ArrayList<>(256);

                        for (int index = offset; index < Math.min(size, offset + 256); index++) {
                            keys.add(new UUID(0L, index));
                        }

                        sum += storage.getAll(keys).values().stream().mapToLong(Item::getCount).sum();
                    }

                    assertEquals(updates, sum);
                }
            }
        }
    }

    private static void sample(final PrintWriter output, final String checkpoint, final RoundSixMetrics metrics, final Node node, final Node peer, final ItemHolder writer, final ItemHolder reader) throws ReflectiveOperationException {
        final java.lang.management.MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        final HikariPoolMXBean first = node.postgres == null ? null : RunDatabaseBenchmark.pool(node);
        final HikariPoolMXBean second = node == peer || peer.postgres == null ? null : RunDatabaseBenchmark.pool(peer);
        final ScheduledThreadPoolExecutor renewal = ScheduledThreadPoolExecutor.class.cast(RoundSixData.field(RedisStorageProvider.class, null, "RENEWER"));
        final int active = (first == null ? 0 : first.getActiveConnections()) + (second == null ? 0 : second.getActiveConnections());
        final int pending = (first == null ? 0 : first.getThreadsAwaitingConnection()) + (second == null ? 0 : second.getThreadsAwaitingConnection());
        final int total = (first == null ? 0 : first.getTotalConnections()) + (second == null ? 0 : second.getTotalConnections());
        final String redisInfo = node.redis == null ? "" : node.redis.getCommands().info();
        final long local = node.tiers.contains(Tier.LOCAL) ? RoundSixData.store(writer, Tier.LOCAL).size() : -1L;
        final com.sun.management.ThreadMXBean allocation = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        final List<java.lang.management.GarbageCollectorMXBean> gc = ManagementFactory.getGarbageCollectorMXBeans();

        output.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n", Instant.now(), checkpoint, metrics.completed(), memory.getHeapMemoryUsage().getUsed(), memory.getHeapMemoryUsage().getCommitted(), memory.getNonHeapMemoryUsage().getUsed(), nativeRss(), ManagementFactory.getThreadMXBean().getThreadCount(), RoundSixData.entries(writer, "keyLock", "lockMap"), RoundSixData.entries(writer, "inFlight", "operationMap"), RoundSixData.entries(reader, "keyLock", "lockMap"), RoundSixData.entries(reader, "inFlight", "operationMap"), renewal.getQueue().size(), local, RoundSixData.localIndexKeys(writer, "uniqueIndexMap"), RoundSixData.localIndexKeys(writer, "groupIndexMap"), active, pending, total, redisMetric(redisInfo, "connected_clients"), redisMetric(redisInfo, "used_memory"), redisMetric(redisInfo, "aof_current_size"), redisMetric(redisInfo, "total_commands_processed"), allocation.getTotalThreadAllocatedBytes(), gc.stream().mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionCount).sum(), gc.stream().mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionTime).sum());
    }

    private static long nativeRss() {
        final Path status = Path.of("/proc/self/status");

        try (final java.util.stream.Stream<String> lines = Files.lines(status)) {
            return lines.filter(line -> line.startsWith("VmRSS:")).mapToLong(line -> Long.parseLong(line.split("\\s+")[1])).findFirst().orElse(-1L);
        } catch (final java.io.IOException unavailable) {
            return -1L;
        }
    }

    private static long redisMetric(final String info, final String key) {
        final String prefix = key + ":";

        return info.lines().filter(line -> line.startsWith(prefix)).mapToLong(line -> Long.parseLong(line.substring(prefix.length()))).findFirst().orElse(-1L);
    }

    private static Recording recording() throws Exception {
        final Recording recording = new Recording(Configuration.getConfiguration("profile"));

        recording.setMaxAge(Duration.ofMinutes(10L));
        recording.setMaxSize(24L * 1024L * 1024L);
        recording.disable("jdk.InitialEnvironmentVariable");
        recording.disable("jdk.InitialSystemProperty");
        recording.disable("jdk.JVMInformation");
        recording.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ofMillis(20L));
        recording.enable("jdk.SocketRead").withThreshold(Duration.ofMillis(10L));
        recording.enable("jdk.SocketWrite").withThreshold(Duration.ofMillis(10L));

        return recording;
    }

    private static void awaitPeers(final int index) throws Exception {
        final String directory = System.getenv("FOUNDATION_R6_BARRIER");
        if (directory == null) {
            return;
        }

        final Path barrier = Path.of(directory);

        Files.createFile(barrier.resolve(index + ".ready"));

        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(30L);

        while (!Files.exists(barrier.resolve("start")) && System.nanoTime() < deadline) {
            Thread.sleep(25L);
        }

        assertTrue(Files.exists(barrier.resolve("start")), "Parallel JVM start barrier expired");
    }
}
R6JAVA
    cat >"$work/round6-java/RoundSixData.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@UtilityClass
final class RoundSixData {

    static Storage<UUID, Item> store(final ItemHolder holder, final Tier tier) throws ReflectiveOperationException {
        return storageMap(holder).get(tier);
    }

    static void check(final Node node, final ItemHolder holder, final String table, final UUID id, final Item expected) throws ReflectiveOperationException {
        if (node.tiers.contains(Tier.POSTGRES)) {
            final DSLContext sql = node.postgres.getContext();
            final Record row = sql.fetchOne("select code, category, count from {0} where id = {1}", DSL.name("public", table), DSL.val(id));

            if (expected == null) {
                assertNull(row, "Deleted UUID remains in PostgreSQL");
            } else {
                assertNotNull(row);
                assertEquals(expected.getCode() == null ? null : "code:" + expected.getCode(), row.get("code", String.class));
                assertEquals(expected.getGroup(), row.get("category", String.class));
                assertEquals(expected.getCount(), row.get("count", Integer.class));
            }
        }

        for (final Tier tier : node.tiers) {
            if (tier == Tier.POSTGRES) {
                continue;
            }

            final Optional<Item> stored = store(holder, tier).get(id);
            if (expected == null) {
                assertTrue(stored.isEmpty(), "Deleted UUID remains in " + tier);
                continue;
            }

            final Item item = stored.orElseThrow();

            assertEquals(expected.getCode(), item.getCode(), tier.name());
            assertEquals(expected.getGroup(), item.getGroup(), tier.name());
            assertEquals(expected.getCount(), item.getCount(), tier.name());
            assertEquals(expected.getMemory(), item.getMemory(), tier.name());
        }
    }

    static int entries(final ItemHolder holder, final String componentName, final String mapName) throws ReflectiveOperationException {
        final Object component = field(EntityHolder.class, holder, componentName);

        return Map.class.cast(field(component.getClass(), component, mapName)).size();
    }

    static int localIndexKeys(final ItemHolder holder, final String mapName) throws ReflectiveOperationException {
        final Object registry = field(EntityHolder.class, holder, "indexRegistry");
        final Object stores = Map.class.cast(field(registry.getClass(), registry, mapName)).get(Tier.LOCAL);

        int keys = 0;

        if (stores instanceof final Map<?, ?> map) {
            for (final Object store : map.values()) {
                keys += Map.class.cast(field(store.getClass(), store, "map")).size();
            }
        }

        return keys;
    }

    static Object field(final Class<?> owner, final Object target, final String name) throws ReflectiveOperationException {
        final Field field = owner.getDeclaredField(name);

        field.setAccessible(true);

        return field.get(target);
    }

    @SuppressWarnings("unchecked")
    private static Map<Tier, Storage<UUID, Item>> storageMap(final ItemHolder holder) throws ReflectiveOperationException {
        return (Map<Tier, Storage<UUID, Item>>) field(EntityHolder.class, holder, "storages");
    }
}
R6JAVA
    cat >"$work/round6-java/RoundSixFaults.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.IntegerListOutput;
import io.lettuce.core.protocol.CommandArgs;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;

import java.io.IOException;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixFaults {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    private static final RedisCodec<String, byte[]> WIRE_CODEC = RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);

    public static void main(final String[] arguments) throws Exception {
        final int cycles = Integer.parseInt(arguments[0]);

        assertTrue(cycles > 0 && cycles <= 30);
        assertNotNull(System.getenv("FOUNDATION_RUN_OWNER"), "Ownership guard is required");

        System.out.println("timestamp,cycle,backend,fault,unavailable_verified,recovery_ms,authoritative_count,redis_count,outcome");

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("fault", TIERS);
            final ItemHolder writer = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder reader = environment.open("fault", TIERS).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item original = RunDatabaseBenchmark.item(0);

            EngineIntegrationEnvironment.save(writer, original);

            int committed = 0;

            for (int cycle = 1; cycle <= cycles; cycle++) {
                committed = recover(environment, node, writer, reader, original, cycle, committed, true);
                committed = recover(environment, node, writer, reader, original, cycle, committed, false);
            }
        }
    }

    private static int recover(final EngineIntegrationEnvironment environment, final Node node, final ItemHolder writer, final ItemHolder reader, final Item expected, final int cycle, final int count, final boolean redis) throws Exception {
        final String backend = redis ? "redis" : "postgres";
        final String name = System.getenv(redis ? "FOUNDATION_TEST_REDIS_CONTAINER" : "FOUNDATION_TEST_POSTGRES_CONTAINER");
        final int port = Integer.parseInt(System.getenv(redis ? "FOUNDATION_TEST_REDIS_PORT" : "FOUNDATION_TEST_POSTGRES_PORT"));

        assertTrue(name != null && !name.isBlank());

        final long began = System.nanoTime();
        boolean unavailable = false;

        try {
            if (redis) {
                final List<Long> fsynced = node.redis.getCommands().dispatch(() -> "WAITAOF".getBytes(StandardCharsets.US_ASCII), new IntegerListOutput<>(WIRE_CODEC), new CommandArgs<>(WIRE_CODEC).add(1).add(0).add(2200));

                assertEquals(1L, fsynced.getFirst(), "Redis did not acknowledge the requested local AOF fsync");
            }

            command("kill", "--signal", "KILL", "--", name);

            try {
                unavailable = !speaksBackend(port, redis);
            } finally {
                command("start", "--", name);
            }

            assertTrue(unavailable, "Stopped backend loopback listener remained reachable");

            awaitBackend(node, redis);

            expected.setCount(count);

            RoundSixData.check(node, writer, environment.namespace, expected.getId(), expected);

            EngineIntegrationEnvironment.update(writer, expected, item -> {
                item.setCount(item.getCount() + 1);
                item.setGroup("recovered-" + backend);
            });

            expected.setCount(count + 1);
            expected.setGroup("recovered-" + backend);

            RoundSixData.check(node, writer, environment.namespace, expected.getId(), expected);

            assertEquals(count + 1, reader.findByProperty(Properties.CODE, expected.getCode()).orElseThrow().getCount());
            assertEquals(1, reader.findAllByProperty(Properties.GROUP, expected.getGroup()).size());

            System.out.printf("%s,%d,%s,kill-start,true,%d,%d,%d,passed%n", Instant.now(), cycle, backend, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began), count + 1, count + 1);

            return count + 1;
        } catch (final Exception | AssertionError error) {
            System.out.printf("%s,%d,%s,kill-start,%b,%d,,,failed%n", Instant.now(), cycle, backend, unavailable, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began));

            throw error;
        }
    }

    private static boolean speaksBackend(final int port, final boolean redis) {
        try (final Socket connection = new Socket()) {
            connection.connect(new InetSocketAddress("127.0.0.1", port), 500);
            connection.setSoTimeout(750);

            final DataOutputStream output = new DataOutputStream(connection.getOutputStream());

            if (redis) {
                output.write("PING\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                output.writeInt(8);
                output.writeInt(80877103);
            }

            output.flush();

            return connection.getInputStream().read() >= 0;
        } catch (final IOException closed) {
            return false;
        }
    }

    private static void awaitBackend(final Node node, final boolean redis) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20L);

        while (System.nanoTime() < deadline) {
            try {
                if (redis) {
                    assertEquals("PONG", node.redis.getCommands().ping());
                } else {
                    assertEquals(1, node.postgres.getContext().fetchSingle("select 1").get(0, Integer.class));
                }

                return;
            } catch (final RuntimeException unavailable) {
                if (System.nanoTime() >= deadline) {
                    throw unavailable;
                }

                Thread.sleep(150L);
            }
        }

        fail("Backend recovery deadline elapsed");
    }

    private static void command(final String... arguments) throws IOException, InterruptedException {
        final List<String> command = new ArrayList<>();
        final String bash = System.getenv("FOUNDATION_R6_GUARD_BASH");

        if (bash == null) {
            command.add("docker");
        } else {
            command.add(bash);
            command.add(System.getenv("FOUNDATION_R6_GUARD_PATH"));
        }

        command.addAll(List.of(arguments));

        final Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();

        try {
            assertTrue(process.waitFor(30L, TimeUnit.SECONDS), "Owned backend fault command timed out");
            assertEquals(0, process.exitValue(), "Owned backend fault command failed");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
R6JAVA
    cat >"$work/round6-java/RoundSixIntegrityTest.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
final class RoundSixIntegrityTest {

    private static final Set<Tier> DISTRIBUTED = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    private static final long SEED = 0x61daba5eL;

    @Test
    void seededCrudMatchesIndependentBackendState() throws ReflectiveOperationException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("model", DISTRIBUTED);
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item[] model = new Item[12];
            final Random random = new Random(SEED);

            for (int step = 0; step < 160; step++) {
                final int key = random.nextInt(model.length);
                final UUID id = new UUID(0L, key);
                final Item previous = model[key];

                if (previous == null) {
                    final Item item = RunDatabaseBenchmark.item(key);

                    item.setMemory("session-" + key);

                    EngineIntegrationEnvironment.save(holder, item);

                    model[key] = item;
                } else if (random.nextInt(4) == 0) {
                    EngineIntegrationEnvironment.delete(holder, new Item(id));

                    model[key] = null;
                } else {
                    final int count = step + 1;
                    final String code = step % 2 == 0 ? null : "model-" + key;
                    final String group = step % 3 == 0 ? "odd" : "even";
                    final Item target = new Item(id);

                    target.setCount(count);
                    target.setCode(code);
                    target.setGroup(group);
                    target.setMemory(previous.getMemory());

                    EngineIntegrationEnvironment.update(holder, new Item(id), item -> {
                        item.setCode(code);
                        item.setGroup(group);
                        item.setCount(count);
                    });

                    model[key] = target;
                }

                RoundSixData.check(node, holder, environment.namespace, id, model[key]);
            }

            final long expected = java.util.Arrays.stream(model).filter(item -> item != null).count();

            for (final Tier tier : DISTRIBUTED) {
                assertEquals(expected, RoundSixData.store(holder, tier).size());
            }

            for (final String group : List.of("before", "odd", "even")) {
                final long groupSize = java.util.Arrays.stream(model).filter(item -> item != null && group.equals(item.getGroup())).count();

                assertEquals(groupSize, holder.findAllByProperty(Properties.GROUP, group, Tier.REDIS).size());
            }
        }
    }

    @Test
    void renewalsAreRemovedImmediatelyAfterSuccessAndFailure() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("renewal", Set.of(Tier.REDIS));
            final RedisStorageProvider provider = RedisStorageProvider.class.cast(node.engine.getStorageProvider(Tier.REDIS));
            final ScheduledThreadPoolExecutor renewer = ScheduledThreadPoolExecutor.class.cast(RoundSixData.field(RedisStorageProvider.class, null, "RENEWER"));

            assertTrue(renewer.getRemoveOnCancelPolicy());

            final String namespace = environment.namespace;
            final UUID id = new UUID(0L, 1L);
            final ScheduledFuture<?> marker = renewer.schedule(() -> {}, 1L, TimeUnit.HOURS);

            try {
                for (int attempt = 0; attempt < 48; attempt++) {
                    provider.execute(namespace, id, () -> {
                        assertTrue(renewer.getQueue().stream().anyMatch(task -> task != marker && task instanceof final ScheduledFuture<?> future && !future.isCancelled()));

                        return null;
                    });
                    assertTrue(renewer.getQueue().contains(marker));
                    assertFalse(renewer.getQueue().stream().anyMatch(task -> task instanceof final ScheduledFuture<?> future && future.isCancelled()));

                    assertThrows(IllegalStateException.class, () -> provider.execute(namespace, id, () -> {
                        throw new IllegalStateException("injected consumer failure");
                    }));
                    assertFalse(renewer.getQueue().stream().anyMatch(task -> task instanceof final ScheduledFuture<?> future && future.isCancelled()));
                }
            } finally {
                marker.cancel(false);
            }
        }
    }

    @Test
    void concurrentSavesForOneUuidChooseExactlyOneOwner() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("same", DISTRIBUTED);
            final ItemHolder left = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder right = environment.open("same", DISTRIBUTED).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final CountDownLatch start = new CountDownLatch(1);
            final List<Future<Boolean>> attempts = new ArrayList<>();

            for (int index = 0; index < 8; index++) {
                final ItemHolder holder = index % 2 == 0 ? left : right;
                final Item item = RunDatabaseBenchmark.item(0);

                item.setCode("contender-" + index);

                attempts.add(executor.submit(() -> {
                    assertTrue(start.await(5L, TimeUnit.SECONDS));

                    final AtomicInteger accepted = new AtomicInteger();
                    final AtomicInteger rejected = new AtomicInteger();

                    holder.save(item, accepted::incrementAndGet, error -> rejected.incrementAndGet());

                    assertEquals(1, accepted.get() + rejected.get());

                    return accepted.get() == 1;
                }));
            }

            start.countDown();

            int winners = 0;
            int owner = -1;

            for (int index = 0; index < attempts.size(); index++) {
                if (attempts.get(index).get(20L, TimeUnit.SECONDS)) {
                    winners++;
                    owner = index;
                }
            }

            assertEquals(1, winners);

            final Item expected = RunDatabaseBenchmark.item(0);

            expected.setCode("contender-" + owner);

            left.findById(expected.getId()).orElseThrow();
            RoundSixData.check(first, left, environment.namespace, expected.getId(), expected);
            assertEquals(1L, RoundSixData.store(left, Tier.REDIS).size());

            for (int index = 0; index < attempts.size(); index++) {
                assertEquals(index == owner, right.findByProperty(Properties.CODE, "contender-" + index, Tier.REDIS).isPresent());
            }
        }
    }

    @Test
    void simultaneousTenantWritesKeepIdenticalIdsAndUniqueKeysSeparate() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("north", DISTRIBUTED);
            final Node second = environment.open("south", DISTRIBUTED);
            final ItemHolder north = first.holder(TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final ItemHolder south = second.holder(TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final Item northItem = RunDatabaseBenchmark.item(0);
            final Item southItem = RunDatabaseBenchmark.item(0);
            final CountDownLatch start = new CountDownLatch(1);
            final Future<?> left = executor.submit(() -> tenantOperations(north, northItem, start, 11));
            final Future<?> right = executor.submit(() -> tenantOperations(south, southItem, start, 29));

            start.countDown();

            left.get(20L, TimeUnit.SECONDS);
            right.get(20L, TimeUnit.SECONDS);

            final org.jooq.Result<? extends org.jooq.Record> rows = first.postgres.getContext().fetch("select tenant, count from {0} order by count", org.jooq.impl.DSL.name(environment.namespace));

            assertEquals(List.of(11, 29), rows.getValues("count", Integer.class));
            assertEquals(11, RoundSixData.store(north, Tier.REDIS).get(northItem.getId()).orElseThrow().getCount());
            assertEquals(29, RoundSixData.store(south, Tier.REDIS).get(southItem.getId()).orElseThrow().getCount());
            assertEquals(11, north.findByProperty(Properties.CODE, "code-0").orElseThrow().getCount());
            assertEquals(29, south.findByProperty(Properties.CODE, "code-0").orElseThrow().getCount());
        }
    }

    @Test
    void hotKeyAndMissingLookupsDrainAcrossEngines() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node writerNode = environment.open("shared", DISTRIBUTED);
            final ItemHolder writer = writerNode.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = environment.open("shared", DISTRIBUTED).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item stale = RunDatabaseBenchmark.item(0);
            final UUID missing = new UUID(0L, -1L);
            final AtomicInteger consumers = new AtomicInteger();
            final AtomicInteger callbacks = new AtomicInteger();
            final CountDownLatch start = new CountDownLatch(1);
            final List<Future<?>> work = new ArrayList<>();

            EngineIntegrationEnvironment.save(writer, stale);

            for (int worker = 0; worker < 12; worker++) {
                final ItemHolder holder = worker % 2 == 0 ? writer : peer;

                work.add(executor.submit(() -> {
                    assertTrue(start.await(5L, TimeUnit.SECONDS));

                    for (int operation = 0; operation < 6; operation++) {
                        assertTrue(holder.findById(missing).isEmpty());
                        assertTrue(holder.findByProperty(Properties.CODE, "absent").isEmpty());

                        holder.update(stale, item -> {
                            consumers.incrementAndGet();

                            item.setCount(item.getCount() + 1);
                        }, callbacks::incrementAndGet, error -> fail("update failed", error));
                    }

                    return null;
                }));
            }

            start.countDown();

            for (final Future<?> future : work) {
                future.get(35L, TimeUnit.SECONDS);
            }

            assertEquals(72, consumers.get());
            assertEquals(72, callbacks.get());
            assertEquals(0, stale.getCount());

            final Item expected = RunDatabaseBenchmark.item(0);

            expected.setCount(72);

            writer.findById(stale.getId()).orElseThrow();
            RoundSixData.check(writerNode, writer, environment.namespace, stale.getId(), expected);
            assertEquals(73L, writerNode.postgres.getContext().fetchSingle("select revision from {0}", org.jooq.impl.DSL.name(environment.namespace)).get(0, Long.class));

            for (final ItemHolder holder : List.of(writer, peer)) {
                assertEquals(0, RoundSixData.entries(holder, "inFlight", "operationMap"));
                assertEquals(0, RoundSixData.entries(holder, "keyLock", "lockMap"));
            }
        }
    }

    private static void tenantOperations(final ItemHolder holder, final Item item, final CountDownLatch start, final int count) {
        try {
            assertTrue(start.await(5L, TimeUnit.SECONDS));
        } catch (final InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }

        EngineIntegrationEnvironment.save(holder, item);
        EngineIntegrationEnvironment.update(holder, item, entry -> entry.setCount(count));
    }
}
R6JAVA
    cat >"$work/round6-java/RoundSixLifecycle.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixLifecycle {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

    public static void main(final String[] arguments) throws Exception {
        final int cycles = Integer.parseInt(arguments[0]);

        assertTrue(cycles > 0 && cycles <= 3_000);

        System.out.println("timestamp,cycle,checkpoint,redis_clients,postgres_sessions,renewal_queue,heap_used,heap_committed,nonheap,platform_threads");

        try (final EngineIntegrationEnvironment observerEnvironment = new EngineIntegrationEnvironment()) {
            final Node observer = observerEnvironment.open("observer", TIERS);
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8L);

            while (RunDatabaseBenchmark.pool(observer).getTotalConnections() < 4 && System.nanoTime() < deadline) {
                Thread.sleep(100L);
            }

            assertEquals(4, RunDatabaseBenchmark.pool(observer).getTotalConnections());

            final int redis = clients(observer);
            final int postgres = sessions(observer);
            final ScheduledThreadPoolExecutor renewal = ScheduledThreadPoolExecutor.class.cast(RoundSixData.field(RedisStorageProvider.class, null, "RENEWER"));

            System.gc();

            checkpoint(0, "initial-gc", observer, renewal);

            for (int cycle = 1; cycle <= cycles; cycle++) {
                try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                    final Node node = environment.open("lifecycle", TIERS);
                    final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                    final Item item = RunDatabaseBenchmark.item(0);

                    EngineIntegrationEnvironment.save(holder, item);
                    EngineIntegrationEnvironment.update(holder, item, value -> value.setCount(1));
                    EngineIntegrationEnvironment.delete(holder, item);

                    assertEquals(0, RoundSixData.entries(holder, "keyLock", "lockMap"));
                    assertEquals(0, RoundSixData.entries(holder, "inFlight", "operationMap"));
                    assertEquals(0, RoundSixData.localIndexKeys(holder, "uniqueIndexMap"));
                    assertEquals(0, RoundSixData.localIndexKeys(holder, "groupIndexMap"));

                    for (final Tier tier : TIERS) {
                        assertEquals(0L, RoundSixData.store(holder, tier).size());
                    }
                }

                final long drained = System.nanoTime() + TimeUnit.SECONDS.toNanos(6L);

                while ((clients(observer) != redis || sessions(observer) != postgres) && System.nanoTime() < drained) {
                    Thread.sleep(100L);
                }

                checkpoint(cycle, "closed", observer, renewal);

                assertEquals(redis, clients(observer));
                assertEquals(postgres, sessions(observer));
                assertTrue(renewal.getQueue().isEmpty(), "Completed lease renewal remained queued");
            }

            System.gc();

            checkpoint(cycles, "final-gc", observer, renewal);
        }
    }

    private static void checkpoint(final int cycle, final String kind, final Node observer, final ScheduledThreadPoolExecutor renewal) {
        final java.lang.management.MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        final MemoryUsage heap = memory.getHeapMemoryUsage();

        System.out.printf("%s,%d,%s,%d,%d,%d,%d,%d,%d,%d%n", Instant.now(), cycle, kind, clients(observer), sessions(observer), renewal.getQueue().size(), heap.getUsed(), heap.getCommitted(), memory.getNonHeapMemoryUsage().getUsed(), ManagementFactory.getThreadMXBean().getThreadCount());
    }

    private static int clients(final Node observer) {
        return observer.redis.getCommands().info("clients").lines().filter(line -> line.startsWith("connected_clients:")).mapToInt(line -> Integer.parseInt(line.substring("connected_clients:".length()))).findFirst().orElseThrow();
    }

    private static int sessions(final Node observer) {
        return observer.postgres.getContext().fetchSingle("select count(*) from pg_stat_activity where usename = current_user and datname = current_database()").get(0, Integer.class);
    }
}
R6JAVA
    cat >"$work/round6-java/RoundSixMetrics.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

final class RoundSixMetrics {

    static final String HEADER = "workload,tiers,dataset,workers,jvm_index,jvms,seconds,warmup_calls,budget,attempted,successful,failed,ops_sec,mean_ms,p50_ms,p90_ms,p95_ms,p99_ms,p999_ms,max_ms,cpu_ns_per_call,bytes_per_call,heap_peak_bytes,nonheap_peak_bytes,gc_count,gc_ms,stop_reason";

    private static final int BUCKETS_PER_POWER = 16;
    private static final ThreadMXBean ALLOCATION = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private static final OperatingSystemMXBean SYSTEM = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();

    private final AtomicLongArray bucketArray = new AtomicLongArray(64 * BUCKETS_PER_POWER);
    private final LongAdder nanos = new LongAdder();
    private final LongAdder success = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAccumulator max = new LongAccumulator(Long::max, 0L);
    private final LongAccumulator heap = new LongAccumulator(Long::max, 0L);
    private final LongAccumulator nonHeap = new LongAccumulator(Long::max, 0L);

    private long cpuStart, allocationStart, gcStart, collectionsStart;

    void start() {
        this.cpuStart = SYSTEM.getProcessCpuTime();
        this.allocationStart = ALLOCATION.getTotalThreadAllocatedBytes();
        this.gcStart = gcMillis();
        this.collectionsStart = collections();

        this.sample();
    }

    void sample() {
        this.heap.accumulate(MEMORY.getHeapMemoryUsage().getUsed());
        this.nonHeap.accumulate(MEMORY.getNonHeapMemoryUsage().getUsed());
    }

    void record(final long elapsed, final boolean accepted) {
        final long value = Math.max(1L, elapsed);
        final int power = 63 - Long.numberOfLeadingZeros(value);
        final long base = 1L << power;
        final long width = Math.max(1L, base / BUCKETS_PER_POWER);
        final int offset = (int) Math.min(BUCKETS_PER_POWER - 1L, (value - base) / width);

        this.bucketArray.incrementAndGet(power * BUCKETS_PER_POWER + offset);
        this.nanos.add(value);
        this.max.accumulate(value);

        if (accepted) {
            this.success.increment();
        } else {
            this.failed.increment();
        }
    }

    long completed() {
        return this.success.sum() + this.failed.sum();
    }

    long errors() {
        return this.failed.sum();
    }

    long successes() {
        return this.success.sum();
    }

    String finish(final double seconds, final String reason) {
        this.sample();

        final long count = this.completed();
        final long allocated = ALLOCATION.getTotalThreadAllocatedBytes();
        final long cpu = SYSTEM.getProcessCpuTime();

        return String.format(Locale.ROOT, "%.6f,%d,%d,%d,%.2f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.2f,%.2f,%d,%d,%d,%d,%s", seconds, count, this.success.sum(), this.failed.sum(), this.success.sum() / seconds, this.nanos.sum() / Math.max(1.0, count) / 1_000_000.0, this.percentile(.50), this.percentile(.90), this.percentile(.95), this.percentile(.99), this.percentile(.999), this.max.get() / 1_000_000.0, perCall(cpu, this.cpuStart, count), perCall(allocated, this.allocationStart, count), this.heap.get(), this.nonHeap.get(), collections() - this.collectionsStart, gcMillis() - this.gcStart, reason);
    }

    private double percentile(final double quantile) {
        final long count = this.completed();
        if (count == 0L) {
            return 0.0;
        }

        final long rank = (long) Math.ceil(count * quantile);
        long cumulative = 0L;

        for (int index = 0; index < this.bucketArray.length(); index++) {
            cumulative += this.bucketArray.get(index);

            if (cumulative >= rank) {
                final long base = 1L << (index / BUCKETS_PER_POWER);
                final long width = Math.max(1L, base / BUCKETS_PER_POWER);
                final long upper = base + width * (index % BUCKETS_PER_POWER + 1);

                return Math.min(upper, this.max.get()) / 1_000_000.0;
            }
        }

        throw new IllegalStateException("Latency histogram count changed");
    }

    private static double perCall(final long end, final long start, final long count) {
        return start < 0L || end < start || count == 0L ? -1.0 : (double) (end - start) / count;
    }

    private static long gcMillis() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private static long collections() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }
}
R6JAVA
    cat >"$work/round6-java/RoundSixRedisNetwork.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.RedisSettings;
import me.trae.foundation.database.redis.driver.RedisDriver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixRedisNetwork {

    public static void main(final String[] arguments) throws Exception {
        final int delay = Integer.parseInt(arguments[0]);

        assertTrue(delay > 0 && delay <= 100);
        assertNotNull(System.getenv("FOUNDATION_RUN_OWNER"), "Campaign backend marker is required");

        final InetSocketAddress target = new InetSocketAddress("127.0.0.1", Integer.parseInt(System.getenv("FOUNDATION_TEST_REDIS_PORT")));

        try (final LoopbackProxy proxy = new LoopbackProxy(target, delay);
             final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.REDIS, Tier.POSTGRES);
            final Node node = environment.open("network", tiers, driver -> {
                final RedisSettings settings = driver.getSettings();

                return new RedisDriver(new Settings("127.0.0.1", proxy.listener.getLocalPort(), settings.getUsername(), settings.getPassword(), settings.getDatabase(), settings.getTimeout()));
            });
            final ItemHolder writer = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = environment.open("network", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item item = RunDatabaseBenchmark.item(0);

            EngineIntegrationEnvironment.save(writer, item);

            final long ping = System.nanoTime();

            assertEquals("PONG", node.redis.getCommands().ping());

            final long latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ping);

            assertTrue(latency >= delay, "Proxy did not add the configured latency");

            proxy.blocked.set(true);
            proxy.sockets.forEach(LoopbackProxy::closeSocket);

            final long interrupted = System.nanoTime();

            try {
                assertThrows(RuntimeException.class, () -> node.redis.getCommands().ping());
                assertEquals(0, peer.findById(item.getId(), Tier.POSTGRES).orElseThrow().getCount());
            } finally {
                proxy.blocked.set(false);
            }

            awaitRedis(node);

            EngineIntegrationEnvironment.update(writer, item, value -> {
                value.setCount(1);
                value.setGroup("after-network");
            });

            item.setCount(1);
            item.setGroup("after-network");

            RoundSixData.check(node, writer, environment.namespace, item.getId(), item);

            assertEquals(1, peer.findByProperty(Properties.GROUP, "after-network").orElseThrow().getCount());

            System.out.println("timestamp,backend,delay_ms,observed_ping_ms,disconnect_recovery_ms,outcome");
            System.out.printf("%s,redis,%d,%d,%d,passed%n", Instant.now(), delay, latency, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interrupted));
        }
    }

    private static void awaitRedis(final Node node) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15L);

        while (System.nanoTime() < deadline) {
            try {
                assertEquals("PONG", node.redis.getCommands().ping());

                return;
            } catch (final RuntimeException unavailable) {
                Thread.sleep(100L);
            }
        }

        fail("Proxy reconnection deadline elapsed");
    }

    @AllArgsConstructor
    @Getter
    private static final class Settings implements RedisSettings {

        private final String host;
        private final int port;
        private final String username, password;
        private final int database;
        private final long timeout;
    }

    private static final class LoopbackProxy implements AutoCloseable {

        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean blocked = new AtomicBoolean();
        private final ServerSocket listener;
        private final InetSocketAddress target;
        private final int delay;

        private LoopbackProxy(final InetSocketAddress target, final int delay) throws IOException {
            this.target = target;
            this.delay = delay;
            this.listener = new ServerSocket();

            this.listener.bind(new InetSocketAddress("127.0.0.1", 0), 8);
            this.executor.execute(this::accept);
        }

        @Override
        public void close() throws IOException {
            this.blocked.set(true);

            try {
                this.listener.close();
            } finally {
                this.sockets.forEach(LoopbackProxy::closeSocket);
                this.executor.shutdownNow();
                this.executor.close();
            }
        }

        private void accept() {
            while (!this.listener.isClosed()) {
                try {
                    final Socket incoming = this.listener.accept();

                    if (this.blocked.get() || this.sockets.size() >= 12) {
                        closeSocket(incoming);
                        continue;
                    }

                    final Socket outgoing = new Socket();

                    this.sockets.add(incoming);
                    this.sockets.add(outgoing);

                    try {
                        outgoing.connect(this.target, 500);
                        this.executor.execute(() -> this.copy(incoming, outgoing));
                        this.executor.execute(() -> this.copy(outgoing, incoming));
                    } catch (final IOException | RuntimeException error) {
                        this.finish(incoming, outgoing);
                    }
                } catch (final IOException closed) {
                    return;
                }
            }
        }

        private void copy(final Socket source, final Socket destination) {
            try {
                final InputStream input = source.getInputStream();
                final OutputStream output = destination.getOutputStream();
                final byte[] buffer = new byte[8192];

                for (int count; (count = input.read(buffer)) >= 0 && !this.blocked.get();) {
                    Thread.sleep(this.delay);
                    output.write(buffer, 0, count);
                    output.flush();
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (final IOException disconnected) {
            } finally {
                this.finish(source, destination);
            }
        }

        private void finish(final Socket first, final Socket second) {
            closeSocket(first);
            closeSocket(second);

            this.sockets.remove(first);
            this.sockets.remove(second);
        }

        private static void closeSocket(final Socket socket) {
            try {
                socket.close();
            } catch (final IOException closed) {
            }
        }
    }
}
R6JAVA
    cat >"$work/round6-java/RunRoundSixIntegration.java" <<'R6JAVA'
package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;

public final class RunRoundSixIntegration {

    public static void main(final String[] arguments) {
        final SummaryGeneratingListener listener = new SummaryGeneratingListener();

        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClass(RoundSixIntegrityTest.class)).build(), listener);

        final TestExecutionSummary results = listener.getSummary();
        final PrintWriter output = new PrintWriter(System.out, true);

        results.printTo(output);
        results.printFailuresTo(output);

        if (results.getTestsFoundCount() == 0L || results.getTotalFailureCount() != 0L || results.getTestsSucceededCount() != results.getTestsFoundCount()) {
            System.exit(1);
        }
    }
}
R6JAVA
    cat >"$work/round6-report.py" <<'R6REPORT'
import csv
import io
import math
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

root = Path(sys.argv[1])
mode = sys.argv[2]
soak_target = int(sys.argv[3])


def read(path):
    return path.read_text(encoding="utf-8-sig", errors="replace") if path.is_file() else ""


def rows(path):
    return list(csv.DictReader(io.StringIO(read(path))))


def write(name, fields, entries):
    with (root / name).open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(entries)


def extract(log, header):
    lines = read(log).splitlines()
    for index, line in enumerate(lines):
        if line.startswith(header):
            fields = line.split(",")
            data = [dict(zip(fields, row)) for row in csv.reader(lines[index+1:]) if len(row) == len(fields)]
            return fields, data
    return (), []


def junit(filename, key):
    values = re.findall(r"\[\s*(\d+)\s+tests?\s+" + key + r"\s*\]", read(root / filename))
    return int(values[-1]) if values else None


def status(ok, ran):
    return "PASS" if ok else "FAIL" if ran else "UNVERIFIED"


phases = {r["phase"]: int(r["exit_code"]) for r in rows(root / "phases.csv")}
plan = rows(root / "round6-plan.csv")
results = []
measure_fields = ()
memory = []
memory_fields = ()
for log in sorted((root / "samples").glob("*/jvm-*.log")):
    fields, data = extract(log, "workload,tiers,dataset,workers,")
    if fields:
        measure_fields = tuple(dict.fromkeys((*measure_fields, *fields)))
    for row in data:
        if row.get("workload") in {"read", "hot", "mixed", "cold", "missing", "unique", "group", "indexed", "count"}:
            results.append({"phase": log.parent.name, **row})
for memory_log in sorted((root / "samples").glob("*/jvm-*-memory.csv")):
    for row in rows(memory_log):
        memory_fields = tuple(dict.fromkeys((*memory_fields, *row)))
        memory.append({"phase": memory_log.parent.name, "jvm": memory_log.stem, **row})
write("memory-retention.csv", ("phase", "jvm", *memory_fields), memory)
write("benchmark-results.csv", ("phase", *measure_fields), results)
write("soak-results.csv", ("phase", *measure_fields), [row for row in results if row["phase"] == "soak"])
per_phase = defaultdict(list)
for result in results:
    per_phase[result["phase"]].append(result)
for row in plan:
    measured = per_phase[row["phase"]]
    row["measured_jvms"] = len(measured)
    if measured:
        for metric in ("attempted", "successful", "failed"):
            row[metric] = sum(int(r[metric]) for r in measured)
        row["max_shard_p99_ms"] = max(float(r["p99_ms"]) for r in measured)
        row["stop_reasons"] = "+".join(sorted({r["stop_reason"] for r in measured}))
write("scalability-results.csv", ("phase", "workload", "tier", "entities", "workers", "jvms", "gc", "budget", "target_seconds", "status", "measured_jvms", "attempted", "successful", "failed", "max_shard_p99_ms", "stop_reasons"), plan)
fault_fields, faults = extract(root / "round6-faults.log", "timestamp,cycle,backend,")
write("fault-recovery-results.csv", fault_fields or ("timestamp", "cycle", "backend", "outcome"), faults)
network_fields, network = extract(root / "round6-network.log", "timestamp,backend,delay_ms,")
write("network-fault-results.csv", network_fields or ("timestamp", "backend", "outcome"), network)
lifecycle_fields, lifecycle = extract(root / "round6-lifecycle.log", "timestamp,cycle,checkpoint,")
write("lifecycle-retention.csv", lifecycle_fields or ("timestamp", "cycle", "checkpoint"), lifecycle)
profile_fields, profiling = extract(root / "round6-jfr-summary.log", "recording,event,stack_filter,")
write("jfr-event-summary.csv", profile_fields or ("recording", "event", "stack_filter"), profiling)

grouped = defaultdict(list)
planned = {row["phase"]: row for row in plan if row["status"] == "scheduled"}
for row in results:
    phase = row["phase"]
    if phase.startswith("workers-") and phases.get("r6-" + phase) == 0 and int(row["failed"]) == 0:
        grouped[row["workers"]].append(float(row["ops_sec"]))
distributions = []
for workers, values in sorted(grouped.items(), key=lambda item: int(item[0])):
    mean = statistics.mean(values)
    sd = statistics.stdev(values) if len(values) > 1 else None
    # Only triplicate groups use an approximate conventional t interval, under its independence assumptions.
    margin = 4.302653 * sd / math.sqrt(3) if len(values) == 3 else None
    distributions.append(dict(workers=workers, runs=len(values), min=min(values), median=statistics.median(values), max=max(values), sample_sd=sd, mean=mean, approximate_mean_ci95_lower=mean-margin if margin is not None else None, approximate_mean_ci95_upper=mean+margin if margin is not None else None))
write("benchmark-comparison.csv", ("workers", "runs", "min", "median", "max", "sample_sd", "mean", "approximate_mean_ci95_lower", "approximate_mean_ci95_upper"), distributions)
historical = {}
current = []
for window, filename in (("results", "reads"), ("mutations", "mutations")):
    for row in rows(root / f"windows-round4-benchmark-{window}.csv"):
        historical[row["phase"], row["workers"], row["attempts"]] = row
    current.extend(rows(root / f"benchmark-{filename}.csv"))
legacy_comparison = []
for row in current:
    old = historical.get((row["phase"], row["workers"], row["attempts"]))
    if old is None:
        continue
    earlier = float(old["successful_ops_per_second"])
    later = float(row["successful_ops_per_second"])
    legacy_comparison.append(dict(phase=row["phase"], workers=row["workers"], attempts=row["attempts"], windows_r4_ops_sec=earlier, target_ops_sec=later, percent_delta=100*(later-earlier)/earlier if earlier > 0 else None, windows_errors=old["errors"], target_errors=row["errors"], interpretation="different host and quotas"))
write("historical-matrix-comparison.csv", ("phase", "workers", "attempts", "windows_r4_ops_sec", "target_ops_sec", "percent_delta", "windows_errors", "target_errors", "interpretation"), legacy_comparison)

original_ok = phases.get("maven-tests") == phases.get("engine-tests") == 0 and junit("engine-tests.log", "successful") == 48 and sum(int(r["tests"]) for r in rows(root / "surefire.csv")) == 42 and all(int(r[k]) == 0 for r in rows(root / "surefire.csv") for k in ("errors", "failures", "skipped"))
new_found = junit("round6-integrity.log", "found")
new_passed = junit("round6-integrity.log", "successful")
integrity_ok = phases.get("round6-integrity") == 0 and new_found == new_passed == 5
fault_ok = phases.get("round6-faults") == phases.get("round6-network") == 0 and len(faults) >= 2 and all(r["outcome"] == "passed" and r["unavailable_verified"] == "true" for r in faults) and len(network) == 1 and network[0]["outcome"] == "passed"
life_ok = phases.get("round6-lifecycle") == 0 and bool(lifecycle) and lifecycle[-1]["checkpoint"] == "final-gc" and all(r["renewal_queue"] == "0" for r in lifecycle)
soaks = [r for r in results if r["phase"] == "soak"]
soak_ok = phases.get("r6-soak") == 0 and len(soaks) == 1 and soaks[0]["stop_reason"] == "duration" and float(soaks[0]["seconds"]) >= soak_target and int(soaks[0]["failed"]) == 0 and int(soaks[0]["successful"]) > 0
completed_levels = sum(len(v) == 3 for v in grouped.values())
scale_ok = completed_levels >= 2 and any(r["phase"].startswith("entities-") for r in results) and any(r["phase"].startswith("jvms-") for r in results)
perf_ok = phases.get("round6-jfr-summary") == 0 and bool(profiling) and completed_levels >= 2
cleanup_ok = "container_cleanup_failed=0" in read(root / "audit.txt")
audit_ok = phases.get("round6-guard-denial") == 0 and cleanup_ok
overload_ok = any(r["status"] in {"capped", "operation-budget"} for r in plan) or bool(read(root / "round6-escalation.log"))

categories = (
    ("Functional correctness", original_ok and integrity_ok, new_found is not None, "original and added suite"),
    ("Data integrity", integrity_ok and soak_ok, new_found is not None and bool(soaks), "SQL/Redis model and soak reconciliation"),
    ("Thread safety", integrity_ok, new_found is not None, "contended mutations and callbacks"),
    ("Distributed concurrency", integrity_ok, new_found is not None, "two Engines under concurrent use"),
    ("Cache consistency", integrity_ok and fault_ok, bool(faults), "warm peers after fault and integrity suite"),
    ("Index correctness", integrity_ok and fault_ok, bool(faults), "unique/group model and recovery"),
    ("Tenant isolation", integrity_ok, new_found is not None, "simultaneous isolated tenant writes"),
    ("Serialization and ValueConverters", original_ok and integrity_ok, new_found is not None, "existing value checks and raw encoded PostgreSQL values"),
    ("Fault tolerance", fault_ok, bool(faults), "guarded disposable backend loss"),
    ("Crash recovery", original_ok and fault_ok, bool(faults), "original writer crash plus backend loss"),
    ("Resource management", life_ok, bool(lifecycle), "lifecycle and immediate renewal removal"),
    ("Sustained reliability", soak_ok, bool(soaks), "duration requirement and durable totals"),
    ("Scalability", scale_ok, completed_levels >= 2, "measured worker, entity and JVM sweeps within budget"),
    ("Performance efficiency", perf_ok, phases.get("round6-jfr-summary") is not None, "JFR and repeated latency samples"),
    ("Resource retention", life_ok and soak_ok, bool(lifecycle) and bool(soaks), "same-state GC and connection checkpoints plus full soak"),
    ("Overload behavior", False, False, "runner cap evidence only; backend overload recovery not scored" if overload_ok else "no demonstrated saturation"),
    ("Backend recovery", fault_ok, bool(faults), "direct backend state and subsequent indexed writes"),
    ("Operational safety", audit_ok, phases.get("round6-guard-denial") is not None, "guard denial and campaign cleanup; no claims about shared host SLAs"),
)
checks = [{"category": name, "assessment": status(ok, ran), "criterion": criterion} for name, ok, ran, criterion in categories]
if soaks and not soak_ok and phases.get("r6-soak") == 0:
    for check in checks:
        if check["category"] in {"Data integrity", "Sustained reliability", "Resource retention"}:
            check["assessment"] = "INCOMPLETE"
write("technical-scores.csv", ("category", "assessment", "criterion"), checks)
passed = sum(row["assessment"] == "PASS" for row in checks[:11])
eligible = all(row["assessment"] in {"PASS", "FAIL"} for row in checks[:11])
score = f"{100*passed/11:.2f}/100" if eligible else "INCOMPLETE"
module_data = rows(root / "module-results.csv")
modules = []
for r in module_data:
    engine = r["module"] == "Database-Engine"
    modules.append({"module": r["module"], "original_passed": r["passed"], "original_found": r["tests"], "new_passed": new_passed if engine else 0, "new_found": new_found if engine else 0, "assessment": status(int(r["passed"]) == int(r["tests"]) and (not engine or integrity_ok), int(r["tests"]) > 0)})
write("module-scores.csv", ("module", "original_passed", "original_found", "new_passed", "new_found", "assessment"), modules)
test_rows = rows(root / "surefire.csv")
test_rows.append(dict(module="Database-Engine", suite="Original cross-module", tests=junit("engine-tests.log", "found"), failures=junit("engine-tests.log", "failed"), errors=0, skipped=junit("engine-tests.log", "skipped")))
test_rows.append(dict(module="Database-Engine", suite="RoundSixIntegrityTest", tests=new_found, failures=junit("round6-integrity.log", "failed"), errors=0, skipped=junit("round6-integrity.log", "skipped")))
write("test-results.csv", ("module", "suite", "tests", "failures", "errors", "skipped"), test_rows)

gate = original_ok and integrity_ok and fault_ok and life_ok and soak_ok and perf_ok and audit_ok and scale_ok and all(r["status"] != "scheduled" or phases.get("r6-" + r["phase"]) == 0 for r in plan)
summary = [
    f"Round six profile: {mode}",
    f"Campaign gate: {'PASS' if gate else 'FAILED OR INCOMPLETE'}",
    f"Technical rubric: {score}; {passed}/11 verified categories passed",
    f"Original suite: {'90/90 passed' if original_ok else 'failed or incomplete'}",
    f"Added suite: {new_passed if new_passed is not None else 'unrecorded'}/{new_found if new_found is not None else 5} passed",
    f"Measured workload calls: {sum(int(r['successful']) for r in results)} successful, {sum(int(r['failed']) for r in results)} failed",
    f"Fault recovery: {status(fault_ok, bool(faults))}; lifecycle: {status(life_ok, bool(lifecycle))}; soak: {'INCOMPLETE' if soaks and not soak_ok and phases.get('r6-soak') == 0 else status(soak_ok, bool(soaks))}",
    "CPU rate, allocation, latency and throughput belong to the recorded quotas and host conditions.",
    "Shared-backend JVM shards do not establish multi-machine coherence. Replica failover, network partitions and production maximum capacity remain unverified.",
]
checkpoints = {row.get("checkpoint"): row for row in memory if row["phase"] == "soak" and row.get("checkpoint") in {"initial-gc", "final-gc"}}
if len(checkpoints) == 2:
    start_heap = int(checkpoints["initial-gc"]["heap_used"])
    end_heap = int(checkpoints["final-gc"]["heap_used"])
    summary.append(f"Soak retained heap at GC checkpoints: {start_heap} to {end_heap} bytes ({end_heap-start_heap:+d}). The checkpoint delta alone does not establish a leak.")
(root / "summary.txt").write_text("\n".join(summary) + "\n")
report = ["# Foundation Database round-six verification", "", *summary, "", "## Measurement boundaries", "", "Latency percentiles are bounded histogram upper estimates. CPU and allocation counters represent JVM deltas. JVM shards use disjoint datasets and simultaneous starts. Their throughput and percentiles are retained separately.", "", "Rows marked capped or only scheduled are incomplete. The interval estimates in the comparison use a triplicate t approximation and assume independent runs. The pinned historical outputs and current environment must be compared only for equivalent workloads.", "", "## Technical rubric", "", "| Category | Assessment | Criterion |", "| --- | --- | --- |"]
report.extend(f"| {r['category']} | {r['assessment']} | {r['criterion']} |" for r in checks)
(root / "verification-report.md").write_text("\n".join(report) + "\n")
(root / "confirmed-defects.md").write_text("# Defect classification\n\nThe automated runner does not independently establish a production defect. Investigate any failed invariant and reproduce it before classifying its cause. See the phase logs and verification report.\n")
packet = ["Foundation Database round-six evidence"]
for name in ("summary.txt", "environment.txt", "audit.txt", "phases.csv", "test-results.csv", "module-scores.csv", "technical-scores.csv", "benchmark-results.csv", "benchmark-comparison.csv", "historical-matrix-comparison.csv", "scalability-results.csv", "soak-results.csv", "fault-recovery-results.csv", "network-fault-results.csv", "lifecycle-retention.csv", "safeguards.txt"):
    body = read(root / name)
    if body:
        packet.extend((f"--- {name} ---", body))
for name, code in phases.items():
    if code:
        packet.extend((f"--- {name}.log (exit {code}, last 60 lines) ---", "\n".join(read(root / (name + ".log")).splitlines()[-60:])))
(root / "chatgpt-evidence.txt").write_text("\n".join(packet) + "\n")
sys.exit(0 if gate else 1)
R6REPORT
    cat >"$work/round6-campaign.sh" <<'R6CAMPAIGN'
#!/usr/bin/env bash

round6() {
    local base sample_workers memory_limit max_processes target repeat workload tier size workers forks phase gc
    local elapsed_limit=$limit remaining=$max_operations
    local group_path=$work/round6-worker-group.sh
    local round6_sources=("$work/round6-java/"*.java)
    local cp_round6
    local round6_classes=$work/round6-classes
    mkdir -p "$round6_classes" "$results/profiling" "$results/samples"
    printf 'phase,workload,tier,entities,workers,jvms,gc,budget,target_seconds,status\n' >"$results/round6-plan.csv"
    printf 'gate,required_evidence\n' >"$results/round6-rubric.csv"
    cat >>"$results/round6-rubric.csv" <<'CSV'
regression,90 existing automated tests passed
integrity,5 additional seeded model and concurrency cases passed
recovery,guarded abrupt Redis and PostgreSQL termination and indexed recovery passed
renewal,immediate cancellation regression and zero queues in lifecycle checkpoints
soak,requested duration reached with measured successes and authoritative reconciliation
scalability,progressive attempted levels and capped or failed levels recorded
performance,completed repeated measurements with bounded histogram and JFR samples
operational_safety,guard denial plus only campaign scope and resources cleaned
CSV
    run round6-guard-denial 15 bash -c '"$1" kill --signal KILL -- not-a-campaign-container; [[ $? == 125 ]]' _ "$work/test-bin/docker" || return 1
    run round6-compile 120 javac -J-Xmx512m --release 25 -cp "$cp_test" -processorpath "$classpath" -processor 'lombok.launch.AnnotationProcessorHider$AnnotationProcessor' -d "$round6_classes" "${round6_sources[@]}" || return 1
    cp_round6=$round6_classes:$cp_test
    run round6-integrity 150 "${test_java[@]}" "${flags[@]}" -cp "$cp_round6" "$package.RunRoundSixIntegration" || return 1

    cat >"$group_path" <<'WORKER_GROUP'
#!/usr/bin/env bash
set -Eeuo pipefail
classpath=$1 workload=$2 tier=$3 dataset=$4 workers=$5 seconds=$6 budget=$7 rate=$8 output=$9
shift 9
forks=$1 gc=$2
barrier=$(mktemp -d "$output/barrier-XXXXXXXX")
pids=()
cleanup_group() {
    local pid
    for pid in "${pids[@]}"; do kill -TERM "$pid" 2>/dev/null || true; done
    for pid in "${pids[@]}"; do wait "$pid" 2>/dev/null || true; done
}
trap cleanup_group EXIT
trap 'exit 143' TERM HUP
trap 'exit 130' INT
export FOUNDATION_R6_BARRIER=$barrier
for ((i=0; i<forks; i++)); do
    shard=$((dataset/forks + (i < dataset%forks)))
    lanes=$((workers/forks + (i < workers%forks)))
    calls=$((budget/forks + (i < budget%forks)))
    pace=$((rate/forks + (i < rate%forks)))
    java -Xms64m -Xmx512m "$gc" -cp "$classpath" me.trae.foundation.database.engine.integration.RoundSixBenchmark "$workload" "$tier" "$shard" "$lanes" "$seconds" "$calls" "$pace" "$output/jvm-$i" true "$i" "$forks" >"$output/jvm-$i.log" 2>&1 &
    pids+=("$!")
done
while :; do
    ready=0
    for ((i=0; i<forks; i++)); do
        [[ ! -f $barrier/$i.ready ]] || ready=$((ready+1))
        kill -0 "${pids[i]}" 2>/dev/null || { cat "$output/jvm-$i.log" >&2; exit 1; }
    done
    ((ready < forks)) || break
    sleep 0.1
done
touch "$barrier/start"
status=0
for pid in "${pids[@]}"; do wait "$pid" || status=1; done
pids=()
exit "$status"
WORKER_GROUP

    base=$((max_entities < 2000 ? max_entities : 2000))
    sample_workers=$((max_workers < 10 ? max_workers : 10))
    memory_limit=$((scope_memory_mib * 10))
    max_processes=$((scope_memory_mib / 768))
    if ((max_processes > 10)); then max_processes=10; fi
    if ((max_processes > max_jvms)); then max_processes=$max_jvms; fi
    printf 'Advanced limits: workers=%s entities=%s JVMs=%s rate=%s operations=%s disk_budget_mib=%s; modeled entity guard=%s concurrent JVM guard=%s\n' "$max_workers" "$max_entities" "$max_jvms" "$rate" "$max_operations" "$disk_budget_mib" "$memory_limit" "$max_processes" >>"$results/environment.txt"
    printf 'JVM sweep uses simultaneous subprocesses with disjoint namespace shards against a shared backend pair. Percentiles are per JVM. Capacity on multiple physical machines is unverified.\n' >>"$results/environment.txt"
    printf 'R6 JVM: -Xms64m -Xmx512m with G1GC or ZGC per phase. JFR profile sampled with 24 MiB and ten-minute bounds. Read phase warm-up at most 2s / 2000 calls, cold is one-pass unprimed. Histogram uses bounded logarithmic upper estimates, maximum exact.\n' >>"$results/environment.txt"

    if ((max_workers >= 1000 && max_entities >= 2000 && remaining >= 580000)); then
        run benchmark-reads 600 "${test_java[@]}" "${flags[@]}" -cp "$cp_test" "$package.RunDatabaseBenchmark" || return 1
        run benchmark-mutations 600 "${test_java[@]}" "${flags[@]}" -cp "$cp_test" "$package.RunMutationBenchmark" || return 1
        if ! awk -F, '$1 ~ /^[a-z][a-z-]+$/ && $2 ~ /^[0-9]+$/ {phases++; calls+=$3; errors+=$11} END {exit !(phases==48 && calls==580000 && errors==0)}' "$results/benchmark-reads.log" "$results/benchmark-mutations.log"; then
            echo 'Original matrix returned incomplete or failed counters.' >&2
            return 1
        fi
        remaining=$((remaining - 580000))
    else
        printf 'original-matrix,original-matrix,original-matrix,2000,1000,1,G1GC,580000,0,capped\n' >>"$results/round6-plan.csv"
    fi

    for tier in local redis postgres distributed; do
        for workload in read mixed; do
            [[ $tier != distributed || $workload != read ]] || continue
            run_round6_sample "$tier-$workload" "$workload" "$tier" "$base" "$sample_workers" 1 "$sample_seconds" G1GC || return 1
        done
    done
    for workload in hot cold missing unique group indexed count; do
        run_round6_sample "distributed-$workload" "$workload" distributed "$base" "$sample_workers" 1 "$sample_seconds" G1GC || return 1
    done
    FOUNDATION_R6_PAYLOAD_BYTES=4096 run_round6_sample payload-4096 read distributed "$base" "$sample_workers" 1 "$sample_seconds" G1GC || return 1
    run_round6_sample zmixed mixed distributed "$base" "$sample_workers" 1 "$sample_seconds" ZGC || return 1

    for workers in 1 10 100 500 1000 2500 5000 10000 25000 50000 100000; do
        if ((workers > max_workers || workers > scope_memory_mib * 8)); then
            printf 'workers-%s,read,distributed,%s,%s,1,G1GC,0,%s,capped\\n' "$workers" "$base" "$workers" "$sample_seconds" >>"$results/round6-plan.csv"
            continue
        fi
        for repeat in 1 2 3; do
            run_round6_sample "workers-$workers-$repeat" read distributed "$base" "$workers" 1 "$sample_seconds" G1GC || return 1
        done
        if ! round6_latency_gate "workers-$workers-3"; then break; fi
    done
    for size in 2000 10000 100000 1000000 10000000; do
        if ((size > max_entities || size > memory_limit)); then
            printf 'entities-%s,read,distributed,%s,%s,1,G1GC,0,%s,capped\\n' "$size" "$size" "$sample_workers" "$sample_seconds" >>"$results/round6-plan.csv"
            continue
        fi
        run_round6_sample "entities-$size" read distributed "$size" "$sample_workers" 1 "$sample_seconds" G1GC || return 1
        if ! round6_latency_gate "entities-$size"; then break; fi
    done
    for forks in 1 2 5 10 25 50 100; do
        if ((forks > max_processes || forks > rate || forks*2 > base || forks > max_workers)); then
            printf 'jvms-%s,read,distributed,%s,%s,%s,G1GC,0,%s,capped\\n' "$forks" "$base" "$sample_workers" "$forks" "$sample_seconds" >>"$results/round6-plan.csv"
            continue
        fi
        workers=$((sample_workers < forks ? forks : sample_workers))
        run_round6_sample "jvms-$forks" read distributed "$base" "$workers" "$forks" "$sample_seconds" G1GC || return 1
        if ! round6_latency_gate "jvms-$forks"; then break; fi
    done

    run round6-faults "$((fault_cycles * 75 + 30))" "${test_java[@]}" "${flags[@]}" -cp "$cp_round6" "$package.RoundSixFaults" "$fault_cycles" || return 1
    run round6-network 100 "${test_java[@]}" "${flags[@]}" -cp "$cp_round6" "$package.RoundSixRedisNetwork" 15 || return 1
    run round6-lifecycle "$((lifecycle_cycles * 8 + 40))" "${test_java[@]}" "${flags[@]}" -cp "$cp_round6" "$package.RoundSixLifecycle" "$lifecycle_cycles" || return 1

    if [[ $mode == ultimate ]]; then
        ((SECONDS < deadline)) || { echo 'Ultimate preparation budget elapsed before soak.' >&2; return 124; }
        deadline=$((SECONDS + soak_seconds + 240))
    elif ((deadline - SECONDS < soak_seconds + 180)); then
        printf 'soak,mixed,distributed,%s,%s,1,G1GC,0,%s,campaign-deadline\n' "$base" "$sample_workers" "$soak_seconds" >>"$results/round6-plan.csv"
        return 124
    fi

    target=$soak_seconds
    run_round6_sample soak mixed distributed "$base" "$sample_workers" 1 "$target" G1GC || return 1
    run round6-jfr-summary 120 java -Xmx256m "$work/embedded/SummarizeRoundFiveJfr.java" "$results/profiling" || return 1
}

run_round6_sample() {
    local name=$1 workload=$2 tier=$3 size=$4 workers=$5 forks=$6 seconds=$7 gc=$8
    local budget directory used code=0 allowance checkpoints=0
    budget=$((seconds * rate))
    if [[ $name == soak ]]; then budget=$remaining; checkpoints=1; fi
    if ((budget > remaining)); then budget=$remaining; fi
    if [[ $workload == cold ]] && ((budget > size)); then budget=$size; fi
    if ((budget < forks || remaining < 1)); then
        printf '%s,%s,%s,%s,%s,%s,%s,0,%s,operation-budget\n' "$name" "$workload" "$tier" "$size" "$workers" "$forks" "$gc" "$seconds" >>"$results/round6-plan.csv"
        return 125
    fi

    directory=$results/samples/$name
    mkdir "$directory"
    allowance=$((size / 20 + 100))
    if ((allowance > 1800)); then allowance=1800; fi
    printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,scheduled\n' "$name" "$workload" "$tier" "$size" "$workers" "$forks" "$gc" "$budget" "$seconds" >>"$results/round6-plan.csv"
    run "r6-$name" "$((seconds + allowance))" env "FOUNDATION_R6_CHECKPOINTS=$checkpoints" "FOUNDATION_R6_PAYLOAD_BYTES=${FOUNDATION_R6_PAYLOAD_BYTES:-0}" bash "$group_path" "$cp_round6" "$workload" "$tier" "$size" "$workers" "$seconds" "$budget" "$rate" "$directory" "$forks" "-XX:+Use$gc" || code=$?
    local recording
    for recording in "$directory"/jvm-*.jfr; do
        if [[ -f $recording ]]; then
            mv -- "$recording" "$results/profiling/$name-${recording##*/}"
        fi
    done
    used=$(awk -F, '$1 ~ /^(read|mixed|cold|hot|missing|unique|group|indexed|count)$/ {sum+=$10} END {printf "%.0f",sum+0}' "$directory"/jvm-*.log 2>/dev/null || true)
    if ((code)); then used=$budget; fi
    remaining=$((remaining - used))
    printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,exit-%s\n' "$name" "$workload" "$tier" "$size" "$workers" "$forks" "$gc" "$budget" "$seconds" "$code" >>"$results/round6-plan.csv"
    return "$code"
}

round6_latency_gate() {
    local stage=$1
    if awk -F, '$1 == "read" && $18 >= 750 {slow=1} END {exit !slow}' "$results/samples/$stage"/jvm-*.log; then
        printf '%s p99 latency reached 750 ms; further levels on this axis were skipped.\n' "$stage" >>"$results/round6-escalation.log"
        return 1
    fi
}
R6CAMPAIGN
    source "$work/round6-campaign.sh"
fi
# END ROUND SIX BUNDLE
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
    printf 'Original benchmark JVM: -Xms256m -Xmx1g -XX:+UseG1GC\nRunner scope: CPU quota=%s%% memory=%s MiB tasks=%s no swap\nBackends: %s CPUs, %s MiB per container, no swap, private bridge, authenticated explicitly bound loopback ports; PostgreSQL 4 pooled connections per Engine; Redis AOF everysec\n' "$scope_cpu" "$scope_memory_mib" "$scope_tasks" "$backend_cpu" "$backend_memory_mib"
    printf 'Host abort thresholds: below 8 GiB available RAM, below 10 GiB free on a working filesystem, or sustained host CPU at or above 85%% for 15 seconds\n'
    printf 'Original matrix: 48 fixed-work phases, 1/10/100/1000 workers. Sustained warm phases: 5 seconds or 750000 calls, 1/1000 virtual workers. Retention: 180 seconds, 10 workers, 2000 entities, 20 churn cycles, 10 lifecycles.\n'
} >"$results/environment.txt" 2>&1

src=$work/Foundation
run clone 240 git clone --quiet --no-checkout "$repo" "$src"
requested_commit=$(git -C "$src" rev-parse --verify --end-of-options "$ref^{commit}")
run checkout 120 git -C "$src" checkout --detach "$requested_commit"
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
container_limits=(--memory "${backend_memory_mib}m" --memory-swap "${backend_memory_mib}m" --cpus "$backend_cpu" --pids-limit 256 --ulimit "fsize=$((disk_budget_mib * 1024 * 1024))" --log-driver local --log-opt max-size=10m --log-opt max-file=2)
postgres_limits=()
if ((advanced)); then postgres_limits=(-c max_wal_size=256MB -c min_wal_size=80MB -c temp_file_limit=131072); fi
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
run start-postgres 45 docker run -d --label "$label=$suffix" --name "$pg" --network "$network" "${container_limits[@]}" -p "127.0.0.1:$pg_port:5432" -e POSTGRES_USER=foundation_test -e POSTGRES_PASSWORD "$postgres_image" "${postgres_limits[@]}"
unset POSTGRES_PASSWORD
printf 'appendonly yes\nappendfsync everysec\nrequirepass %s\n' "$FOUNDATION_TEST_REDIS_PASSWORD" >"$work/redis.conf"
if ((advanced)); then
    printf 'maxmemory %smb\nmaxmemory-policy noeviction\nauto-aof-rewrite-percentage 100\nauto-aof-rewrite-min-size 64mb\n' "$((backend_memory_mib / 2))" >>"$work/redis.conf"
fi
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
case "$#:${1:-}" in
    5:restart) [[ $2 == --timeout && $3 == 5 && $4 == -- ]] || exit 125; name=$5 ;;
    5:kill) [[ $2 == --signal && $3 == KILL && $4 == -- ]] || exit 125; name=$5 ;;
    3:start) [[ $2 == -- ]] || exit 125; name=$3 ;;
    *) echo 'Test Docker guard: command denied' >&2; exit 125 ;;
esac
case "$name" in
    "$FOUNDATION_TEST_POSTGRES_CONTAINER") id=$FOUNDATION_RUN_PG_ID; internal=5432; port=$FOUNDATION_TEST_POSTGRES_PORT ;;
    "$FOUNDATION_TEST_REDIS_CONTAINER") id=$FOUNDATION_RUN_REDIS_ID; internal=6379; port=$FOUNDATION_TEST_REDIS_PORT ;;
    *) echo 'Test Docker guard: container denied' >&2; exit 125 ;;
esac
[[ $id =~ ^[0-9a-f]{64}$ && $port =~ ^[0-9]+$ && -n $FOUNDATION_RUN_OWNER ]] || exit 125
docker_call() { timeout -k 2s 22s "$FOUNDATION_RUN_DOCKER" "$@"; }
[[ $(docker_call inspect -f "{{.Id}}|{{.Name}}|{{index .Config.Labels \"$FOUNDATION_RUN_LABEL\"}}" "$id") == "$id|/$name|$FOUNDATION_RUN_OWNER" ]] || exit 125
[[ $(docker_call inspect -f "{{range index .HostConfig.PortBindings \"$internal/tcp\"}}{{.HostIp}}:{{.HostPort}}{{end}}" "$id") == "127.0.0.1:$port" ]] || exit 125
if [[ $1 != start ]]; then
    [[ $(docker_call port "$id" "$internal/tcp") == "127.0.0.1:$port" ]] || exit 125
fi
case "$1" in
    restart) docker_call restart --timeout 5 -- "$id" ;;
    kill) docker_call kill --signal KILL -- "$id" ;;
    start) docker_call start -- "$id" ;;
esac
if [[ $1 != kill ]]; then
    [[ $(docker_call port "$id" "$internal/tcp") == "127.0.0.1:$port" ]] || { echo 'Disposable backend port changed after restart' >&2; exit 125; }
fi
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
if ((advanced)); then
    round6
    exit $?
fi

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
