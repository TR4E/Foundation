param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string[]]$JavaOptions = @(),
    [switch]$Benchmark,
    [switch]$MutationBenchmark,
    [ValidateSet('existing', 'added')]
    [string]$RoundOneTwoSuite
)

$ErrorActionPreference = 'Stop'
if ($RoundOneTwoSuite -and ($Benchmark -or $MutationBenchmark)) {
    throw 'Choose the reconstructed test suite or a benchmark mode.'
}
if ($Benchmark -and $MutationBenchmark) {
    throw 'Choose one benchmark mode.'
}
$entry = if ($Benchmark) { 'reads' } elseif ($MutationBenchmark) { 'mutations' } elseif ($RoundOneTwoSuite) { 'reconstruction-' + $RoundOneTwoSuite } else { 'integration' }
$arguments = @((Join-Path $PSScriptRoot 'py/launch.py'), '--entry', $entry)
if ($JavaHome) {
    $arguments += @('--java-home', $JavaHome)
}
foreach ($option in $JavaOptions) {
    $arguments += "--java-option=$option"
}
& python -B @arguments
exit $LASTEXITCODE
