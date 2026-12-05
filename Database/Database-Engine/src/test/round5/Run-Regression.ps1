param(
    [Parameter(Mandatory)][ValidateSet('Baseline','Final')][string]$Phase,
    [Parameter(Mandatory)][string]$JavaHome
)

$ErrorActionPreference = 'Stop'
$state = Get-Content -Raw (Join-Path $PSScriptRoot 'run-state.json') | ConvertFrom-Json
$deadline = [DateTimeOffset]::Parse($state.started).AddMinutes(45)
$env:JAVA_HOME = $JavaHome
$env:MAVEN_OPTS = '-Xmx512m -XX:+UseG1GC'
$env:JDK_JAVA_OPTIONS = '-Xmx1g -XX:+UseG1GC'
$database = Join-Path $state.scratch 'HEAD/Database'
$test = Join-Path $database 'Database-Engine/src/test'
$label = $Phase.ToLowerInvariant()
$runner = Join-Path $test "run-round-five-$label.ps1"
$stdout = Join-Path $state.scratch "$label.out"
$stderr = Join-Path $state.scratch "$label.err"
$suffix = "round5-$($state.campaign)-$label"
$dockerRunner = Get-Content -LiteralPath (Join-Path $test 'run-database-docker.ps1') -Raw
$original = '$suffix = [guid]::NewGuid().ToString(''N'')'
if (!$dockerRunner.Contains($original)) { throw 'Could not scope disposable container names.' }
$dockerRunner.Replace($original, ('$suffix = ''{0}''' -f $suffix)) | Set-Content -LiteralPath $runner

if ($Phase -eq 'Final') {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'RoundFiveIntegrityTest.java') -Destination (Join-Path $test 'integration')
}
$process = Start-Process powershell.exe -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-File',('"' + $runner + '"'),'-Offline') -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru -WindowStyle Hidden
$null = $process.Handle
try {
    try { $process.PriorityClass = 'BelowNormal' } catch {}
    $stop = [DateTimeOffset]::UtcNow.AddMinutes(6)
    while (!$process.WaitForExit(4000)) {
        $os = Get-CimInstance Win32_OperatingSystem
        $cpu = (Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average
        if ([DateTimeOffset]::UtcNow -ge $stop -or [DateTimeOffset]::UtcNow -ge $deadline -or $os.FreePhysicalMemory -lt 8GB/1KB) { throw 'Regression deadline or host memory cutoff.' }
        [pscustomobject]@{ timestamp = [DateTimeOffset]::UtcNow.ToString('o'); host_cpu = $cpu; free_gib = [math]::Round($os.FreePhysicalMemory/1MB,2); root_pid = $process.Id } | Export-Csv -LiteralPath (Join-Path $PSScriptRoot "$label-host.csv") -Append -NoTypeInformation
    }
} finally {
    if (!$process.HasExited) { taskkill.exe /PID $process.Id /T /F | Out-Null }
    foreach ($name in "foundation-test-pg-$suffix","foundation-test-redis-$suffix") {
        if (docker ps -aq --filter "name=^/$name$") { docker stop --time 5 $name | Out-Null }
    }
}
$process.WaitForExit()

$suites = foreach ($module in 'API','Local','Redis','Postgres','Concurrency','Engine') {
    foreach ($report in Get-ChildItem -LiteralPath (Join-Path $database "Database-$module/target/surefire-reports") -Filter 'TEST-*.xml') {
        [xml]$xml = Get-Content -Raw -LiteralPath $report.FullName
        $suite = $xml.testsuite
        [pscustomobject]@{ module = $module; suite = $suite.name; cases = $suite.tests; failures = $suite.failures; errors = $suite.errors; skipped = $suite.skipped }
    }
}
$suites | Export-Csv -LiteralPath (Join-Path $PSScriptRoot "$label-surefire.csv") -NoTypeInformation
$end = Get-Content -LiteralPath $stdout | Select-String -Pattern 'Test run finished|\[\s*\d+\s+tests|Maven exit'
$end.Line | Set-Content -LiteralPath (Join-Path $PSScriptRoot "$label-integration.txt")
$end.Line
if ($process.ExitCode -ne 0) {
    Get-Content -LiteralPath $stdout | Select-String -Pattern 'Tests run:|Failures \(|\[\s*\d+\s+tests|Caused by:|AssertionFailedError|\bBUILD FAILURE\b'
    throw "Regression exited $($process.ExitCode). Review test-owned scratch logs before cleanup."
}
