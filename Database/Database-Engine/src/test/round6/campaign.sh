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
