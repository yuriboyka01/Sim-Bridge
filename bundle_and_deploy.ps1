$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
$FontsDir = "$Root\assets\fonts"
New-Item -ItemType Directory -Force -Path $FontsDir | Out-Null

if (-not (Test-Path "$Root\assets\fonts.css")) {
    Write-Host "[0/6] Bundling offline geometric fonts..."
    try {
        $ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        $css = (Invoke-WebRequest -UseBasicParsing -Headers @{"User-Agent"=$ua} "https://fonts.googleapis.com/css2?family=Plus+Jakarta+Sans:wght@400;500;600;700&family=JetBrains+Mono:wght@500;600&display=swap").Content
        $urls = [regex]::Matches($css, 'https://fonts\.gstatic\.com/[^\)]+\.woff2') | ForEach-Object { $_.Value } | Select-Object -Unique
        $i = 0
        foreach ($u in $urls) {
            Invoke-WebRequest -UseBasicParsing -Uri $u -OutFile "$FontsDir\f$i.woff2"
            $css = $css.Replace($u, "fonts/f$i.woff2")
            $i++
        }
        Set-Content -Path "$Root\assets\fonts.css" -Value $css -Encoding UTF8
        Write-Host "Bundled $i woff2 font files."
    } catch {
        Write-Host "Font download failed, writing clean fallback CSS: $_"
        Set-Content -Path "$Root\assets\fonts.css" -Value "/* offline fallback */" -Encoding UTF8
    }
}

& "$Root\build.ps1"
if ($LASTEXITCODE -ne 0) {
    throw "build.ps1 failed with exit code $LASTEXITCODE"
}

Write-Host "[DEPLOY] Checking connected ADB devices..."
$adbOut = & adb devices
if ($LASTEXITCODE -ne 0) {
    throw "adb devices failed with exit code $LASTEXITCODE"
}
$devLines = $adbOut | Select-String "\tdevice$"
$pkg = "com.nisanth.simbridge"

foreach ($line in $devLines) {
    $serial = ($line.ToString() -split "\s+")[0]
    Write-Host "[DEPLOY] Installing SimBridge v3.1.0 on $serial..."
    & adb -s $serial install -r -g "$Root\dist\SimBridge.apk"
    if ($LASTEXITCODE -ne 0) {
        throw "adb install failed on $serial with exit code $LASTEXITCODE"
    }

    $shellCmd = @(
        "pm grant $pkg android.permission.BLUETOOTH_CONNECT 2>/dev/null || true",
        "pm grant $pkg android.permission.BLUETOOTH_SCAN 2>/dev/null || true",
        "pm grant $pkg android.permission.CAMERA 2>/dev/null || true",
        "appops set $pkg SYSTEM_ALERT_WINDOW allow",
        "dumpsys deviceidle whitelist +$pkg",
        "am force-stop $pkg",
        "am start -n $pkg/.MainActivity"
    ) -join "; "
    & adb -s $serial shell $shellCmd
    if ($LASTEXITCODE -ne 0) {
        throw "adb shell setup failed on $serial with exit code $LASTEXITCODE"
    }

    & adb -s $serial push "$Root\dist\SimBridge.apk" /sdcard/Download/SimBridge.apk
    if ($LASTEXITCODE -ne 0) {
        throw "adb push failed on $serial with exit code $LASTEXITCODE"
    }

    Start-Sleep -Seconds 1
    $pidOut = & adb -s $serial shell "pidof $pkg"
    Write-Host "[DEPLOY] $serial running PID: $pidOut"
}

Write-Host "ALL DONE!"
