[CmdletBinding()]
param(
    [ValidateSet('1', '2', '3', '4', 'All')]
    [string]$Tier = 'All',
    [switch]$SkipBuild,
    [switch]$Smoke,
    [switch]$SelfCheck,
    [switch]$Unsigned
)

$ErrorActionPreference = 'Stop'
$Root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$FrontendSuite = Join-Path $PSScriptRoot 'frontend_e2e.mjs'

function Assert-Exit([string]$Step) {
    if ($LASTEXITCODE -ne 0) { throw "$Step failed with exit code $LASTEXITCODE" }
}

if ($Smoke -or $SelfCheck) {
    & node $FrontendSuite --self-check
    Assert-Exit 'Frontend harness self-check'
    if ($SelfCheck) { return }
}

if (!$SkipBuild -and !$Smoke) {
    & (Join-Path $Root 'build.ps1') -RunTests -Unsigned:$Unsigned
    Assert-Exit 'Build and host protocol tests'
} elseif (!$Smoke) {
    & (Join-Path $Root 'test.ps1')
    Assert-Exit 'Host core and protocol tests'
}

if (!$Smoke) {
    $Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else {
        Join-Path $env:LOCALAPPDATA 'Android/Sdk'
    }
    $Tools = Join-Path $Sdk 'build-tools/36.1.0'
    $Manifest = Join-Path $Root 'AndroidManifest.xml'
    $ApkFile = if ($Unsigned) { 'SimBridge-unsigned.apk' } else { 'SimBridge.apk' }
    $Apk = Join-Path $Root "dist/$ApkFile"
    if (!(Test-Path -LiteralPath $Apk -PathType Leaf)) { throw "APK missing at $Apk" }

    [xml]$SourceManifest = Get-Content -LiteralPath $Manifest -Raw
    $Android = 'http://schemas.android.com/apk/res/android'
    $ExpectedCode = $SourceManifest.DocumentElement.GetAttribute('versionCode', $Android)
    $ExpectedName = $SourceManifest.DocumentElement.GetAttribute('versionName', $Android)
    $ExpectedMin = $SourceManifest.manifest.'uses-sdk'.GetAttribute('minSdkVersion', $Android)
    $ExpectedTarget = $SourceManifest.manifest.'uses-sdk'.GetAttribute('targetSdkVersion', $Android)
    $Badging = (& (Join-Path $Tools 'aapt2.exe') dump badging $Apk) -join "`n"
    Assert-Exit 'APK badging'
    $ExpectedPackage = [regex]::Escape($SourceManifest.DocumentElement.GetAttribute('package'))
    if ($Badging -notmatch "(?m)^package: name='$ExpectedPackage' versionCode='$ExpectedCode' versionName='$([regex]::Escape($ExpectedName))'" -or
        $Badging -notmatch "(?m)^(?:minSdkVersion|sdkVersion):'$ExpectedMin'" -or
        $Badging -notmatch "(?m)^targetSdkVersion:'$ExpectedTarget'") {
        throw 'APK identity or SDK levels do not match AndroidManifest.xml.'
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $Archive = [IO.Compression.ZipFile]::OpenRead($Apk)
    try {
        $Dex = @($Archive.Entries | Where-Object FullName -Match '^classes\d*\.dex$')
        if ($Dex.Count -ne 1 -or $Dex[0].FullName -cne 'classes.dex' -or $Dex[0].Length -eq 0) {
            throw 'Expected one nonempty classes.dex in the APK.'
        }
        foreach ($Asset in @('index.html', 'app.js', 'styles.css', 'jsQR.js', 'fonts.css')) {
            $Entry = $Archive.GetEntry("assets/$Asset")
            if (!$Entry) { throw "APK asset missing: $Asset" }
            $Stream = $Entry.Open()
            try {
                $ExpectedHash = (Get-FileHash -LiteralPath (Join-Path $Root "assets/$Asset")).Hash
                if ((Get-FileHash -InputStream $Stream).Hash -ne $ExpectedHash) {
                    throw "APK asset differs from source: $Asset"
                }
            } finally { $Stream.Dispose() }
        }
    } finally { $Archive.Dispose() }

    if (!$Unsigned) {
        & (Join-Path $Tools 'apksigner.bat') verify --verbose $Apk
        Assert-Exit 'APK signature verification'
    }
    $Workflow = Join-Path $Root '.github/workflows/android.yml'
    $Actions = Select-String -LiteralPath $Workflow -Pattern '^\s*-\s+uses:\s+(\S+)'
    if (!$Actions) { throw 'No release workflow actions found.' }
    foreach ($Action in $Actions) {
        if ($Action.Matches[0].Groups[1].Value -cnotmatch '^[\w.-]+/[\w.-]+@[a-f0-9]{40}$') {
            throw "Release workflow has an unpinned action at line $($Action.LineNumber)."
        }
    }
    Write-Host 'PASS: APK matches this source tree and workflow actions are pinned.'
    & (Join-Path $Root 'tests/android/build_instrumentation.ps1') -Sdk $Sdk
    Assert-Exit 'Android instrumentation build'
}

& node --test (Join-Path $PSScriptRoot 'messages.test.mjs')
Assert-Exit 'Messaging UI'
& node $FrontendSuite "--tier=$($Tier.ToLowerInvariant())"
Assert-Exit 'Frontend UI'
