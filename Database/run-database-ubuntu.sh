#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
export LC_ALL=C TZ=UTC
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS MAVEN_ARGS MAVEN_OPTS
unset FOUNDATION_R6_GUARD_BASH FOUNDATION_R6_GUARD_PATH

repo=https://github.com/TR4E/Foundation.git
ref=origin/HEAD
check_only=0
verify_execution=0
output=$PWD
mode=tests-only
limit=2700
min_mib=8192
min_disk_kib=$((10 * 1024 * 1024))
max_host_cpu=85
max_workers=1000
max_entities=10000
worker_limit_supplied=0
entity_limit_supplied=0
scope_cpu_supplied=0
scope_memory_supplied=0
backend_cpu_supplied=0
backend_memory_supplied=0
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

Default: run the regression suite on the repository default branch (origin/HEAD).
Use --round1 through --round7 to run individual verification rounds.
Use --check to validate arguments without provisioning or running a workload.
Use --verify-execution to run correctness stages and short workload probes without full campaign scoring.
With --benchmarks: also run the 48 original phases, R3/R4 warm-read comparison,
and round-five retention. Run this mode in a production maintenance window.
With --comprehensive: run the current revision, extra integrity tests, workload
and saturation sweeps, recovery and lifecycle checks, with a 30-minute soak.
With --extreme: schedule extended checks and a one-hour soak within six hours.
With --ultimate: schedule the extended checks and a separately bounded 24-hour soak.
With --numerical: run Round Seven against the current revision with bounded mutation,
recovery, lifecycle, and application simulation workloads.
With --everything: run Unified and Ultimate coverage in one campaign with two distinct soaks.
With --unified: run Rounds 1â€“7 on the same revision and report seven current technical
scores plus a separate historical roster audit. CPU, memory, timeout, disk and ownership guards still apply.
Advanced plans stop escalating on headroom, timeout, verification or latency gates.
The tests-only and unified profiles include cache regression checks.
Ultimate also checks the cache backlog, observes the default cache lifetimes,
and measures distributed bulk group reads at additional worker counts.

Advanced options (positive decimal integers):
  --max-workers N (1000, ceiling 100000) --max-entities N (10000, ceiling 10000000)
  --max-jvms N (2, ceiling 100) --sample-seconds N (5) --soak-seconds N
  --max-operations N --rate N (500 per second for paced phases)
  --scope-cpu-percent N (200) --scope-memory-mib N (3072) --scope-tasks N (384)
  --backend-cpus N (1) --backend-memory-mib N (2048) --disk-budget-mib N (3072)
  --lifecycle-cycles N --fault-cycles N
The JVM count and dataset ceilings are reduced explicitly by capacity gates.
The shared campaign measures the selected revision and runs archived R3/R4 calibration separately.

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
        --benchmarks) mode=benchmarks; shift ;;
        --comprehensive|--extreme|--ultimate|--everything|--numerical|--unified|--round1|--round2|--round3|--round4|--round5|--round6|--round7) mode=${1#--}; shift ;;
        --max-workers|--max-entities|--max-jvms|--sample-seconds|--soak-seconds|--max-operations|--rate|--scope-cpu-percent|--scope-memory-mib|--scope-tasks|--backend-cpus|--backend-memory-mib|--disk-budget-mib|--lifecycle-cycles|--fault-cycles)
            [[ $# -ge 2 && $2 =~ ^[1-9][0-9]{0,9}$ ]] || { echo "Expected a positive decimal integer for $1" >&2; exit 2; }
            parameter=${1#--}
            case "$parameter" in
                scope-cpu-percent) parameter=scope-cpu; scope_cpu_supplied=1 ;;
                scope-memory-mib) scope_memory_supplied=1 ;;
                backend-cpus) parameter=backend-cpu; backend_cpu_supplied=1 ;;
                backend-memory-mib) backend_memory_supplied=1 ;;
                max-workers) worker_limit_supplied=1 ;;
                max-entities) entity_limit_supplied=1 ;;
            esac
            printf -v "${parameter//-/_}" '%s' "$2"
            shift 2 ;;
        --check) check_only=1; shift ;;
        --verify-execution) verify_execution=1; shift ;;
        --help|-h) usage; exit 0 ;;
        *) printf 'Unknown option: %s\n' "$1" >&2; usage >&2; exit 2 ;;
    esac
