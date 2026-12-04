param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string[]]$JavaOptions = @(),
    [switch]$Benchmark,
    [switch]$MutationBenchmark
)

$ErrorActionPreference = 'Stop'
$modules = 'API', 'Concurrency', 'Engine', 'Local', 'Postgres', 'Redis'
$database = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$separator = [IO.Path]::PathSeparator
$entries = foreach ($module in $modules) {
    $reports = Join-Path $database "Database-$module/target/surefire-reports"
    $report = Get-ChildItem -LiteralPath $reports -Filter 'TEST-me.trae.foundation.database.*.xml' |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if (!$report) {
        throw "Run the Database Maven test reactor first to generate the $module test classpath."
    }

    [xml]$suite = Get-Content -Raw -LiteralPath $report.FullName
    $testClassPath = ($suite.testsuite.properties.property | Where-Object name -eq 'surefire.test.class.path').value
    $testClassPath -split [regex]::Escape($separator) | Where-Object { $_ }
}

$engineJar = $entries | Where-Object { (Split-Path $_ -Leaf) -like 'junit-platform-engine-*.jar' } | Select-Object -First 1
$launcher = $engineJar.Replace('junit-platform-engine', 'junit-platform-launcher')
if (!(Test-Path -LiteralPath $launcher -PathType Leaf)) {
    throw "The JUnit Platform launcher used by Surefire was not found at $launcher."
}

$classPath = ($entries + $launcher | Select-Object -Unique) -join $separator
$javac = if ($JavaHome) { Join-Path $JavaHome 'bin/javac' } else { 'javac' }
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java' } else { 'java' }
$sourceFiles = (Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'integration') -Filter '*.java' -File).FullName
$output = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot ('engine-it-' + [guid]::NewGuid())))
if ([IO.Path]::GetDirectoryName($output) -ne $PSScriptRoot) {
    throw "Unexpected integration output path $output."
}

try {
    [IO.Directory]::CreateDirectory($output) | Out-Null
    & $javac --release 25 -cp $classPath -processorpath $classPath -processor 'lombok.launch.AnnotationProcessorHider$AnnotationProcessor' -d $output @sourceFiles
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }

    $mainClass = if ($Benchmark) { 'RunDatabaseBenchmark' } elseif ($MutationBenchmark) { 'RunMutationBenchmark' } else { 'RunEngineIntegration' }
    & $java @JavaOptions -cp ($output + $separator + $classPath) "me.trae.foundation.database.engine.integration.$mainClass"
    exit $LASTEXITCODE
} finally {
    Remove-Item -LiteralPath $output -Recurse -ErrorAction SilentlyContinue
}