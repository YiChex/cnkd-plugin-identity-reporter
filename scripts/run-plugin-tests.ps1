# CNKD plugin unit-test runner
#
# Usage:
#   .\scripts\run-plugin-tests.ps1 -Plugin identity-reporter
#
# Why this script exists:
#   The plugin tests are standalone main() programs (not JUnit) and
#   build.gradle.kts has no `test` task -- so `gradle build` neither
#   compiles nor runs them. "Tests exist but never execute" is a silent trap.
#   This script compiles and runs them explicitly; any failure fails the run.
#
# NOTE: test sources live in src/test/java and the test classes rely on
#       package-private visibility, so src/main output must be on the classpath.
#
# ===========================================================================
# DUAL-ENGINE TESTING (important)
# ===========================================================================
#
# The plugin supports two HPS API generations, and their engine jars CANNOT
# coexist on one classpath:
#
#     libs/Server-All.jar           modern, 11756 classes
#     libs/Server-All-legacy.jar    legacy, 11145 classes
#     overlap: 8475 classes with DIFFERENT signatures
#
# Whichever jar comes first on the classpath wins, so a single-classpath run
# would silently test one engine while pretending to cover both.
#
# Therefore tests are split into two groups by PACKAGE:
#
#     cnkd.identity.legacy.*   -> compiled and run against the LEGACY jar
#     everything else          -> compiled and run against the MODERN jar
#
# A test that genuinely needs the other engine must live in that engine's
# package group. This is a deliberate constraint: it makes the engine
# dependency of each test explicit instead of accidental.
#
# ASCII-only output on purpose: Windows PowerShell 5.1 reads .ps1 as GBK
# unless a BOM is present, and multi-byte UTF-8 can decode into quote
# characters that break the parser with an unrelated error message.

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$Plugin,

    # Compile only, do not run
    [switch]$CompileOnly
)

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$pluginDir = Join-Path $root $Plugin
if (-not (Test-Path -LiteralPath $pluginDir)) {
    throw "Plugin directory not found: $pluginDir"
}

$jdkRoot = if ($env:JAVA_HOME) { $env:JAVA_HOME } else {
    $javacCommand = Get-Command javac -ErrorAction Stop
    Split-Path -Parent (Split-Path -Parent $javacCommand.Source)
}
$env:JAVA_HOME = $jdkRoot
$javac = Join-Path $jdkRoot 'bin\javac.exe'
$java = Join-Path $jdkRoot 'bin\java.exe'

$modernJar = Join-Path $root 'libs\Server-All.jar'
$legacyJar = Join-Path $root 'libs\Server-All-legacy.jar'

if (-not (Test-Path -LiteralPath $modernJar)) {
    throw "Server-All.jar not found: $modernJar"
}
$hasLegacyJar = Test-Path -LiteralPath $legacyJar
if (-not $hasLegacyJar) {
    Write-Host "WARN: legacy engine jar not found ($legacyJar)" -ForegroundColor Yellow
    Write-Host "      Tests in cnkd.identity.legacy.* will be SKIPPED." -ForegroundColor Yellow
    Write-Host "      (They need the legacy engine; the modern jar cannot substitute.)" -ForegroundColor Yellow
}

$mainClasses = Join-Path $pluginDir 'build\classes\java\main'
if (-not (Test-Path -LiteralPath $mainClasses)) {
    throw "Main classes not built. Run build-plugin.ps1 first (or gradle jar).`n  Expected: $mainClasses"
}

# Adapters live in separate source sets after the dual-target build.
$extraClassDirs = @()
foreach ($name in @('modern', 'legacy')) {
    $p = Join-Path $pluginDir "build\classes\java\$name"
    if (Test-Path -LiteralPath $p) {
        $extraClassDirs += $p
    }
}
if ($extraClassDirs.Count -gt 0) {
    Write-Host "  adapter source sets: $($extraClassDirs -join ', ')" -ForegroundColor DarkGray
}

$testSrc = Join-Path $pluginDir 'src\test\java'
$testOut = Join-Path $pluginDir 'build\classes\java\test'
New-Item -ItemType Directory -Path $testOut -Force | Out-Null

