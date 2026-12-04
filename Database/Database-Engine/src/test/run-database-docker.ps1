param(
    [string]$JavaHome = $env:JAVA_HOME,
    [int]$PostgresPort = 25432,
    [int]$RedisPort = 26379,
    [switch]$Benchmarks,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
if (!$JavaHome) {
    throw 'Set JAVA_HOME to JDK 25 or pass -JavaHome.'
}

$env:JAVA_HOME = $JavaHome
$database = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$suffix = [guid]::NewGuid().ToString('N')
$postgres = "foundation-test-pg-$suffix"
$redis = "foundation-test-redis-$suffix"
$env:FOUNDATION_TEST_POSTGRES_CONTAINER = $postgres
$env:FOUNDATION_TEST_REDIS_CONTAINER = $redis
$env:FOUNDATION_TEST_POSTGRES_PORT = [string]$PostgresPort
$env:FOUNDATION_TEST_REDIS_PORT = [string]$RedisPort
$env:FOUNDATION_TEST_POSTGRES_USER = 'foundation_test'
$env:FOUNDATION_TEST_POSTGRES_PASSWORD = [guid]::NewGuid().ToString('N')
$env:FOUNDATION_TEST_POSTGRES_DATABASE = 'postgres'
$env:FOUNDATION_TEST_REDIS_USERNAME = $null
$env:FOUNDATION_TEST_REDIS_PASSWORD = $null

$postgresStarted = $false
$redisStarted = $false

try {
    docker run --rm --pull never -d --name $postgres -p "127.0.0.1:${PostgresPort}:5432" -e 'POSTGRES_USER=foundation_test' -e "POSTGRES_PASSWORD=$env:FOUNDATION_TEST_POSTGRES_PASSWORD" postgres:17-alpine | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw 'Could not start the disposable PostgreSQL container.'
    }
    $postgresStarted = $true

    docker run --rm --pull never -d --name $redis -p "127.0.0.1:${RedisPort}:6379" redis:7-alpine redis-server --appendonly yes --appendfsync everysec | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw 'Could not start the disposable Redis container.'
    }
    $redisStarted = $true

    $deadline = [DateTime]::UtcNow.AddSeconds(45)
    do {
        docker exec $postgres pg_isready -q -h 127.0.0.1 -U foundation_test -d postgres
        if ($LASTEXITCODE -eq 0) {
            break
        }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    if ($LASTEXITCODE -ne 0) {
        throw 'PostgreSQL did not become ready.'
    }

    docker exec $redis redis-cli ping
    if ($LASTEXITCODE -ne 0) {
        throw 'Redis did not become ready.'
    }

    $pom = Join-Path $database 'pom.xml'
    if ($Offline) {
        mvn -o -f $pom -fae test
    } else {
        mvn -f $pom -fae test
    }
    $reactorExit = $LASTEXITCODE

    $runner = Join-Path $PSScriptRoot 'run-engine-integration.ps1'
    & $runner
    $integrationExit = $LASTEXITCODE
    $benchmarkExit = 0

    if ($Benchmarks) {
        $javaOptions = @('-Xms256m', '-Xmx1g', '-XX:+UseG1GC')
        & $runner -Benchmark -JavaOptions $javaOptions | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot 'benchmark-results.csv')
        $benchmarkExit = $LASTEXITCODE

        & $runner -MutationBenchmark -JavaOptions $javaOptions | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot 'benchmark-mutations.csv')
        if ($LASTEXITCODE -ne 0) {
            $benchmarkExit = $LASTEXITCODE
        }
    }

    Write-Host "Maven exit $reactorExit, Engine integration exit $integrationExit, benchmark exit $benchmarkExit."

    if ($reactorExit -ne 0 -or $integrationExit -ne 0 -or $benchmarkExit -ne 0) {
        exit 1
    }
} finally {
    if ($redisStarted) {
        docker stop $redis | Out-Null
    }
    if ($postgresStarted) {
        docker stop $postgres | Out-Null
    }
}