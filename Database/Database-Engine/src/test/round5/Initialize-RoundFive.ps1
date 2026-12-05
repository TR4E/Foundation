param(
    [switch]$Cleanup
)

$ErrorActionPreference = 'Stop'
$stateFile = Join-Path $PSScriptRoot 'run-state.json'
$temp = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).Path.TrimEnd([IO.Path]::DirectorySeparatorChar)

if ($Cleanup) {
    $state = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
    $expected = Join-Path $temp "foundation-round5-$($state.campaign)"
    if ($state.campaign -notmatch '^[a-f0-9]{12}$' -or $state.scratch -ne $expected) { throw 'Unexpected campaign scratch path.' }
    if (Test-Path -LiteralPath $expected) {
        $actual = (Resolve-Path -LiteralPath $expected).Path
        if ($actual -ne $expected -or (Split-Path $actual -Parent) -ne $temp) { throw 'Scratch path verification failed.' }
        Remove-Item -LiteralPath $actual -Recurse
    }
    return
}

if (Test-Path -LiteralPath $stateFile) { throw 'Use a fresh evidence directory to preserve prior results.' }
$initialStatus = @(git status --porcelain=v1)
if ($LASTEXITCODE) { throw 'Could not read the repository state.' }

$head = git rev-parse HEAD
$r3 = '92fd3c8ef2c410570f6cc5dab98c8108364141c8'
$r4 = 'e717c6655f330a7ffee816ae45ed7398e8c292fb'
$sourceChanges = @(git diff --name-only $r4 $head -- Database | Where-Object { $_ -match '/src/main/|(^|/)pom\.xml$' })
if ((git diff --name-only $r4 $head -- pom.xml lombok.config) -or $sourceChanges) { throw 'The current revision must match the R4 production sources and build inputs for the overlay comparison.' }

$campaign = [Guid]::NewGuid().ToString('N').Substring(0,12)
$scratch = Join-Path $temp "foundation-round5-$campaign"
[pscustomobject]@{ campaign = $campaign; scratch = $scratch; started = [DateTimeOffset]::UtcNow.ToString('o'); head = $head; initialStatus = $initialStatus; roundThree = $r3; roundFour = $r4 } | ConvertTo-Json | Set-Content -LiteralPath $stateFile
New-Item -ItemType Directory -Path $scratch | Out-Null

$trees = [ordered]@{ HEAD = $head; '92fd3c8' = $r3 }
foreach ($name in $trees.Keys) {
    $archive = Join-Path $scratch "$name.zip"
    git archive --format=zip "--output=$archive" $trees[$name] Database pom.xml lombok.config
    if ($LASTEXITCODE) { throw "Git archive failed: $name" }
    Expand-Archive -LiteralPath $archive -DestinationPath (Join-Path $scratch $name)
    Remove-Item -LiteralPath $archive
}
