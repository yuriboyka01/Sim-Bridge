$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
$TestOutDir = "$Root\build\test_classes"
if (Test-Path $TestOutDir) { Remove-Item -Recurse -Force $TestOutDir }
New-Item -ItemType Directory -Force -Path $TestOutDir | Out-Null

$CoreFiles = Get-ChildItem -Recurse -Path "$Root\src\com\nisanth\simbridge\core" -Filter "*.java" | ForEach-Object { $_.FullName }
$TestFiles = @("$Root\tests\BridgeTests.java") | Where-Object { Test-Path $_ }
$AllSources = @($CoreFiles) + @($TestFiles)

if (-not $CoreFiles.Count -or -not $TestFiles.Count) {
    Write-Error "Missing core or test Java source files."
    exit 1
}

Write-Host "[TEST 1/2] Compiling pure-Java core & host unit tests..."
& javac --release 11 -encoding UTF-8 -d $TestOutDir $AllSources
if ($LASTEXITCODE -ne 0) {
    Write-Error "Test compilation failed with exit code $LASTEXITCODE"
    exit $LASTEXITCODE
}

Write-Host "[TEST 2/2] Running BridgeTests..."
& java -ea -cp $TestOutDir BridgeTests
$rc = $LASTEXITCODE
if ($rc -ne 0) {
    Write-Error "BridgeTests failed with exit code $rc"
    exit $rc
}

Write-Host "ALL UNIT TESTS PASSED!"
exit 0
