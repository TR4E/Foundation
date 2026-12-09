param(
    [string]$JavaHome = $env:JAVA_HOME,
    [int]$PostgresPort = 25432,
    [int]$RedisPort = 26379,
    [switch]$Benchmarks,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$runner = Join-Path $PSScriptRoot '../../../run-database-docker.ps1'
& $runner -JavaHome $JavaHome -PostgresPort $PostgresPort -RedisPort $RedisPort -Benchmarks:$Benchmarks -Offline:$Offline -CampaignOptions @('--integration-only')
exit $LASTEXITCODE