done

advanced=0
case "$mode" in
    comprehensive) advanced=1; limit=5400; default_soak=1800; default_operations=3000000; default_lifecycle=25; default_faults=1 ;;
    extreme) advanced=1; limit=21000; default_soak=3600; default_operations=10000000; default_lifecycle=100; default_faults=3 ;;
    numerical|round7) advanced=1; limit=3000; default_soak=180; default_operations=3000000; default_lifecycle=100; default_faults=1 ;;
    everything)
        advanced=1; limit=21600; default_soak=180; default_operations=185000000; default_lifecycle=100; default_faults=3
        ((worker_limit_supplied)) || max_workers=100000
        ((entity_limit_supplied)) || max_entities=100000
        ;;
    unified)
        advanced=1; limit=4200; default_soak=180; default_operations=185000000; default_lifecycle=100; default_faults=1
        ((worker_limit_supplied)) || max_workers=100000
        ((entity_limit_supplied)) || max_entities=100000
        ;;
    round6) advanced=1; limit=3000; default_soak=180; default_operations=3000000; default_lifecycle=3; default_faults=1 ;;
    ultimate) advanced=1; limit=2700; default_soak=86400; default_operations=50000000; default_lifecycle=100; default_faults=3 ;;
esac
if ((advanced)); then
    ((soak_seconds > 0)) || soak_seconds=$default_soak
    ((max_operations > 0)) || max_operations=$default_operations
    ((lifecycle_cycles > 0)) || lifecycle_cycles=$default_lifecycle
    ((fault_cycles > 0)) || fault_cycles=$default_faults
fi
if [[ $mode == everything ]]; then
    if ((soak_seconds < 5)); then
        echo 'Everything requires at least five seconds for both soaks.' >&2
        exit 2
    fi
    if ((verify_execution)); then
        limit=1200
        backend_cpu=1
        backend_memory_mib=256
    else
        ((scope_cpu_supplied)) || scope_cpu=800
        ((scope_memory_supplied)) || scope_memory_mib=16384
        ((backend_cpu_supplied)) || backend_cpu=4
        ((backend_memory_supplied)) || backend_memory_mib=4096
    fi
fi
if [[ $mode == numerical || $mode == round7 || $mode == unified ]] && ((lifecycle_cycles > 1000 || soak_seconds > 3600)); then
    echo 'Numerical profile permits up to 1000 LOCAL lifecycle cycles and a 3600-second retention workload.' >&2
    exit 2
fi
if ((max_workers > 100000 || max_entities < 2 || max_entities > 10000000 || max_jvms > 100 || sample_seconds > 60 ||
     max_operations > 1000000000 || soak_seconds > 86400 || rate > 1000000 || lifecycle_cycles > 3000 || fault_cycles > 30 ||
     scope_memory_mib < 1024 || backend_memory_mib < 256 || scope_tasks < 64)); then
    echo 'One or more limits are outside supported bounds.' >&2
    exit 2
fi

plan_options=(--profile "$mode" --max-workers "$max_workers" --max-entities "$max_entities" --max-jvms "$max_jvms"
    --sample-seconds "$sample_seconds" --rate "$rate" --scope-memory-mib "$scope_memory_mib")
((max_operations == 0)) || plan_options+=(--max-operations "$max_operations")
((soak_seconds == 0)) || plan_options+=(--soak-seconds "$soak_seconds")
((lifecycle_cycles == 0)) || plan_options+=(--lifecycle-cycles "$lifecycle_cycles")
((fault_cycles == 0)) || plan_options+=(--fault-cycles "$fault_cycles")
((verify_execution == 0)) || plan_options+=(--verify-execution)

if ((check_only)); then
    local_database=$(cd -- "$(dirname -- "$0")" && pwd -P)
    local_campaign=$local_database/Database-Engine/src/test/py/campaign.py
    if [[ -f $local_campaign ]]; then
        python3 -B "$local_campaign" --root "$local_database/.." --results "$output" "${plan_options[@]}" --check-plan
    else
        printf 'Shared campaign files are required for a local plan check. Use the launcher from a Foundation checkout.\n' >&2
        exit 2
    fi
    printf 'Scope CPU=%s%%, memory=%s MiB; backend CPU=%s, memory=%s MiB each\n' "$scope_cpu" "$scope_memory_mib" "$backend_cpu" "$backend_memory_mib"
    printf 'Validated profile=%s ref=%s\n' "$mode" "$ref"
    exit 0
