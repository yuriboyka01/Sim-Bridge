$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
$TestOutDir = "$Root\build\test_classes"
if (Test-Path $TestOutDir) { Remove-Item -Recurse -Force $TestOutDir }
New-Item -ItemType Directory -Force -Path $TestOutDir | Out-Null

$CoreFiles = Get-ChildItem -Recurse -Path "$Root\src\com\nisanth\simbridge\core" -Filter "*.java" | ForEach-Object { $_.FullName }
$TestFiles = @("$Root\tests\BridgeTests.java", "$Root\tests\e2e\ProtocolE2ETests.java") | Where-Object { Test-Path -LiteralPath $_ }
$AllSources = @($CoreFiles) + @($TestFiles)

if (-not $CoreFiles.Count -or $TestFiles.Count -ne 2) {
    Write-Error "Missing core or test Java source files."
    exit 1
}

Write-Host "[TEST 1/2] Compiling pure-Java core & host unit tests..."
& javac --release 11 -encoding UTF-8 -d $TestOutDir $AllSources
if ($LASTEXITCODE -ne 0) {
    Write-Error "Test compilation failed with exit code $LASTEXITCODE"
    exit $LASTEXITCODE
}

Write-Host "[TEST 2/2] Running host core and protocol boundary tests..."
foreach ($suite in @('BridgeTests', 'com.nisanth.simbridge.e2e.ProtocolE2ETests')) {
    & java -ea -cp $TestOutDir $suite
    if ($LASTEXITCODE -ne 0) {
        throw "$suite failed with exit code $LASTEXITCODE"
    }
}

Write-Host "ALL UNIT TESTS PASSED!"
exit 0