$sources = @(Get-ChildItem -LiteralPath $testSrc -Recurse -Filter '*.java')
if ($sources.Count -eq 0) {
    Write-Host "No test sources found in $testSrc" -ForegroundColor Yellow
    exit 0
}

# ---------------------------------------------------------------------------
# Split tests into legacy-engine and modern-engine groups by package.
# ---------------------------------------------------------------------------
function Get-PackageOf([string]$file) {
    $head = Get-Content -LiteralPath $file -TotalCount 20
    foreach ($line in $head) {
        if ($line -match '^\s*package\s+([\w.]+)\s*;') {
            return $Matches[1]
        }
    }
    return ''
}

$legacySources = @()
$modernSources = @()
foreach ($f in $sources) {
    $pkg = Get-PackageOf $f.FullName
    if ($pkg -like 'cnkd.identity.legacy*') {
        $legacySources += $f
    } else {
        $modernSources += $f
    }
}

Write-Host "`n=== [1/2] Compiling tests ===" -ForegroundColor Cyan
Write-Host ("  modern-engine group: {0} file(s)" -f $modernSources.Count) -ForegroundColor DarkGray
Write-Host ("  legacy-engine group: {0} file(s)" -f $legacySources.Count) -ForegroundColor DarkGray

$modernCp = (@("$modernJar", $mainClasses) + $extraClassDirs) -join ";"
$legacyCp = (@("$legacyJar", $mainClasses) + $extraClassDirs) -join ";"

if ($modernSources.Count -gt 0) {
    & $javac -encoding UTF-8 --release 11 -cp $modernCp -d $testOut ($modernSources | ForEach-Object { $_.FullName })
    if ($LASTEXITCODE -ne 0) {
        throw "Modern-group test compilation failed (exit $LASTEXITCODE)"
    }
}
if ($legacySources.Count -gt 0 -and $hasLegacyJar) {
    & $javac -encoding UTF-8 --release 11 -cp $legacyCp -d $testOut ($legacySources | ForEach-Object { $_.FullName })
    if ($LASTEXITCODE -ne 0) {
        throw "Legacy-group test compilation failed (exit $LASTEXITCODE)"
    }
}

if ($CompileOnly) {
    Write-Host "Compile OK (-CompileOnly, skipping run)" -ForegroundColor Green
    exit 0
}

# ---------------------------------------------------------------------------
# Run each test with the engine jar its group requires.
# ---------------------------------------------------------------------------
Write-Host "`n=== [2/2] Running tests ===" -ForegroundColor Cyan
$failed = @()
$ran = 0

function Invoke-TestGroup($groupSources, $engineCp, [string]$groupName) {
    $script:ran = $script:ran
    foreach ($f in $groupSources) {
        if (-not (Select-String -LiteralPath $f.FullName -Pattern 'public static void main' -Quiet)) {
            continue
        }
        $pkg = Get-PackageOf $f.FullName
        $cls = [System.IO.Path]::GetFileNameWithoutExtension($f.Name)
        $fqcn = if ($pkg) { "$pkg.$cls" } else { $cls }

        Write-Host "`n--- $fqcn  [$groupName] ---" -ForegroundColor DarkCyan
        & $java "-Dfile.encoding=UTF-8" -cp "$engineCp;$testOut" $fqcn
        $script:ran++
        if ($LASTEXITCODE -ne 0) {
            $script:failed += $fqcn
            Write-Host "  FAILED $fqcn (exit $LASTEXITCODE)" -ForegroundColor Red
        }
    }
}

Invoke-TestGroup $modernSources $modernCp 'modern'
if ($hasLegacyJar) {
    Invoke-TestGroup $legacySources $legacyCp 'legacy'
} elseif ($legacySources.Count -gt 0) {
    Write-Host "`nSkipped $($legacySources.Count) legacy test file(s): no legacy engine jar" -ForegroundColor Yellow
}

Write-Host "`n=== Summary ===" -ForegroundColor Cyan
if ($failed.Count -gt 0) {
    Write-Host "$($failed.Count) of $ran test class(es) FAILED:" -ForegroundColor Red
    foreach ($c in $failed) { Write-Host "  - $c" -ForegroundColor Red }
    exit 1
}

Write-Host "All $ran test class(es) passed" -ForegroundColor Green
exit 0
