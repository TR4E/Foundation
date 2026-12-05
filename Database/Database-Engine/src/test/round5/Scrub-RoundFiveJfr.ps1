param(
    [Parameter(Mandatory)][string]$JavaHome
)

$ErrorActionPreference = 'Stop'
$jfr = Join-Path $JavaHome 'bin/jfr.exe'
$profileDirectory = Join-Path $PSScriptRoot 'profiling'
$events = 'jdk.InitialEnvironmentVariable,jdk.InitialSystemProperty,jdk.JVMInformation'
foreach ($recording in Get-ChildItem -LiteralPath $profileDirectory -Filter 'warm-*.jfr') {
    $scrubbed = Join-Path $profileDirectory ($recording.BaseName + '.scrubbed.jfr')
    try {
        & $jfr scrub --exclude-events $events $recording.FullName $scrubbed
        if ($LASTEXITCODE -ne 0) { throw "Could not scrub $($recording.Name)" }
        $summary = @(& $jfr summary $scrubbed)
        if ($LASTEXITCODE -ne 0 -or ($summary | Where-Object { $_ -match '^\s+jdk\.(InitialEnvironmentVariable|InitialSystemProperty|JVMInformation)\s+[1-9]' })) {
            throw "Sensitive startup events remain in $($recording.Name)"
        }
        $encoded = [Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($scrubbed))
        if ($encoded.Contains('FOUNDATION_TEST_POSTGRES_PASSWORD') -or $encoded.Contains('FOUNDATION_TEST_REDIS_PASSWORD')) {
            throw "Unexpected credential variable marker in $($recording.Name)"
        }
        [IO.File]::Copy($scrubbed, $recording.FullName, $true)
    } finally {
        if (Test-Path -LiteralPath $scrubbed) { Remove-Item -LiteralPath $scrubbed }
    }
}
