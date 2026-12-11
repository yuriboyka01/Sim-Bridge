[CmdletBinding()]
param([Parameter(Mandatory)][string]$Sdk)

$ErrorActionPreference = 'Stop'
$Root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$AndroidJar = Join-Path $Sdk 'platforms/android-36/android.jar'
$Tools = Join-Path $Sdk 'build-tools/36.1.0'
$AppClasses = Join-Path $Root 'build/classes.jar'
$Output = Join-Path $Root 'build/instrumentation'
$Classes = Join-Path $Output 'classes'
$Dex = Join-Path $Output 'dex'
$TestClasses = Join-Path $Output 'instrumentation.jar'
$Unaligned = Join-Path $Output 'unaligned.apk'
$Apk = Join-Path $Output 'SimBridge-instrumentation-unsigned.apk'

if (!(Test-Path -LiteralPath $AppClasses -PathType Leaf)) { throw 'Build SimBridge before compiling instrumentation.' }
New-Item -Type Directory -Path $Classes, $Dex -Force | Out-Null

& javac --release 11 -encoding UTF-8 -cp ($AndroidJar + [IO.Path]::PathSeparator + $AppClasses) `
    -d $Classes (Join-Path $PSScriptRoot 'AndroidIntegrationTests.java')
if ($LASTEXITCODE -ne 0) { throw 'Instrumentation compilation failed.' }
& jar --create --file $TestClasses -C $Classes .
if ($LASTEXITCODE -ne 0) { throw 'Instrumentation JAR failed.' }
& (Join-Path $Tools 'd8.bat') --min-api 26 --lib $AndroidJar --classpath $AppClasses --output $Dex $TestClasses
if ($LASTEXITCODE -ne 0) { throw 'Instrumentation DEX failed.' }
& (Join-Path $Tools 'aapt2.exe') link -I $AndroidJar --manifest (Join-Path $PSScriptRoot 'AndroidManifest.xml') -o $Unaligned
if ($LASTEXITCODE -ne 0) { throw 'Instrumentation manifest packaging failed.' }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$Zip = [IO.Compression.ZipFile]::Open($Unaligned, 'Update')
try {
    [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($Zip, (Join-Path $Dex 'classes.dex'), 'classes.dex') | Out-Null
} finally { $Zip.Dispose() }

& (Join-Path $Tools 'zipalign.exe') -f -p 4 $Unaligned $Apk
if ($LASTEXITCODE -ne 0) { throw 'Instrumentation APK alignment failed.' }
Write-Host "PASS: Android integration APK compiled at $Apk"
