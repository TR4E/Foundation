#!/usr/bin/env bash
set -Eeuo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd -P)
runner=$(cd -- "$here/../../../../.." && pwd -P)/run-database-ubuntu.sh
native_scope=0
if [[ ${1:-} == --native-scope ]]; then native_scope=1; shift; fi
(($# == 0)) || exit 2
bash -n "$runner"

for profile in tests-only benchmarks round1 round2 round3 round4 round5 round6 round7 comprehensive extreme ultimate numerical unified; do
    bash "$runner" --check "--$profile" | grep -q 'ref=origin/HEAD$'
done
bash "$runner" --check --benchmarks --ref refs/heads/custom | grep -q 'ref=refs/heads/custom$'
if grep -Eq '^ *(cat|python3) .*<<.*(JAVA|PY|R6REPORT|UNIFIED)' "$runner"; then
    echo 'Test source is embedded in the Ubuntu launcher' >&2
    exit 1
fi

for args in '--ultimate --max-workers 100001' '--extreme --max-operations 1000000001' '--comprehensive --max-jvms abc' '--ultimate --soak-seconds 86401'; do
    read -ra flags <<<"$args"
    if bash "$runner" "${flags[@]}" >/dev/null 2>&1; then
        echo "Invalid budget was accepted: $args" >&2
        exit 1
    else
        [[ $? == 2 ]]
    fi
done

results=$(mktemp -d)
trap 'rm -rf -- "$results"' EXIT
mkdir "$results/bin"
export PATH="$results/bin:$PATH"
export FOUNDATION_RUN_OWNER=round-six-mock FOUNDATION_RUN_LABEL=foundation.database.campaign
export FOUNDATION_TEST_POSTGRES_CONTAINER=mock-pg FOUNDATION_TEST_POSTGRES_PORT=32519
export FOUNDATION_TEST_REDIS_CONTAINER=mock-redis FOUNDATION_TEST_REDIS_PORT=32520
export FOUNDATION_RUN_PG_ID=$(printf '%064d' 2) FOUNDATION_RUN_REDIS_ID=$(printf '%064d' 3)
export FOUNDATION_RUN_DOCKER="$results/bin/fake-docker" MOCK_CALLS="$results/guard.log"
cat >"$FOUNDATION_RUN_DOCKER" <<'DOCKER'
#!/usr/bin/env bash
set -Eeuo pipefail
case $1 in
    inspect)
        case "$3" in
            *HostConfig*) printf '127.0.0.1:%s\n' "$FOUNDATION_TEST_POSTGRES_PORT" ;;
            *) printf '%s|/%s|%s\n' "$FOUNDATION_RUN_PG_ID" "$FOUNDATION_TEST_POSTGRES_CONTAINER" "${MOCK_OWNER:-$FOUNDATION_RUN_OWNER}" ;;
        esac
        ;;
    port) printf '127.0.0.1:%s\n' "${MOCK_PORT:-$FOUNDATION_TEST_POSTGRES_PORT}" ;;
    restart|kill|start) printf '%s\n' "$*" >>"$MOCK_CALLS" ;;
    *) exit 9 ;;
esac
DOCKER
chmod 0700 "$FOUNDATION_RUN_DOCKER"
if bash "$here/docker-guard.sh" restart --timeout 5 -- unrelated; then exit 1; else [[ $? == 125 ]]; fi
[[ ! -e $MOCK_CALLS ]]
if env MOCK_OWNER=another-owner bash "$here/docker-guard.sh" kill --signal KILL -- mock-pg; then exit 1; else [[ $? == 125 ]]; fi
[[ ! -e $MOCK_CALLS ]]
if env MOCK_PORT=12345 bash "$here/docker-guard.sh" restart --timeout 5 -- mock-pg; then exit 1; else [[ $? == 125 ]]; fi
[[ ! -e $MOCK_CALLS ]]
bash "$here/docker-guard.sh" restart --timeout 5 -- mock-pg
bash "$here/docker-guard.sh" kill --signal KILL -- mock-pg
bash "$here/docker-guard.sh" start -- mock-pg
[[ $(wc -l <"$MOCK_CALLS") == 3 ]]
grep -q -- "$FOUNDATION_RUN_PG_ID" "$MOCK_CALLS"

if ((!native_scope)); then
    cat >"$results/bin/systemd-run" <<'SCOPE'
#!/usr/bin/env bash
while [[ $# -gt 0 && $1 != -- ]]; do shift; done
shift
exec "$@"
SCOPE
    cat >"$results/bin/systemctl" <<'SCOPE_STOP'
#!/usr/bin/env bash
printf '%s\n' "$*" >>"$MOCK_CALLS"
SCOPE_STOP
    chmod 0700 "$results/bin/systemd-run" "$results/bin/systemctl"
fi
sed -n '/^run() {$/,/^}$/p' "$runner" >"$results/run-function.sh"
source "$results/run-function.sh"
check_headroom() { return 0; }
monitor() { return 0; }
suffix=round-six-check-$$
scope_cpu=200 scope_memory_mib=3072 scope_tasks=384 disk_budget_mib=3072
deadline=$((SECONDS+30))
printf 'phase,exit_code,elapsed_seconds\n' >"$results/phases.csv"
run check-success 5 awk '/^Max file size/ {exit ($4 != 3221225472 || $5 != 3221225472)}' /proc/self/limits
if ((native_scope)); then
    run check-cgroup 5 bash -c '
        set -eu
        path=/sys/fs/cgroup$(cut -d: -f3 /proc/self/cgroup)
        [[ $(cat "$path/memory.max") == 3221225472 ]]
        [[ $(cat "$path/memory.swap.max") == 0 ]]
        [[ $(cat "$path/pids.max") == 384 ]]
        read -r quota period <"$path/cpu.max"
        ((quota == 2 * period))
    '
fi
if run check-timeout 1 sleep 15; then exit 1; else [[ $? == 124 ]]; fi
grep -q '^check-timeout,124,' "$results/phases.csv"
if ((native_scope)); then
    if systemctl is-active --quiet "$suffix-check-timeout.scope"; then exit 1; fi
else
    grep -q "^stop $suffix-check-timeout.scope$" "$MOCK_CALLS"
fi
echo 'Passed syntax, invalid budgets, wrong names/ownership/ports, valid owned operations, phase timeout, and scoped cleanup checks.'
