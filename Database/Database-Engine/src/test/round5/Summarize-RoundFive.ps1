$ErrorActionPreference = 'Stop'
$raw = @(Import-Csv -LiteralPath (Join-Path $PSScriptRoot 'benchmark-warm-reads-raw.csv') | Where-Object classification -eq 'measured')
if ($raw.Count -eq 0) { throw 'No measured runs are available.' }

function Get-Quantile([double[]]$Sorted, [double]$P) {
    $index = ($Sorted.Count - 1) * $P
    $lower = [math]::Floor($index)
    $upper = [math]::Ceiling($index)
    $Sorted[$lower] + ($Sorted[$upper] - $Sorted[$lower]) * ($index - $lower)
}

$summary = foreach ($group in $raw | Group-Object workers,revision) {
    foreach ($metric in 'ops_sec','p99_ms','jvm_bytes_op','jvm_cpu_ns_op','gc_ms') {
        $values = [double[]]@($group.Group | ForEach-Object { [double]$_.$metric } | Sort-Object)
        $mean = ($values | Measure-Object -Average).Average
        $sd = if ($values.Count -gt 1) { [math]::Sqrt((($values | ForEach-Object { [math]::Pow($_ - $mean, 2) } | Measure-Object -Sum).Sum) / ($values.Count - 1)) }
        [pscustomobject]@{
            workers = $group.Group[0].workers
            revision = $group.Group[0].revision
            metric = $metric
            runs = $values.Count
            median = [math]::Round((Get-Quantile $values 0.50), 4)
            mean = [math]::Round($mean, 4)
            min = $values[0]
            max = $values[-1]
            sample_sd = $(if ($null -ne $sd) { [math]::Round($sd, 4) })
            iqr = [math]::Round((Get-Quantile $values 0.75) - (Get-Quantile $values 0.25), 4)
            cv_percent = $(if ($null -ne $sd -and $mean -gt 0) { [math]::Round(100 * $sd / $mean, 4) })
        }
    }
}
$summary | Export-Csv -LiteralPath (Join-Path $PSScriptRoot 'benchmark-warm-reads-summary.csv') -NoTypeInformation

$pairs = foreach ($group in $raw | Group-Object workers,run) {
    $r3 = $group.Group | Where-Object revision -eq R3
    $r4 = $group.Group | Where-Object revision -eq R4
    if (!$r3 -or !$r4) { continue }
    foreach ($metric in 'ops_sec','p99_ms','jvm_bytes_op','jvm_cpu_ns_op','gc_ms') {
        $old = [double]$r3.$metric
        $new = [double]$r4.$metric
        [pscustomobject]@{workers=$r3.workers; run=$r3.run; metric=$metric; r3=$old; r4=$new; delta=[math]::Round($new-$old,4); percent=$(if ($old -ne 0) {[math]::Round(100*($new-$old)/$old,4)})}
    }
}
$pairs | Export-Csv -LiteralPath (Join-Path $PSScriptRoot 'benchmark-round3-round4-comparison.csv') -NoTypeInformation
$summary | Format-Table -AutoSize