fi

for command in git mvn docker curl python3 timeout tar sha256sum awk df lscpu mktemp flock nice ionice prlimit install systemd-run systemctl; do
    command -v "$command" >/dev/null || { printf 'Missing command: %s\n' "$command" >&2; exit 2; }
done
[[ $(uname -s) == Linux ]] || { echo 'Run this script on Ubuntu/Linux.' >&2; exit 2; }
python_version=$(python3 --version)
if [[ ! $python_version =~ ^Python\ 3[.]([0-9]+)[.] || ${BASH_REMATCH[1]} -lt 10 ]]; then
    echo 'Python 3.10 or later is required.' >&2; exit 2
fi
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

stop_scope() {
    local scope_status=0
    if [[ -n $active_scope ]]; then
        if ! timeout 12s systemctl stop "$active_scope" >/dev/null 2>&1; then
            timeout 5s systemctl is-active --quiet "$active_scope" || scope_status=$?
            if ((scope_status != 3 && scope_status != 4)); then
                return 1
            fi
        fi
        active_scope=
    fi
}

stop_phase() {
    local status=0
    stop_scope || status=1
    if [[ -n $active_pid ]]; then
        kill -TERM "$active_pid" 2>/dev/null || true
        wait "$active_pid" 2>/dev/null || true
    fi
    if [[ -n $monitor_pid ]]; then
        kill "$monitor_pid" 2>/dev/null || true
        wait "$monitor_pid" 2>/dev/null || true
    fi
    return "$status"
}

cleanup() {
    local status=$? container container_id expected_id network_id remaining cleanup_failed=0 archive
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    if ! stop_phase; then
        printf 'Could not confirm transient scope cleanup: %s\n' "$active_scope" >>"$results/safeguards.txt"
        cleanup_failed=1
    fi
    # Never remove any existing Docker resource without this run's exact label.
    if ((docker_resources_possible)); then
        if ! timeout 10s docker info >/dev/null 2>&1; then
            cleanup_failed=1
        else
            for container in "$redis" "$pg"; do
                container_id=$(timeout 10s docker inspect -f '{{.Id}}' "$container" 2>/dev/null) || continue
                if [[ $container == "$pg" ]]; then expected_id=${FOUNDATION_RUN_PG_ID:-}; else expected_id=${FOUNDATION_RUN_REDIS_ID:-}; fi
                if [[ -n $expected_id && $container_id != "$expected_id" ]] ||
                   [[ $(timeout 10s docker inspect -f "{{.Name}}|{{index .Config.Labels \"$label\"}}" "$container_id" 2>/dev/null) != "/$container|$suffix" ]]; then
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
    printf 'container_cleanup_failed=%s\n' "$cleanup_failed" >"$results/audit.txt"
    if [[ -n ${shared:-} && -f $shared/campaign.py ]]; then
        report_args=(--root "$src" --results "$results" --profile "$mode" --reports-only)
        ((verify_execution == 0)) || report_args+=(--verify-execution)
        ((soak_seconds == 0)) || report_args+=(--soak-seconds "$soak_seconds")
        if ! timeout -k 5s 260s python3 -B "$shared/campaign.py" "${report_args[@]}" && ((status == 0)); then
            status=1
        fi
    fi
    if [[ $mode == everything ]] && ((status)) && grep -Eq '^(PASS|BOUNDED PASS),' "$results/everything-verification-gate.csv" 2>/dev/null; then
        fail_everything_gate
    fi
    printf 'exit_code=%s\nwall_seconds=%s\nmode=%s\ncommit=%s\ncontainer_cleanup_failed=%s\n' "$status" "$SECONDS" "$mode" "$commit" "$cleanup_failed" >"$results/run-status.txt"
    if [[ -f $results/chatgpt-evidence.txt ]]; then
        printf '\n--- run-status.txt ---\n' >>"$results/chatgpt-evidence.txt"
        cat "$results/run-status.txt" >>"$results/chatgpt-evidence.txt"
    fi
    if [[ -n ${shared:-} && -f $shared/campaign.py ]]; then
        timeout -k 5s 60s python3 -B "$shared/campaign.py" --root "$src" --results "$results" --redact-only || {
            fail_everything_gate
            printf 'exit_code=1\nwall_seconds=%s\nmode=%s\ncommit=%s\ncontainer_cleanup_failed=%s\nredaction_failed=1\n' "$SECONDS" "$mode" "$commit" "$cleanup_failed" >"$results/run-status.txt"
            echo 'Evidence redaction failed. Do not upload the results.' >&2
            exit 1
        }
    fi
    rm -rf -- "$work"
    archive=$results.tar.gz
    if ! timeout -k 10s 180s nice -n 10 ionice -c 3 tar -czf "$archive.partial" -C "$output" "$suffix" || ! mv -- "$archive.partial" "$archive"; then
        fail_everything_gate
        rm -f -- "$archive.partial"
        printf 'exit_code=1\nwall_seconds=%s\nmode=%s\ncommit=%s\ncontainer_cleanup_failed=%s\narchive_failed=1\n' "$SECONDS" "$mode" "$commit" "$cleanup_failed" >"$results/run-status.txt"
        printf 'Evidence archive failed. Use the evidence directory: %s\n' "$results" >&2
        exit 1
    fi
    printf '\nEvidence directory: %s\nUpload archive: %s\n' "$results" "$archive"
    [[ ! -f $results/summary.txt ]] || cat "$results/summary.txt"
    exit "$status"
}

