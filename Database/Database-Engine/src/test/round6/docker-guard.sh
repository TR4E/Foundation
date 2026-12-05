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
