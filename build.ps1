[CmdletBinding()]
param(
    [switch]$RunTests,
    [string]$Keystore = (Join-Path $PSScriptRoot "simbridge.keystore"),
    [switch]$RequireExistingKeystore,
    [switch]$Unsigned
)

$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
$Sdk = if ($env:ANDROID_HOME) {
    $env:ANDROID_HOME
} elseif ($env:ANDROID_SDK_ROOT) {
    $env:ANDROID_SDK_ROOT
} else {
    Join-Path $env:LOCALAPPDATA "Android\Sdk"
}
$BuildTools = "$Sdk\build-tools\36.1.0"
$AndroidJar = "$Sdk\platforms\android-36\android.jar"
$BuildDir = "$Root\build"
$DistDir = "$Root\dist"

if (Test-Path $BuildDir) {
    $resolvedBuild = Resolve-Path -LiteralPath $BuildDir
    if ($resolvedBuild.ProviderPath -ne $BuildDir -or
        ((Get-Item -LiteralPath $BuildDir -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Refusing to clean a redirected build directory."
    }
    Remove-Item -LiteralPath $BuildDir -Recurse -Force
}
New-Item -ItemType Directory -Force -Path "$BuildDir\gen", "$BuildDir\classes", "$BuildDir\dex", $DistDir | Out-Null

if ($RunTests) {
    Write-Host "[TEST] Running host JVM unit tests..."
    & "$Root\test.ps1"
    if ($LASTEXITCODE -ne 0) {
        throw "Host unit tests failed with exit code $LASTEXITCODE"
    }
}

Write-Host "[1/6] Compiling resources with aapt2..."
& "$BuildTools\aapt2.exe" compile --dir "$Root\res" -o "$BuildDir\res_flat.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed with exit code $LASTEXITCODE" }

Write-Host "[2/6] Linking resources and manifest..."
& "$BuildTools\aapt2.exe" link `
    -I $AndroidJar `
    --manifest "$Root\AndroidManifest.xml" `
    --java "$BuildDir\gen" `
    -A "$Root\assets" `
    -o "$BuildDir\unaligned.apk" `
    "$BuildDir\res_flat.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed with exit code $LASTEXITCODE" }

Write-Host "[3/6] Compiling Java sources..."
$JavaFiles = Get-ChildItem -Recurse -Path "$Root\src", "$BuildDir\gen" -Filter "*.java" |
    Where-Object { $_.FullName -notmatch '[\\/]tests[\\/]' } |
    ForEach-Object { $_.FullName }
& javac --release 11 -encoding UTF-8 -cp $AndroidJar -d "$BuildDir\classes" $JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed with exit code $LASTEXITCODE" }

Write-Host "[4/6] Converting bytecode to DEX with d8..."
$ClassesJar = Join-Path $BuildDir 'classes.jar'
& jar --create --file $ClassesJar -C "$BuildDir\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar failed with exit code $LASTEXITCODE" }
& "$BuildTools\d8.bat" --min-api 26 --lib $AndroidJar --output "$BuildDir\dex" $ClassesJar
if ($LASTEXITCODE -ne 0) { throw "d8 failed with exit code $LASTEXITCODE" }

Write-Host "[5/6] Packaging DEX into APK and aligning..."
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$BuildDir\unaligned.apk", "Update")
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$BuildDir\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $zip.Dispose()
}

& "$BuildTools\zipalign.exe" -f -p 4 "$BuildDir\unaligned.apk" "$BuildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed with exit code $LASTEXITCODE" }

if ($Unsigned) {
    Copy-Item -LiteralPath "$BuildDir\aligned.apk" -Destination "$DistDir\SimBridge-unsigned.apk"
    Write-Host "BUILD SUCCESS: $DistDir\SimBridge-unsigned.apk"
    return
}

Write-Host "[6/6] Signing APK..."
if ($RequireExistingKeystore -and -not (Test-Path -LiteralPath $Keystore -PathType Leaf)) {
    throw "Release keystore is missing."
}
$KsPass = $null
if (-not [string]::IsNullOrEmpty($env:SIMBRIDGE_KS_PASS)) {
    $KsPass = $env:SIMBRIDGE_KS_PASS
} elseif (Test-Path "$Root\keystore.local.ps1") {
    . "$Root\keystore.local.ps1"
    $KsPass = $SimBridgeKsPass
} else {
    $canPrompt = [Environment]::UserInteractive
    if ($canPrompt) {
        try {
            $secPass = Read-Host "Enter keystore password for simbridge.keystore" -AsSecureString
            if ($null -ne $secPass) {
                $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secPass)
                try {
                    $KsPass = [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
                } finally {
                    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
                }
            }
        } catch {
            $KsPass = $null
        }
    }
}

if ([string]::IsNullOrEmpty($KsPass)) {
    Write-Error "Keystore password not provided. Set SIMBRIDGE_KS_PASS, create keystore.local.ps1, or run interactively."
    exit 1
}

$hadEnvPass = Test-Path Env:SIMBRIDGE_KS_PASS
$prevEnvPass = $env:SIMBRIDGE_KS_PASS
$env:SIMBRIDGE_KS_PASS = $KsPass
try {
    if (-not (Test-Path -LiteralPath $Keystore -PathType Leaf)) {
        & keytool -genkeypair -v -keystore $Keystore -alias simbridge -keyalg RSA -keysize 2048 -validity 10000 `
            -storepass:env SIMBRIDGE_KS_PASS -keypass:env SIMBRIDGE_KS_PASS -dname "CN=SimBridge, OU=Dev, O=Nisanth, L=Madurai, S=TN, C=IN"
        if ($LASTEXITCODE -ne 0) { throw "keytool failed with exit code $LASTEXITCODE" }
    }
    & "$BuildTools\apksigner.bat" sign --ks $Keystore --ks-key-alias simbridge --ks-pass "env:SIMBRIDGE_KS_PASS" --key-pass "env:SIMBRIDGE_KS_PASS" `
        --out "$DistDir\SimBridge.apk" "$BuildDir\aligned.apk"
    if ($LASTEXITCODE -ne 0) { throw "apksigner failed with exit code $LASTEXITCODE" }
} finally {
    if ($hadEnvPass) {
        $env:SIMBRIDGE_KS_PASS = $prevEnvPass
    } else {
        Remove-Item Env:SIMBRIDGE_KS_PASS -ErrorAction SilentlyContinue
    }
}

& "$BuildTools\apksigner.bat" verify --verbose "$DistDir\SimBridge.apk"
if ($LASTEXITCODE -ne 0) { throw "APK signature verification failed with exit code $LASTEXITCODE" }

Write-Host "BUILD SUCCESS: $DistDir\SimBridge.apk"
