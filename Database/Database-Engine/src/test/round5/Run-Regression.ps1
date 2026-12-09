param(
    [Parameter(Mandatory)][ValidateSet('Baseline','Final')][string]$Phase,
    [Parameter(Mandatory)][string]$JavaHome
)

$ErrorActionPreference = 'Stop'
$stateFile = Join-Path $PSScriptRoot 'run-state.json'
if (!(Test-Path -LiteralPath $stateFile)) { throw 'Initialize a fresh Round Five evidence directory from the compatible archived revision first.' }
$state = Get-Content -Raw -LiteralPath $stateFile | ConvertFrom-Json
$expectedScratch = Join-Path ([IO.Path]::GetTempPath()) "foundation-round5-$($state.campaign)"
if ($state.campaign -notmatch '^[a-f0-9]{12}$' -or (Resolve-Path -LiteralPath $state.scratch).Path -ne $expectedScratch) { throw 'Unexpected Round Five scratch directory.' }
$deadline = [DateTimeOffset]::Parse($state.started).AddMinutes(45)
if ([DateTimeOffset]::UtcNow -ge $deadline) { throw 'Round Five evidence directory has expired. Initialize a fresh one.' }
$javac = Join-Path $JavaHome 'bin/javac.exe'
if ((& $javac -version) -notmatch '^javac 25(?:\.|\s|$)' -or $LASTEXITCODE -ne 0) { throw 'Pass a JDK 25 installation.' }
$env:JAVA_HOME = $JavaHome
$env:MAVEN_OPTS = '-Xmx512m -XX:+UseG1GC'
$env:JAVA_TOOL_OPTIONS = '-Xmx512m'
$env:JDK_JAVA_OPTIONS = '-Xmx192m -XX:+UseG1GC'
$database = Join-Path $state.scratch 'HEAD/Database'
$test = Join-Path $database 'Database-Engine/src/test'
$label = $Phase.ToLowerInvariant()
$runner = Join-Path $test "run-round-five-$label.ps1"
$stdout = Join-Path $state.scratch "$label.out"
$stderr = Join-Path $state.scratch "$label.err"
$suffix = "round5-$($state.campaign)-$label"
$ownership = "foundation.database.round5=$suffix"
$dockerRunner = Get-Content -LiteralPath (Join-Path $test 'run-database-docker.ps1') -Raw
$original = '$suffix = [guid]::NewGuid().ToString(''N'')'
if (!$dockerRunner.Contains($original)) { throw 'Could not scope disposable container names.' }
$dockerRun = [regex]'(?m)^(\s*)docker run --rm --pull never -d --name '
if ($dockerRun.Matches($dockerRunner).Count -ne 2) { throw 'Could not cap both archived Docker backends.' }
$dockerRunner = $dockerRunner.Replace($original, ('$suffix = ''{0}''' -f $suffix))
$dockerRun.Replace($dockerRunner, ('$1docker run --rm --pull never -d --cpus 1 --memory 256m --memory-swap 256m --pids-limit 256 --label "{0}" --name ' -f $ownership)) | Set-Content -LiteralPath $runner

if ($Phase -eq 'Final') {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'RoundFiveIntegrityTest.java') -Destination (Join-Path $test 'integration')
}
$process = Start-Process powershell.exe -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-File',('"' + $runner + '"'),'-Offline') -WorkingDirectory $database -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru -WindowStyle Hidden
$null = $process.Handle
try {
    try { $process.PriorityClass = 'BelowNormal' } catch {}
    $stop = [DateTimeOffset]::UtcNow.AddMinutes(6)
    $busySince = $null
    while (!$process.WaitForExit(4000)) {
        $os = Get-CimInstance Win32_OperatingSystem
        $cpu = (Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average
        if ([DateTimeOffset]::UtcNow -ge $stop -or [DateTimeOffset]::UtcNow -ge $deadline -or $os.FreePhysicalMemory -lt 8GB/1KB) { throw 'Regression deadline or host memory cutoff.' }
        if ($cpu -ge 85) {
            if ($null -eq $busySince) { $busySince = [DateTimeOffset]::UtcNow }
            if ([DateTimeOffset]::UtcNow - $busySince -ge [TimeSpan]::FromSeconds(15)) { throw 'Sustained host CPU threshold reached.' }
        } else {
            $busySince = $null
        }
        [pscustomobject]@{ timestamp = [DateTimeOffset]::UtcNow.ToString('o'); host_cpu = $cpu; free_gib = [math]::Round($os.FreePhysicalMemory/1MB,2); root_pid = $process.Id } | Export-Csv -LiteralPath (Join-Path $PSScriptRoot "$label-host.csv") -Append -NoTypeInformation
    }
} finally {
    if (!$process.HasExited) { taskkill.exe /PID $process.Id /T /F | Out-Null }
    $owned = @(docker ps -aq --filter "label=$ownership")
    if ($LASTEXITCODE -ne 0) { throw 'Could not audit archived backend cleanup.' }
    if ($owned.Count) { docker rm -fv -- @owned | Out-Null }
    if ($LASTEXITCODE -ne 0) { throw 'Could not remove all archived backends.' }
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
$expectedIntegration = if ($Phase -eq 'Baseline') { 44 } else { 48 }
$log = Get-Content -Raw -LiteralPath $stdout
foreach ($evidence in @("$expectedIntegration tests found", "$expectedIntegration tests successful", '0 tests failed', '0 tests skipped', '0 tests aborted')) {
    if ([regex]::Matches($log, ('\[\s*' + [regex]::Escape($evidence) + '\s*\]')).Count -ne 1) { throw "Missing or inconsistent archived JUnit evidence: $evidence" }
}
if (($suites | Measure-Object cases -Sum).Sum -ne 42 -or @($suites | Where-Object { [int]$_.failures + [int]$_.errors + [int]$_.skipped -ne 0 }).Count) {
    throw 'The archived Maven reports do not contain 42 passing cases.'
}