fail_everything_gate() {
    if [[ $mode == everything ]]; then
        local scope=full
        ((verify_execution == 0)) || scope=bounded
        printf 'status,scope\nFAIL,%s\n' "$scope" >"$results/everything-verification-gate.csv"
    fi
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
    local phase=$1 cap=$2 started=$SECONDS status=0 available max_file_bytes=$((disk_budget_mib * 1024 * 1024))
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
        -p "CPUQuota=$scope_cpu%" -p "MemoryMax=${scope_memory_mib}M" -p MemorySwapMax=0 -p "TasksMax=$scope_tasks" \
        -- nice -n 10 ionice -c 3 prlimit --fsize="$max_file_bytes:$max_file_bytes" -- "$@" >"$results/$phase.log" 2>&1 &
    active_pid=$!
    monitor "$phase" "$active_pid" &
    monitor_pid=$!
    wait "$active_pid" || status=$?
    active_pid=
    kill "$monitor_pid" 2>/dev/null || true
    wait "$monitor_pid" 2>/dev/null || true
    monitor_pid=
    # Stop only the transient scope created for this phase, including stray children.
    if ! stop_scope; then
        printf '%s could not confirm transient scope cleanup: %s\n' "$phase" "$active_scope" >>"$results/safeguards.txt"
        status=125
    fi
    if [[ -s $results/safeguards.txt ]]; then status=125; fi
    printf '%s,%s,%s\n' "$phase" "$status" "$((SECONDS-started))" >>"$results/phases.csv"
    if ((status)); then printf 'Phase %s exited %s. See its log.\n' "$phase" "$status" >&2; fi
    return "$status"
}

jdk25() {
    [[ -x $1/bin/javac && -x $1/bin/jfr ]] && "$1/bin/javac" -version 2>&1 | grep -Eq '^javac 25([.[:space:]]|$)'
}

