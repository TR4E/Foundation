param(
    [Parameter(Mandatory)][ValidateSet('Compare','Retention')][string]$Phase,
    [Parameter(Mandatory)][string]$JavaHome
)

$ErrorActionPreference = 'Stop'
$state = Get-Content -Raw (Join-Path $PSScriptRoot 'run-state.json') | ConvertFrom-Json
$scratch = [string]$state.scratch
$deadline = [DateTimeOffset]::Parse($state.started).AddMinutes(45)
$env:JAVA_HOME = $JavaHome
$java = Join-Path $JavaHome 'bin/java.exe'
$javac = Join-Path $JavaHome 'bin/javac.exe'
$pg = "foundation-r5-$($state.campaign)-pg"
$redis = "foundation-r5-$($state.campaign)-redis"
$env:FOUNDATION_TEST_POSTGRES_PORT = '25432'
$env:FOUNDATION_TEST_REDIS_PORT = '26379'
$env:FOUNDATION_TEST_POSTGRES_USER = 'foundation_test'
$env:FOUNDATION_TEST_POSTGRES_PASSWORD = [guid]::NewGuid().ToString('N')
$env:POSTGRES_PASSWORD = $env:FOUNDATION_TEST_POSTGRES_PASSWORD
$env:FOUNDATION_TEST_POSTGRES_DATABASE = 'postgres'
$env:FOUNDATION_TEST_REDIS_USERNAME = $null
$env:FOUNDATION_TEST_REDIS_PASSWORD = $null

$entries = foreach ($module in 'API','Local','Redis','Postgres','Concurrency','Engine') {
    $report = Get-ChildItem -LiteralPath (Join-Path $scratch "HEAD/Database/Database-$module/target/surefire-reports") -Filter 'TEST-*.xml' | Select-Object -First 1
    [xml]$xml = Get-Content -Raw -LiteralPath $report.FullName
    ($xml.testsuite.properties.property | Where-Object name -eq 'surefire.test.class.path').value.Split([IO.Path]::PathSeparator)
}
$classpath = ($entries | Select-Object -Unique) -join [IO.Path]::PathSeparator
$harness = Join-Path $scratch 'round-five-classes'
$historical = Join-Path $scratch 'round-three-overlay'
$testSource = Join-Path $scratch 'HEAD/Database/Database-Engine/src/test/integration'
$roundThreeSource = Join-Path $scratch '92fd3c8/Database/Database-Engine/src/main'
$quote = { param([string]$Value) '"' + $Value + '"' }

