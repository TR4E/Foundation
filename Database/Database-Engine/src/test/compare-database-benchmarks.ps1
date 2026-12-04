$ErrorActionPreference = 'Stop'
$metrics = 'seconds', 'successful_ops_per_second', 'mean_ms', 'p50_ms', 'p95_ms', 'p99_ms', 'max_ms', 'errors', 'error_percent', 'heap_start_mib', 'heap_peak_mib', 'heap_end_mib', 'nonheap_peak_mib', 'pool_avg_active', 'pool_peak_active', 'pool_peak_waiters', 'pool_peak_total'

$comparison = foreach ($file in 'benchmark-results', 'benchmark-mutations') {
    $baseline = @(Import-Csv -LiteralPath (Join-Path $PSScriptRoot "$file-round2.csv"))
    $current = @(Import-Csv -LiteralPath (Join-Path $PSScriptRoot "$file.csv") | Where-Object { $_.phase -ne 'phase' })

    if ($baseline.Count -ne 24 -or $current.Count -ne 24) {
        throw "Expected 24 phases per round for $file."
    }

    for ($index = 0; $index -lt $baseline.Count; $index++) {
        $before = $baseline[$index]
        $after = $current[$index]

        if ($before.phase -ne $after.phase -or $before.workers -ne $after.workers -or $before.attempts -ne $after.attempts) {
            throw "Workloads differ for row $index in $file."
        }

        foreach ($metric in $metrics) {
            $oldValue = [double]$before.$metric
            $newValue = [double]$after.$metric
            $delta = $newValue - $oldValue
            $relative = if ($oldValue -ne 0.0) { [Math]::Round(100 * $delta / $oldValue, 3) }

            [pscustomobject]@{
                phase = $before.phase
                workers = $before.workers
                attempts = $before.attempts
                metric = $metric
                round2 = $oldValue
                round3 = $newValue
                delta = [Math]::Round($delta, 6)
                percent_change = $relative
            }
        }
    }
}

$comparison | Export-Csv -NoTypeInformation -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot 'benchmark-comparison-round3.csv')