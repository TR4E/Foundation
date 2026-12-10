param(
    [string]$JavaHome = $env:JAVA_HOME,
    [int]$PostgresPort = 0,
    [int]$RedisPort = 0,
    [ValidateSet('tests-only', 'benchmarks', 'round1', 'round2', 'round3', 'round4', 'round5', 'round6', 'round7', 'comprehensive', 'extreme', 'ultimate', 'numerical', 'unified', 'everything')]
    [string]$Profile = 'tests-only',
    [switch]$Benchmarks,
    [switch]$Everything,
    [switch]$Offline,
    [string]$Output,
    [string[]]$CampaignOptions = @()
)

$ErrorActionPreference = 'Stop'
if ($Everything -and $Benchmarks) { throw 'Choose Everything or Benchmarks.' }
if ($Everything) { $Profile = 'everything' }
if ($Benchmarks) {
    $Profile = 'benchmarks'
}
$launcher = Join-Path $PSScriptRoot 'Database-Engine/src/test/py/windows.py'
$arguments = @($launcher, '--profile', $Profile, '--postgres-port', $PostgresPort, '--redis-port', $RedisPort)
if ($JavaHome) {
    $arguments += @('--java-home', $JavaHome)
}
if ($Output) {
    $arguments += @('--output', $Output)
}
if ($Offline) {
    $arguments += '--offline'
}
$arguments += $CampaignOptions
& python -B @arguments
exit $LASTEXITCODE