prepare_jdk() {
    local candidate arch url checksum metadata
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
        metadata=$(python3 -B "$shared/jdk_metadata.py" "$work/jdk.json") || return 1
        read -r url checksum <<<"$metadata"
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

check_headroom bootstrap
src=$work/Foundation
run clone 240 git clone --quiet --no-checkout "$repo" "$src"
if ! requested_commit=$(git -C "$src" rev-parse --verify --end-of-options "$ref^{commit}" 2>/dev/null); then
    requested_commit=$(git -C "$src" rev-parse --verify --end-of-options "origin/$ref^{commit}") || {
        printf 'Could not resolve the requested revision: %s\n' "$ref" >&2; exit 2;
    }
fi
run checkout 120 git -C "$src" checkout --detach "$requested_commit"
commit=$(git -C "$src" rev-parse HEAD)
printf 'Tested commit: %s\n' "$commit" >>"$results/environment.txt"
test_root=$src/Database/Database-Engine/src/test
shared=$test_root/py
[[ -f $shared/campaign.py && -f $test_root/round6/etc/docker-guard.sh ]] || {
    echo 'The selected revision does not contain the shared campaign. Select a compatible published ref.' >&2
    exit 2
}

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

read -r postgres_image redis_image <<<"$(python3 -B "$shared/docker_backend.py" images)"
[[ $postgres_image =~ ^postgres@sha256:[a-f0-9]{64}$ && $redis_image =~ ^redis@sha256:[a-f0-9]{64}$ ]] || {
    echo 'Shared backend image references must be pinned.' >&2; exit 2;
}
timeout 10s docker image inspect "$postgres_image" >/dev/null 2>&1 || run pull-postgres 240 docker pull "$postgres_image"
timeout 10s docker image inspect "$redis_image" >/dev/null 2>&1 || run pull-redis 240 docker pull "$redis_image"
docker_resources_possible=1
run create-network 30 docker network create --driver bridge --opt com.docker.network.bridge.gateway_mode_ipv4=nat --label "$label=$suffix" "$network"
container_limits=(--memory "${backend_memory_mib}m" --memory-swap "${backend_memory_mib}m" --cpus "$backend_cpu" --pids-limit 256 --ulimit "fsize=$((disk_budget_mib * 1024 * 1024))" --log-driver local --log-opt max-size=10m --log-opt max-file=2)
export FOUNDATION_RUN_BACKEND_CPUS=$backend_cpu FOUNDATION_RUN_BACKEND_MEMORY_MIB=$backend_memory_mib
postgres_limits=()
if ((advanced)); then postgres_limits=(-c max_wal_size=256MB -c min_wal_size=80MB -c temp_file_limit=131072); fi
# Ask the kernel for two distinct unused loopback ports, then publish explicit
# host ports. Docker's omitted host-port syntax may reallocate on restart.
# If another process wins the bind race, docker run fails; never stop that process.
port_pair=$(python3 -B "$shared/docker_backend.py" allocate-ports)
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
export FOUNDATION_TEST_POSTGRES_PORT FOUNDATION_TEST_REDIS_PORT
unset FOUNDATION_TEST_REDIS_USERNAME
{
    printf 'Disposable backend ports: PostgreSQL=%s Redis=%s (loopback only)\n' "$FOUNDATION_TEST_POSTGRES_PORT" "$FOUNDATION_TEST_REDIS_PORT"
    timeout 10s docker exec "$pg" postgres --version
    timeout 10s docker exec "$redis" redis-server --version
    timeout 10s docker image inspect -f '{{.Id}} {{json .RepoDigests}}' "$postgres_image" "$redis_image"
} >>"$results/environment.txt"


export FOUNDATION_REAL_DOCKER=$real_docker FOUNDATION_RUN_DOCKER=$real_docker FOUNDATION_RUN_LABEL=$label FOUNDATION_RUN_OWNER=$suffix
FOUNDATION_RUN_PG_ID=$(timeout 10s docker inspect -f '{{.Id}}' "$pg")
FOUNDATION_RUN_REDIS_ID=$(timeout 10s docker inspect -f '{{.Id}}' "$redis")
export FOUNDATION_RUN_PG_ID FOUNDATION_RUN_REDIS_ID
python3 -B "$shared/docker_backend.py" verify
mkdir -p "$work/test-bin"
install -m 0700 "$test_root/round6/etc/docker-guard.sh" "$work/test-bin/docker"
printf '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"/>\n' >"$work/settings.xml"

remaining=$((deadline - SECONDS))
((remaining > 0)) || exit 124
campaign_args=(--root "$src" --work "$work/campaign" --results "$results" --commit "$commit"
    --limit "$remaining" --maven-repo "$work/m2" --maven-settings "$work/settings.xml" "${plan_options[@]}")
if [[ $mode == everything ]] && ((verify_execution == 0)); then
    deadline=$((deadline + 2 * (soak_seconds + 240)))
elif [[ $mode == ultimate ]] && ((verify_execution == 0)); then
    # The shared plan separately enforces the preparation and soak deadlines.
    deadline=$((deadline + soak_seconds + 240))
fi
run campaign "$((deadline-SECONDS))" env "PATH=$work/test-bin:$PATH" python3 -B "$shared/campaign.py" "${campaign_args[@]}"