function Monitor-Host {
    $os = Get-CimInstance Win32_OperatingSystem
    [pscustomobject]@{ cpu = (Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average; freeGiB = [math]::Round($os.FreePhysicalMemory / 1MB, 2) }
}

function Invoke-Bounded([string]$Executable, [string[]]$Arguments, [string]$Label, [int]$Seconds, [switch]$Sample) {
    $stdout = Join-Path $scratch "$Label.out"
    $stderr = Join-Path $scratch "$Label.err"
    $stop = [DateTimeOffset]::UtcNow.AddSeconds($Seconds)
    $process = Start-Process -FilePath $Executable -ArgumentList $Arguments -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru -WindowStyle Hidden
    $null = $process.Handle
    try {
        try { $process.PriorityClass = 'BelowNormal' } catch {}
        while (!$process.WaitForExit(1200)) {
            if ([DateTimeOffset]::UtcNow -ge $stop -or [DateTimeOffset]::UtcNow -ge $deadline) { throw "Deadline exceeded: $Label" }
            if (!$Sample) { continue }
            $hostSample = Monitor-Host
            if ($hostSample.freeGiB -lt 8) { throw "Available host memory fell below 8 GiB: $Label" }
            $stats = @(docker stats --no-stream --format '{{.Name}};{{.CPUPerc}};{{.MemPerc}};{{.MemUsage}}' $pg $redis)
            if ($LASTEXITCODE -ne 0 -or $stats.Count -ne 2) { throw "Container monitor failed: $Label" }
            foreach ($containerSample in $stats) {
                $parts = $containerSample.Split(';')
                [pscustomobject]@{ timestamp = [DateTimeOffset]::UtcNow.ToString('o'); phase = $Label; host_cpu_percent = $hostSample.cpu; free_host_gib = $hostSample.freeGiB; container = $parts[0]; container_cpu = $parts[1]; container_mem_percent = $parts[2]; container_memory = $parts[3]; workload_pid = $process.Id; working_set_mib = [math]::Round($process.WorkingSet64 / 1MB, 2) } | Export-Csv -LiteralPath (Join-Path $PSScriptRoot 'resource-usage.csv') -Append -NoTypeInformation
                if ([double]$parts[2].TrimEnd('%') -ge 40) { throw "Container memory safeguard: $containerSample" }
            }
            $process.Refresh()
        }
    } finally {
        if (!$process.HasExited) { taskkill.exe /PID $process.Id /T /F | Out-Null }
    }
    $process.WaitForExit()
    $errorText = [IO.File]::ReadAllText($stderr).Replace($env:FOUNDATION_TEST_POSTGRES_PASSWORD, '[redacted]')
    if ($errorText) { $errorText | Set-Content -Encoding UTF8 (Join-Path $PSScriptRoot "$Label-stderr.txt") }
    [pscustomobject]@{ code = $process.ExitCode; stdout = $stdout }
}

function Compile-Source([string]$Destination, [string[]]$Files, [string]$Label) {
    New-Item -ItemType Directory -Force -Path $Destination | Out-Null
    $quoted = @($Files | ForEach-Object { & $quote $_ })
    $arguments = @('-J-Xmx512m','--release','25','-cp',(& $quote $classpath),'-processorpath',(& $quote $classpath),'-processor','lombok.launch.AnnotationProcessorHider$AnnotationProcessor','-d',(& $quote $Destination)) + $quoted
    $result = Invoke-Bounded $javac $arguments $Label 90
    if ($result.code -ne 0) { throw "Compilation failed: $Label (exit $($result.code))" }
}

function Wait-Cooldown {
    Start-Sleep -Seconds 2
    for ($sample = 0; $sample -lt 12; $sample++) {
        $hostSample = Monitor-Host
        if ($hostSample.freeGiB -lt 8) { throw 'Host memory safeguard during cooldown.' }
        if ($hostSample.cpu -le 85) { return }
        Start-Sleep -Seconds 5
    }
    throw 'Host CPU remained above 85% during the cooldown.'
}

$files = @('EngineIntegrationEnvironment.java','BenchmarkMeasurements.java','BenchmarkPhase.java','RunDatabaseBenchmark.java' | ForEach-Object { Join-Path $testSource $_ })
$files += Join-Path $PSScriptRoot 'RoundFiveWarmReads.java'
if ($Phase -eq 'Retention') { $files += Join-Path $PSScriptRoot 'RoundFiveRetention.java' }
Compile-Source $harness $files "$Phase-compile"
if ($Phase -eq 'Compare') {
    $changed = @(Get-ChildItem -Recurse -LiteralPath $roundThreeSource -Filter '*.java' | Where-Object { $_.Name -in 'IndexRegistry.java','PropertyRegistry.java' } | ForEach-Object FullName)
    if ($changed.Count -ne 2) { throw 'Missing R3 production overlays.' }
    Compile-Source $historical $changed 'round-three-compile'
}

$pgStarted = $false
$redisStarted = $false
try {
    docker run --rm --pull never -d --name $pg -p "127.0.0.1:$($env:FOUNDATION_TEST_POSTGRES_PORT):5432" -e 'POSTGRES_USER=foundation_test' -e 'POSTGRES_PASSWORD' postgres:17-alpine | Out-Null
    if ($LASTEXITCODE) { throw 'Disposable PostgreSQL failed to start.' }
    $env:POSTGRES_PASSWORD = $null
    $pgStarted = $true
    docker run --rm --pull never -d --name $redis -p "127.0.0.1:$($env:FOUNDATION_TEST_REDIS_PORT):6379" redis:7-alpine redis-server --appendonly yes --appendfsync everysec | Out-Null
    if ($LASTEXITCODE) { throw 'Disposable Redis failed to start.' }
    $redisStarted = $true
    $ready = [DateTimeOffset]::UtcNow.AddSeconds(45)
    do {
        docker exec $pg pg_isready -q -h 127.0.0.1 -U foundation_test -d postgres
        if (!$LASTEXITCODE) { break }
        Start-Sleep -Milliseconds 300
    } while ([DateTimeOffset]::UtcNow -lt $ready)
    if ($LASTEXITCODE) { throw 'PostgreSQL readiness deadline exceeded.' }
    docker exec $redis redis-cli ping
    if ($LASTEXITCODE) { throw 'Redis readiness check failed.' }
    @(
        "UTC: $([DateTimeOffset]::UtcNow.ToString('o'))"
        "HEAD: $($state.head)"
        "JDK: $((Get-Item $java).VersionInfo.ProductVersion)"
        "Docker CPUs, memory bytes, engine: $(docker info --format '{{.NCPU}} {{.MemTotal}} {{.ServerVersion}}')"
        (docker exec $pg postgres --version)
        (docker exec $redis redis-server --version)
        'Redis: appendonly yes, appendfsync everysec'
        'JVM: -Xms256m -Xmx1g -XX:+UseG1GC'
    ) | Set-Content -Encoding UTF8 (Join-Path $PSScriptRoot "$Phase-environment.txt")

    $flags = @('-Xms256m','-Xmx1g','-XX:+UseG1GC')
    if ($Phase -eq 'Retention') {
        Wait-Cooldown
        $cp = & $quote "$harness;$classpath"
        $result = Invoke-Bounded $java ($flags + @('-cp',$cp,'me.trae.foundation.database.engine.integration.RoundFiveRetention',(& $quote $PSScriptRoot))) 'retention' 620 -Sample
        Get-Content $result.stdout
        if ($result.code -ne 0) { throw 'Retention workload failed.' }
        return
    }
    $profiles = Join-Path $PSScriptRoot 'profiling'
    New-Item -ItemType Directory -Force -Path $profiles | Out-Null
    $raw = Join-Path $PSScriptRoot 'benchmark-warm-reads-raw.csv'
    if (Test-Path -LiteralPath $raw) { throw 'Round-five benchmark raw evidence already exists.' }
    $order = 0
    foreach ($workers in 1,1000) {
        foreach ($run in 1..5) {
            foreach ($revision in 'R3','R4') {
                Wait-Cooldown
                $order++
                $label = "warm-$workers-$run-$revision"
                $profile = Join-Path $profiles "$label.jfr"
                $revisionClassPath = if ($revision -eq 'R3') { "$historical;$harness;$classpath" } else { "$harness;$classpath" }
                $hash = if ($revision -eq 'R3') { '92fd3c8ef2c410570f6cc5dab98c8108364141c8' } else { 'e717c6655f330a7ffee816ae45ed7398e8c292fb' }
                $result = Invoke-Bounded $java ($flags + @('-cp',(& $quote $revisionClassPath),'me.trae.foundation.database.engine.integration.RoundFiveWarmReads',"$workers",(& $quote $profile))) $label 75 -Sample
                $lines = @(Get-Content -LiteralPath $result.stdout | Where-Object { $_ -match '^(classification|warm-up|measured),' })
                if ($lines.Count -ge 2) {
                    $lines | ConvertFrom-Csv | Select-Object @{n='order';e={$order}},@{n='revision';e={$revision}},@{n='commit';e={$hash}},@{n='workers';e={$workers}},@{n='run';e={$run}},*,@{n='jfr';e={if ($_.classification -eq 'measured') {"profiling/$label.jfr"}}},@{n='observation';e={if ($_.cap_reached -eq 'true') {'Operation cap reached'} else {'Time bound plus in-flight drain'}}} | Export-Csv -LiteralPath $raw -NoTypeInformation -Append
                }
                Get-Content $result.stdout | Where-Object { $_ -match '^measured,' } | ForEach-Object { "$label $_" }
                if ($result.code -ne 0 -or $lines.Count -ne 3) { throw "Benchmark failed: $label" }
            }
        }
    }
} finally {
    if ($redisStarted) { docker stop --time 5 $redis | Out-Null }
    if ($pgStarted) { docker stop --time 5 $pg | Out-Null }
}
