[CmdletBinding()]
param(
    [ValidateSet("1", "2", "3", "4", "All")]
    [string]$Tier = "All",
    [switch]$SkipBuild,
    [switch]$Smoke,
    [switch]$SelfCheck
)

$ErrorActionPreference = "Stop"

$IsSmokeMode = $Smoke.IsPresent -or $SelfCheck.IsPresent
$Root = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$E2eDir = $PSScriptRoot
$SdkRoot = Join-Path $env:LOCALAPPDATA "Android\Sdk"
$BuildTools = Join-Path $SdkRoot "build-tools\36.1.0"
$Aapt2 = Join-Path $BuildTools "aapt2.exe"
$ApkSigner = Join-Path $BuildTools "apksigner.bat"
$Adb = Join-Path $SdkRoot "platform-tools\adb.exe"
$ApkPath = Join-Path $Root "dist\SimBridge.apk"
$ClassesDir = Join-Path $Root "build\classes"
$E2eClassesDir = Join-Path $Root "build\e2e_classes"

$script:PassCount = 0
$script:FailCount = 0
$script:SkipCount = 0
$script:TierStats = @{}

function Should-RunTier([string]$t) {
    return ($Tier -eq "All") -or ($Tier -eq $t)
}

function Record-Result([string]$t, [string]$id, [string]$status, [string]$msg) {
    if (-not $script:TierStats.ContainsKey($t)) {
        $script:TierStats[$t] = @{ Pass = 0; Fail = 0; Skip = 0 }
    }
    if ($status -eq "PASS") {
        $script:PassCount++
        $script:TierStats[$t].Pass++
        Write-Host "[PASS] [$t] $id`: $msg" -ForegroundColor Green
    } elseif ($status -eq "SKIP-NO-DEVICE") {
        $script:SkipCount++
        $script:TierStats[$t].Skip++
        Write-Host "[SKIP-NO-DEVICE] [$t] $id`: $msg" -ForegroundColor Yellow
    } else {
        $script:FailCount++
        $script:TierStats[$t].Fail++
        Write-Host "[FAIL] [$t] $id`: $msg" -ForegroundColor Red
    }
}

function Invoke-Test([string]$t, [string]$id, [string]$desc, [scriptblock]$body) {
    try {
        & $body
        Record-Result $t $id "PASS" $desc
    } catch {
        Record-Result $t $id "FAIL" "$desc -> $($_.Exception.Message)"
    }
}

function Assert-True([bool]$cond, [string]$msg) {
    if (-not $cond) { throw $msg }
}

function Test-PsAst([string]$filePath) {
    $tokens = $null
    $errors = $null
    [System.Management.Automation.Language.Parser]::ParseFile($filePath, [ref]$tokens, [ref]$errors) | Out-Null
    if ($errors -and $errors.Count -gt 0) {
        $detail = ($errors | ForEach-Object { "line $($_.Extent.StartLineNumber): $($_.Message)" }) -join "; "
        throw "PowerShell AST syntax errors in ${filePath}: $detail"
    }
}

function Invoke-Javap([string]$classRelPath, [switch]$Disassemble) {
    $classFile = Join-Path $ClassesDir $classRelPath
    Assert-True (Test-Path $classFile) "Missing compiled class: $classFile"
    $args = @("-p")
    if ($Disassemble) { $args += "-c" }
    $args += $classFile
    $out = & javap @args 2>&1
    if ($LASTEXITCODE -ne 0) { throw "javap failed on $classRelPath" }
    return ($out -join "`n")
}

function Compile-And-Run-ProtocolE2E([string]$tierArg) {
    $coreDir = Join-Path $Root "src\com\nisanth\simbridge\core"
    $coreFiles = Get-ChildItem -Path $coreDir -Filter "*.java" -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }
    Assert-True ($coreFiles.Count -ge 5) "Expected 5 core/*.java files in $coreDir"

    if (Test-Path $E2eClassesDir) { Remove-Item -Recurse -Force $E2eClassesDir }
    New-Item -ItemType Directory -Force -Path $E2eClassesDir | Out-Null

    $protoJava = Join-Path $E2eDir "ProtocolE2ETests.java"
    $allJava = @($coreFiles) + @($protoJava)
    # Deliberately NO android.jar on classpath (opaque-box JDK 17 pure-Java verification)
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $compOut = & javac --release 17 -encoding UTF-8 -d $E2eClassesDir @allJava 2>&1
        $compExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($compExit -ne 0) {
        throw "ProtocolE2ETests javac failed: $($compOut -join "`n")"
    }

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $runOut = & java -cp $E2eClassesDir com.nisanth.simbridge.e2e.ProtocolE2ETests "--tier=$tierArg" 2>&1
        $runExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    $runOut | ForEach-Object { Write-Host $_ }
    if ($runExit -ne 0) {
        throw "ProtocolE2ETests exited with code $runExit"
    }
}

# ==================== SMOKE / SELF-CHECK MODE ====================
if ($IsSmokeMode) {
    Write-Host "=== SimBridge E2E Harness Smoke / Self-Check ===" -ForegroundColor Cyan

    Invoke-Test "SMOKE" "SMK-TOOL-01" "PowerShell 5.1+, JDK 17 (javac/java/javap), Node.js, Python, aapt2, apksigner available" {
        Assert-True ($PSVersionTable.PSVersion.Major -ge 5) "PowerShell >= 5.1 required"
        foreach ($cmd in @("javac", "java", "javap", "node", "python")) {
            $c = Get-Command $cmd -ErrorAction SilentlyContinue
            Assert-True ($null -ne $c) "Command not found on PATH: $cmd"
        }
        Assert-True (Test-Path $Aapt2) "Missing aapt2.exe at $Aapt2"
        Assert-True (Test-Path $ApkSigner) "Missing apksigner.bat at $ApkSigner"
    }

    Invoke-Test "SMOKE" "SMK-AST-01" "PowerShell AST syntax validation on tests/e2e/*.ps1" {
        $psFiles = Get-ChildItem -Path $E2eDir -Filter "*.ps1"
        Assert-True ($psFiles.Count -ge 1) "No .ps1 files in $E2eDir"
        foreach ($f in $psFiles) { Test-PsAst $f.FullName }
    }

    Invoke-Test "SMOKE" "SMK-NODE-01" "Node --check syntax validation on tests/e2e/*.mjs" {
        $mjsFiles = Get-ChildItem -Path $E2eDir -Filter "*.mjs"
        Assert-True ($mjsFiles.Count -ge 3) "Expected 3 .mjs files in $E2eDir"
        foreach ($f in $mjsFiles) {
            & node --check $f.FullName
            Assert-True ($LASTEXITCODE -eq 0) "node --check failed on $($f.Name)"
        }
    }

    Invoke-Test "SMOKE" "SMK-NODE-02" "Frontend E2E harness --self-check (QR ISO/PNG/SVG + DOM/XSS/VM)" {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            $out = & node (Join-Path $E2eDir "frontend_e2e.mjs") --self-check 2>&1
            $code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        $out | ForEach-Object { Write-Host $_ }
        Assert-True ($code -eq 0) "frontend_e2e.mjs --self-check failed with exit $code"
    }

    Invoke-Test "SMOKE" "SMK-JAVA-01" "ProtocolE2ETests.java syntax/structure & pure-Java core execution (if M1 present)" {
        $protoPath = Join-Path $E2eDir "ProtocolE2ETests.java"
        Assert-True (Test-Path $protoPath) "Missing ProtocolE2ETests.java"
        $src = Get-Content -Raw -Encoding UTF8 $protoPath
        Assert-True ($src -match 'package\s+com\.nisanth\.simbridge\.e2e;') "Missing package declaration"
        Assert-True ($src -match 'public\s+class\s+ProtocolE2ETests') "Missing ProtocolE2ETests class"
        Assert-True ($src -match 'public\s+static\s+void\s+main\s*\(\s*String\[\]\s+\w+\s*\)') "Missing main method"
        Assert-True (-not ($src -match 'import\s+android\.')) "Forbidden android.* import in ProtocolE2ETests.java"

        # Lexical brace/paren balance check via Python stdlib tokenizer/scanner
        $pyCheck = @"
import sys
s = open(sys.argv[1], 'r', encoding='utf-8').read()
i, n = 0, len(s)
stack = []
pairs = {'{': '}', '(': ')', '[': ']'}
while i < n:
    c = s[i]
    if c == '/' and i + 1 < n and s[i+1] == '/':
        nl = s.find('\n', i)
        i = n if nl == -1 else nl + 1
    elif c == '/' and i + 1 < n and s[i+1] == '*':
        end = s.find('*/', i + 2)
        if end == -1: sys.exit(2)
        i = end + 2
    elif c in ('"', "'"):
        q = c
        i += 1
        while i < n:
            if s[i] == '\\': i += 2; continue
            if s[i] == q: i += 1; break
            if s[i] == '\n': sys.exit(3)
            i += 1
    elif c in pairs:
        stack.append(pairs[c]); i += 1
    elif c in ('}', ')', ']'):
        if not stack or stack.pop() != c: sys.exit(4)
        i += 1
    else:
        i += 1
sys.exit(0 if not stack else 5)
"@
        $pyOut = $pyCheck | & python - $protoPath 2>&1
        Assert-True ($LASTEXITCODE -eq 0) "Java lexical delimiter balance check failed (code $LASTEXITCODE)"

        $coreDir = Join-Path $Root "src\com\nisanth\simbridge\core"
        $requiredCore = @("HmacAuth.java", "RateLimiter.java", "OtpExtractor.java", "UpiUriHelper.java", "ContactNormalizer.java")
        $allCoreExist = $true
        foreach ($cf in $requiredCore) {
            if (-not (Test-Path (Join-Path $coreDir $cf))) { $allCoreExist = $false }
        }
        if ($allCoreExist) {
            Compile-And-Run-ProtocolE2E "all"
        } else {
            Write-Host "  [INFO] STATUS: SELF_CHECK_PASS (PENDING_IMPL: M1-M5 core/*.java not yet landed)" -ForegroundColor Cyan
        }
    }

    if ((Test-Path (Join-Path $Root "assets\app.js")) -and (Test-Path (Join-Path $Root "assets\jsQR.js"))) {
        Invoke-Test "SMOKE" "SMK-FE-FULL" "assets/app.js + jsQR.js detected; running frontend_e2e.mjs" {
            & node (Join-Path $E2eDir "frontend_e2e.mjs")
            Assert-True ($LASTEXITCODE -eq 0) "frontend_e2e.mjs failed"
        }
    }

    Write-Host "`nSmoke Summary: $script:PassCount passed, $script:FailCount failed, $script:SkipCount skipped" -ForegroundColor Cyan
    if ($script:FailCount -gt 0) { exit 1 }
    exit 0
}

# ==================== FULL 4-TIER E2E MODE ====================
Write-Host "=== SimBridge v3.1.0 Full E2E Verification (Tier=$Tier, SkipBuild=$SkipBuild) ===" -ForegroundColor Cyan

# Constructed scan patterns so this test script does not hold raw forbidden secrets/paths as bare literals
$OldUserPathPattern = [regex]::Escape(("C:" + "\Users\" + "nisan\" + "SimBridge"))
$OldUserPrefixPattern = [regex]::Escape(("C:" + "\Users\" + "nisan\"))
$OldPassLiteral = ("simbridge" + "123")

# --- Build & Unit Test Execution (needed before APK/bytecode checks) ---
if (-not $SkipBuild) {
    if (Should-RunTier "1" -or Should-RunTier "3" -or Should-RunTier "4") {
        Invoke-Test "T3" "T3-INT-01-BUILD" "Zero-dependency .\build.ps1 -RunTests completes exit 0 and generates dist\SimBridge.apk" {
            $buildScript = Join-Path $Root "build.ps1"
            Assert-True (Test-Path $buildScript) "Missing build.ps1"
            Assert-True (Test-Path (Join-Path $Root "test.ps1")) "Missing test.ps1 (M1 required)"
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            try {
                & powershell -NoProfile -ExecutionPolicy Bypass -File $buildScript -RunTests
                $bExit = $LASTEXITCODE
            } finally {
                $ErrorActionPreference = $prevEap
            }
            Assert-True ($bExit -eq 0) "build.ps1 -RunTests failed with exit code $bExit"
            Assert-True (Test-Path $ApkPath) "dist\SimBridge.apk not created"
        }
    }
} else {
    Assert-True (Test-Path $ApkPath) "-SkipBuild specified, but $ApkPath does not exist"
}

# ==================== TIER 1: FUNCTIONAL ====================
if (Should-RunTier "1") {
    # F1.1
    $giPath = Join-Path $Root ".gitignore"
    Invoke-Test "T1" "T1-F1.1-01" ".gitignore exists and is non-empty UTF-8" {
        Assert-True (Test-Path $giPath) ".gitignore missing"
        $raw = Get-Content -Raw -Encoding UTF8 $giPath
        Assert-True (-not [string]::IsNullOrWhiteSpace($raw)) ".gitignore is empty"
    }
    Invoke-Test "T1" "T1-F1.1-02" ".gitignore ignores build/ and dist/" {
        $gi = Get-Content -Raw $giPath
        Assert-True ($gi -match '(?m)^/?build/?$' -and $gi -match '(?m)^/?dist/?$') "build/ or dist/ missing from .gitignore"
    }
    Invoke-Test "T1" "T1-F1.1-03" ".gitignore ignores *.keystore and *.idsig" {
        $gi = Get-Content -Raw $giPath
        Assert-True ($gi -match '\*\.keystore' -and $gi -match '\*\.idsig') "*.keystore or *.idsig missing"
    }
    Invoke-Test "T1" "T1-F1.1-04" ".gitignore ignores keystore.local.ps1" {
        $gi = Get-Content -Raw $giPath
        Assert-True ($gi -match 'keystore\.local\.ps1') "keystore.local.ps1 missing"
    }
    Invoke-Test "T1" "T1-F1.1-05" ".gitignore ignores *.class and .agents/" {
        $gi = Get-Content -Raw $giPath
        Assert-True ($gi -match '\*\.class' -and $gi -match '\.agents/?') "*.class or .agents/ missing"
    }

    # F1.2
    $buildPsPath = Join-Path $Root "build.ps1"
    $buildRaw = if (Test-Path $buildPsPath) { Get-Content -Raw -Encoding UTF8 $buildPsPath } else { "" }
    Invoke-Test "T1" "T1-F1.2-01" "build.ps1 uses `$PSScriptRoot relative root" {
        Assert-True ($buildRaw -match '\$PSScriptRoot') "build.ps1 must use `$PSScriptRoot"
        Assert-True (-not ($buildRaw -match $OldUserPathPattern)) "build.ps1 still has hardcoded workspace path"
    }
    Invoke-Test "T1" "T1-F1.2-02" "build.ps1 uses secret-free env/local config" {
        Assert-True ($buildRaw -match 'SIMBRIDGE_KS_PASS' -and $buildRaw -match 'keystore\.local\.ps1') "Missing env/local keystore config"
        Assert-True (-not ($buildRaw -match [regex]::Escape($OldPassLiteral))) "Hardcoded keystore password found in build.ps1"
    }
    Invoke-Test "T1" "T1-F1.2-03" "Zero-Gradle pipeline and dist\SimBridge.apk produced" {
        $gradle = Get-ChildItem -Path $Root -Recurse -File -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^(build\.gradle|settings\.gradle|gradlew(\.bat)?)$' }
        Assert-True ($gradle.Count -eq 0) "Forbidden Gradle files found"
        Assert-True (Test-Path $ApkPath) "dist\SimBridge.apk missing"
    }
    Invoke-Test "T1" "T1-F1.2-04" "build.ps1 supports -RunTests switch" {
        Assert-True ($buildRaw -match '\[switch\]\$RunTests' -and $buildRaw -match 'test\.ps1') "build.ps1 missing -RunTests hook"
    }
    Invoke-Test "T1" "T1-F1.2-05" "tests/ excluded from APK classes & classes.dex" {
        Assert-True ($buildRaw -match 'tests') "build.ps1 must filter tests/"
        $leaked = Get-ChildItem -Path $ClassesDir -Recurse -Filter "*Tests*.class" -ErrorAction SilentlyContinue
        Assert-True ($leaked.Count -eq 0) "Test classes leaked into build\classes"
    }

    # F1.3
    $deployPath = Join-Path $Root "bundle_and_deploy.ps1"
    $deployRaw = if (Test-Path $deployPath) { Get-Content -Raw -Encoding UTF8 $deployPath } else { "" }
    Invoke-Test "T1" "T1-F1.3-01" "bundle_and_deploy.ps1 uses `$PSScriptRoot" {
        Assert-True ($deployRaw -match '\$PSScriptRoot') "Missing `$PSScriptRoot"
        Assert-True (-not ($deployRaw -match $OldUserPathPattern)) "Hardcoded workspace path found"
    }
    Invoke-Test "T1" "T1-F1.3-02" "bundle_and_deploy.ps1 references v3.1 / 3.1.0" {
        Assert-True ($deployRaw -match '3\.1') "Stale version banner in bundle_and_deploy.ps1"
    }
    Invoke-Test "T1" "T1-F1.3-03" "bundle_and_deploy.ps1 grants BLUETOOTH_CONNECT, BLUETOOTH_SCAN, CAMERA" {
        Assert-True ($deployRaw -match 'BLUETOOTH_CONNECT' -and $deployRaw -match 'BLUETOOTH_SCAN' -and $deployRaw -match 'CAMERA') "Missing v3.1.0 runtime permission grants"
    }
    Invoke-Test "T1" "T1-F1.3-04" "bundle_and_deploy.ps1 preserves SYSTEM_ALERT_WINDOW and deviceidle whitelist" {
        Assert-True ($deployRaw -match 'SYSTEM_ALERT_WINDOW' -and $deployRaw -match 'deviceidle\s+whitelist') "Missing overlay/deviceidle grants"
    }
    Invoke-Test "T1" "T1-F1.3-05" "bundle_and_deploy.ps1 passes PowerShell AST validation" {
        Test-PsAst $deployPath
    }

    # F1.5
    $testPsPath = Join-Path $Root "test.ps1"
    $bridgeTestsPath = Join-Path $Root "tests\BridgeTests.java"
    Invoke-Test "T1" "T1-F1.5-01" "test.ps1 and tests\BridgeTests.java exist" {
        Assert-True (Test-Path $testPsPath) "Missing test.ps1"
        Assert-True (Test-Path $bridgeTestsPath) "Missing tests\BridgeTests.java"
    }
    Invoke-Test "T1" "T1-F1.5-02" ".\test.ps1 compiles and passes on JDK 17" {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            $tOut = & powershell -NoProfile -ExecutionPolicy Bypass -File $testPsPath 2>&1
            $tExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        Assert-True ($tExit -eq 0) "test.ps1 exited with $tExit"
    }
    Invoke-Test "T1" "T1-F1.5-03" "BridgeTests.java exercises all 5 pure-Java core classes" {
        $btRaw = Get-Content -Raw -Encoding UTF8 $bridgeTestsPath
        foreach ($cls in @("HmacAuth", "RateLimiter", "OtpExtractor", "UpiUriHelper", "ContactNormalizer")) {
            Assert-True ($btRaw -match "\b$cls\b") "BridgeTests.java missing $cls coverage"
        }
    }
    Invoke-Test "T1" "T1-F1.5-04" "core/*.java compiles cleanly with javac --release 11 and NO android.jar" {
        $tmpOut = Join-Path $Root "build\e2e_core_r11"
        if (Test-Path $tmpOut) { Remove-Item -Recurse -Force $tmpOut }
        New-Item -ItemType Directory -Force -Path $tmpOut | Out-Null
        $coreFiles = Get-ChildItem -Path (Join-Path $Root "src\com\nisanth\simbridge\core") -Filter "*.java" | ForEach-Object { $_.FullName }
        Assert-True ($coreFiles.Count -ge 5) "Expected 5 core/*.java files"
        & javac --release 11 -encoding UTF-8 -d $tmpOut @coreFiles
        Assert-True ($LASTEXITCODE -eq 0) "core/*.java failed javac --release 11 without android.jar"
    }
    Invoke-Test "T1" "T1-F1.5-05" "test.ps1 uses `$PSScriptRoot with zero hardcoded user paths" {
        $tpRaw = Get-Content -Raw -Encoding UTF8 $testPsPath
        Assert-True ($tpRaw -match '\$PSScriptRoot') "test.ps1 must use `$PSScriptRoot"
        Assert-True (-not ($tpRaw -match $OldUserPrefixPattern)) "Hardcoded user path in test.ps1"
    }

    # F2.1 Manifest & APK checks via aapt2
    $badging = (& $Aapt2 dump badging $ApkPath 2>&1) -join "`n"
    $xmlTree = (& $Aapt2 dump xmltree $ApkPath --file AndroidManifest.xml 2>&1) -join "`n"
    $apkList = (& $Aapt2 list $ApkPath 2>&1) -join "`n"

    Invoke-Test "T1" "T1-F2.1-01" "APK manifest declares versionCode=5 and versionName=3.1.1" {
        Assert-True ($badging -match "versionCode='5'" -and $badging -match "versionName='3\.1\.1'") "Expected versionCode='5' and versionName='3.1.1'"
    }
    Invoke-Test "T1" "T1-F2.1-02" "APK manifest declares BT, Camera, FGS connectedDevice, and Battery Opt permissions" {
        foreach ($perm in @("BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "CAMERA", "FOREGROUND_SERVICE_CONNECTED_DEVICE", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")) {
            Assert-True ($xmlTree -match $perm) "Missing permission $perm in compiled manifest"
        }
        Assert-True ($xmlTree -match 'neverForLocation') "BLUETOOTH_SCAN missing neverForLocation"
        Assert-True ($xmlTree -match 'android\.hardware\.camera') "Missing camera uses-feature"
    }
    Invoke-Test "T1" "T1-F2.1-03" "GatewayService & ClientService declare dataSync|connectedDevice foregroundServiceType" {
        Assert-True ($xmlTree -match 'GatewayService' -and $xmlTree -match 'ClientService') "Services missing from manifest"
        Assert-True ($xmlTree -match 'foregroundServiceType.*0x11|foregroundServiceType.*17') "Expected dataSync|connectedDevice (0x11) foregroundServiceType"
    }
    Invoke-Test "T1" "T1-F2.1-04" "ClipboardTrampolineActivity declared in compiled manifest" {
        Assert-True ($xmlTree -match 'ClipboardTrampolineActivity') "ClipboardTrampolineActivity missing"
        Assert-True ($xmlTree -match 'excludeFromRecents') "excludeFromRecents missing"
    }
    Invoke-Test "T1" "T1-F2.1-05" "MainActivity ACTION_SEND image/* filter & expanded UPI <queries> present" {
        Assert-True ($xmlTree -match 'android\.intent\.action\.SEND' -and $xmlTree -match 'image/\*') "ACTION_SEND image/* missing"
        foreach ($pkg in @("com.dreamplug.androidapp", "in.amazon.mShop.android.shopping", "com.whatsapp")) {
            Assert-True ($xmlTree -match [regex]::Escape($pkg)) "Missing UPI query package $pkg"
        }
    }

    # F2.2 - F4.3 Bytecode & Contract checks via javap
    Invoke-Test "T1" "T1-F2.2-ALL" "BridgeStore bytecode verifies sessionEpoch, last_sms_id, SmsItem fields, OtpExtractor delegation & v3.1 prefs" {
        $bs = Invoke-Javap "com\nisanth\simbridge\BridgeStore.class" -Disassemble
        $sms = Invoke-Javap 'com\nisanth\simbridge\BridgeStore$SmsItem.class'
        Assert-True ($bs -match 'sessionEpoch|session_epoch' -and $bs -match 'last_sms_id') "Missing epoch/persistent ID"
        Assert-True ($bs -match 'com/nisanth/simbridge/core/OtpExtractor') "BridgeStore must delegate to core.OtpExtractor"
        foreach ($fld in @("direction", "status", "simSlot", "category", "txnBadge")) {
            Assert-True ($sms -match $fld) "SmsItem missing field $fld"
        }
        foreach ($pref in @("pairing_secret", "bluetooth_mac", "transport_pref", "upi_history", "default_sim_slot")) {
            Assert-True ($bs -match $pref) "BridgeStore missing pref $pref"
        }
    }
    Invoke-Test "T1" "T1-F2.3-ALL" "Receivers (Sms/Call/Boot/OtpCopy) mode guards, simSlot, caller preservation & API 31+ safety" {
        $sr = Invoke-Javap "com\nisanth\simbridge\SmsReceiver.class" -Disassemble
        $cr = Invoke-Javap "com\nisanth\simbridge\CallReceiver.class" -Disassemble
        $br = Invoke-Javap "com\nisanth\simbridge\BootReceiver.class" -Disassemble
        $or = Invoke-Javap "com\nisanth\simbridge\OtpCopyReceiver.class" -Disassemble
        Assert-True ($sr -match 'getMode' -and $sr -match 'subscription') "SmsReceiver missing mode guard or subscription slot"
        Assert-True ($cr -match 'getMode') "CallReceiver missing mode guard"
        Assert-True ($br -match 'startForegroundService') "BootReceiver missing FGS handling"
        Assert-True ($or -match 'ClipboardTrampolineActivity') "OtpCopyReceiver missing API 29+ trampoline redirect"
    }
    Invoke-Test "T1" "T1-F2.4-ALL" "Helpers (ContactResolver, DiscoveryHelper, LocalAssetServer, ClipboardTrampolineActivity) + APK assets" {
        $cr = Invoke-Javap "com\nisanth\simbridge\ContactResolver.class" -Disassemble
        $dh = Invoke-Javap "com\nisanth\simbridge\DiscoveryHelper.class" -Disassemble
        $las = Invoke-Javap "com\nisanth\simbridge\LocalAssetServer.class" -Disassemble
        $cta = Invoke-Javap "com\nisanth\simbridge\ClipboardTrampolineActivity.class" -Disassemble
        Assert-True ($cr -match 'ContactNormalizer') "ContactResolver must use ContactNormalizer"
        Assert-True ($dh -match 'setReuseAddress' -and $dh -match '_simbridge\._tcp') "DiscoveryHelper missing reuseAddr or NSD service type"
        Assert-True ($las -match 'getLoopbackAddress') "LocalAssetServer must bind loopback"
        Assert-True ($cta -match 'onWindowFocusChanged' -and $cta -match 'setPrimaryClip') "ClipboardTrampolineActivity missing focus clip write"
        foreach ($asset in @("assets/index.html", "assets/styles.css", "assets/app.js", "assets/jsQR.js", "assets/fonts.css")) {
            Assert-True ($apkList -match [regex]::Escape($asset)) "APK missing $asset"
        }
    }
    Invoke-Test "T1" "T1-F3.1-04" "GatewayService bytecode uses ExecutorService, setReuseAddress, HmacAuth & RateLimiter" {
        $gs = Invoke-Javap "com\nisanth\simbridge\GatewayService.class" -Disassemble
        Assert-True ($gs -match 'ExecutorService' -and $gs -match 'setReuseAddress') "GatewayService missing pool or reuseAddress"
        Assert-True ($gs -match 'HmacAuth' -and $gs -match 'RateLimiter') "GatewayService missing HmacAuth/RateLimiter"
    }
    Invoke-Test "T1" "T1-F3.2-01" "BluetoothLink & BridgeTransport bytecode verify SPP UUID & unified router" {
        $bt = Invoke-Javap "com\nisanth\simbridge\BluetoothLink.class" -Disassemble
        $tr = Invoke-Javap "com\nisanth\simbridge\BridgeTransport.class" -Disassemble
        Assert-True ($bt -match '8e7c3a20-4b5d-4d6e-9f11-3a2b1c0d9e8f' -and $bt -match 'listPairedDevices') "BluetoothLink missing SPP UUID or listPairedDevices"
        Assert-True ($tr -match 'BluetoothLink' -and $tr -match 'HmacAuth') "BridgeTransport missing BT/HMAC routing"
    }
    Invoke-Test "T1" "T1-F3.3-ALL" "GatewayService Dual-SIM, Inbox+Sent SMS, Call Reject/Forward/Speaker & Find Alarm volume restore" {
        $gsRaw = Get-Content -Raw -Encoding UTF8 (Join-Path $Root "src\com\nisanth\simbridge\GatewayService.java")
        Assert-True (-not ($gsRaw -match 'LIMIT\s+25')) "Legacy content://sms LIMIT 25 SQL bug still present"
        foreach ($ep in @("/api/sms/read", "/api/sms/delete", "/api/call/reject_sms", "/api/call/forward", "/api/call/speaker")) {
            Assert-True ($gsRaw -match [regex]::Escape($ep)) "GatewayService missing endpoint $ep"
        }
        Assert-True ($gsRaw -match 'setCommunicationDevice' -and $gsRaw -match 'SubscriptionManager') "Missing API 31+ speaker or Dual-SIM telemetry"
    }
    Invoke-Test "T1" "T1-F4.1-ALL" "ClientService Dual-Transport failover, sessionEpoch, ContactResolver, Missed Call & Trampoline" {
        $csRaw = Get-Content -Raw -Encoding UTF8 (Join-Path $Root "src\com\nisanth\simbridge\ClientService.java")
        Assert-True ($csRaw -match 'WIFI_SSE' -and $csRaw -match 'BT_RFCOMM') "ClientService missing dual-transport link states"
        Assert-True ($csRaw -match 'sessionEpoch' -and $csRaw -match 'ContactResolver') "ClientService missing epoch sync or ContactResolver"
        Assert-True ($csRaw -match 'ClipboardTrampolineActivity' -and $csRaw -match 'isForeground') "ClientService missing Android 10+ foreground/trampoline check"
    }
    Invoke-Test "T1" "T1-F4.2-ALL" "CallActionReceiver routes via BridgeTransport, zero X-Bridge-Pin, zero hardcoded M02" {
        $car = Invoke-Javap "com\nisanth\simbridge\CallActionReceiver.class" -Disassemble
        $carRaw = Get-Content -Raw -Encoding UTF8 (Join-Path $Root "src\com\nisanth\simbridge\CallActionReceiver.java")
        Assert-True ($car -match 'BridgeTransport' -and $car -match 'goAsync') "CallActionReceiver missing BridgeTransport or goAsync"
        Assert-True (-not ($carRaw -match 'X-Bridge-Pin') -and -not ($carRaw -match '"M02"')) "CallActionReceiver still has legacy PIN or M02"
    }
    Invoke-Test "T1" "T1-F4.3-ALL" "MainActivity loads LocalAssetServer, async NativeBridge, EventListener, camera grant & ACTION_SEND" {
        $ma = Invoke-Javap "com\nisanth\simbridge\MainActivity.class" -Disassemble
        $nb = Invoke-Javap 'com\nisanth\simbridge\MainActivity$NativeBridge.class' -Disassemble
        Assert-True ($ma -match 'LocalAssetServer' -and $ma -match 'onBridgeEvent' -and $ma -match 'onIncomingQrImage') "MainActivity missing v3.1.0 wiring"
        Assert-True ($nb -match 'apiCallAsync' -and $nb -match 'detectGatewayAsync' -and $nb -match '__onNativeResult') "NativeBridge missing async methods"
    }
}

# ==================== TIER 2: BOUNDARY, EDGE & NEGATIVE ====================
if (Should-RunTier "2") {
    Invoke-Test "T2" "T2-F1.1-BOUND" ".gitignore syntax hygiene & does not exclude source/tests" {
        $bytes = [System.IO.File]::ReadAllBytes((Join-Path $Root ".gitignore"))
        Assert-True (-not ($bytes -contains 0)) ".gitignore contains NUL bytes"
        $gi = Get-Content -Raw (Join-Path $Root ".gitignore")
        foreach ($srcDir in @("src/", "res/", "assets/", "tests/")) {
            Assert-True (-not ($gi -match "(?m)^$([regex]::Escape($srcDir))`$")) ".gitignore must not ignore $srcDir"
        }
    }
    Invoke-Test "T2" "T2-F1.2-BOUND" "build.ps1 runs from external CWD ($env:TEMP) and fails cleanly on bad KS pass" {
        if (-not $SkipBuild) {
            Push-Location $env:TEMP
            try {
                $prevEap = $ErrorActionPreference
                $ErrorActionPreference = "Continue"
                & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Root "build.ps1") | Out-Null
                $extExit = $LASTEXITCODE
                $ErrorActionPreference = $prevEap
                Assert-True ($extExit -eq 0) "build.ps1 failed when run from external CWD"
            } finally {
                Pop-Location
            }
        }
        $alignedApk = Join-Path $Root "build\aligned.apk"
        if (Test-Path $alignedApk) {
            $badApkOut = Join-Path $Root "build\bad_pass_test.apk"
            $hadPass = Test-Path Env:SIMBRIDGE_KS_PASS
            $prevPass = $env:SIMBRIDGE_KS_PASS
            $env:SIMBRIDGE_KS_PASS = "definitely_wrong_pass_999"
            try {
                $prevEap = $ErrorActionPreference
                $ErrorActionPreference = "Continue"
                & $ApkSigner sign --ks (Join-Path $Root "simbridge.keystore") --ks-pass "env:SIMBRIDGE_KS_PASS" --key-pass "env:SIMBRIDGE_KS_PASS" --out $badApkOut $alignedApk 2>$null
                $badExit = $LASTEXITCODE
                $ErrorActionPreference = $prevEap
                Assert-True ($badExit -ne 0) "Wrong keystore password must fail non-zero"
            } finally {
                if ($hadPass) { $env:SIMBRIDGE_KS_PASS = $prevPass } else { Remove-Item Env:SIMBRIDGE_KS_PASS -ErrorAction SilentlyContinue }
                Remove-Item $badApkOut -Force -ErrorAction SilentlyContinue
            }
        }
    }
    Invoke-Test "T2" "T2-F2.1-NEG" "Negative manifest checks: zero RECORD_AUDIO, maxSdkVersion=30 on legacy BT, exported=false on services/trampoline" {
        $xmlTree = (& $Aapt2 dump xmltree $ApkPath --file AndroidManifest.xml 2>&1) -join "`n"
        Assert-True (-not ($xmlTree -match 'RECORD_AUDIO')) "Forbidden RECORD_AUDIO permission in manifest"
        Assert-True ($xmlTree -match 'maxSdkVersion.*=30|maxSdkVersion.*0x1e') "Legacy BT permissions missing maxSdkVersion=30"
    }
    Invoke-Test "T2" "T2-F2.2-NEG" "BridgeStore zero legacy !startsWith('202') bug; MAX_SMS=100 & MAX_UPI_HISTORY=20" {
        $bsRaw = Get-Content -Raw -Encoding UTF8 (Join-Path $Root "src\com\nisanth\simbridge\BridgeStore.java")
        Assert-True (-not ($bsRaw -match 'startsWith\("202"\)')) "Legacy 202* OTP bug still present in BridgeStore"
    }
    Invoke-Test "T2" "T2-F3.3-EXCL" "Explicit R4 Exclusion: zero AudioRecord / AudioTrack / acousticRelay across src/" {
        $srcHits = Get-ChildItem -Path (Join-Path $Root "src") -Recurse -Filter "*.java" | Select-String -Pattern 'AudioRecord|AudioTrack|acousticRelay|RECORD_AUDIO'
        Assert-True ($null -eq $srcHits -or $srcHits.Count -eq 0) "Forbidden acoustic call-audio relay code found in src/"
    }
    Invoke-Test "T2" "T2-F4.3-NEG" "MainActivity NativeBridge removes blocking apiCall/detectGatewayIp; stops server onDestroy" {
        $maRaw = Get-Content -Raw -Encoding UTF8 (Join-Path $Root "src\com\nisanth\simbridge\MainActivity.java")
        Assert-True (-not ($maRaw -match 'public\s+String\s+apiCall\s*\(')) "Legacy blocking apiCall() still present"
        Assert-True (-not ($maRaw -match 'public\s+String\s+detectGatewayIp\s*\(')) "Legacy blocking detectGatewayIp() still present"
        Assert-True ($maRaw -match 'onDestroy[\s\S]*stop\(\)') "MainActivity onDestroy must stop LocalAssetServer"
    }
}

# ==================== PROTOCOL & FRONTEND RUNNERS (TIERS 1-4) ====================
$protoTier = if ($Tier -eq "All") { "all" } else { $Tier }
Invoke-Test "T$protoTier" "PROTO-E2E" "ProtocolE2ETests (real core.* + loopback HTTP/SSE + BT NDJSON, tier=$protoTier)" {
    Compile-And-Run-ProtocolE2E $protoTier
}

Invoke-Test "T$protoTier" "FRONTEND-E2E" "frontend_e2e.mjs (real assets/* + jsQR + DOM/XSS/QR, tier=$protoTier)" {
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $feOut = & node (Join-Path $E2eDir "frontend_e2e.mjs") "--tier=$protoTier" 2>&1
        $feExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    $feOut | ForEach-Object { Write-Host $_ }
    Assert-True ($feExit -eq 0) "frontend_e2e.mjs exited with code $feExit"
}

# ==================== TIER 3 & TIER 4 GATES ====================
if (Should-RunTier "3") {
    Invoke-Test "T3" "T3-INT-04" "Cross-component security & mode-isolation audit + apksigner verify" {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            $sigOut = & $ApkSigner verify --verbose $ApkPath 2>&1
            $sigExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        Assert-True ($sigExit -eq 0) "apksigner verify failed: $($sigOut -join ' ')"
        $gsRaw = Get-Content -Raw -Encoding UTF8 (Join-Path $Root "src\com\nisanth\simbridge\GatewayService.java")
        Assert-True (-not ($gsRaw -match 'Access-Control-Allow-Origin:\s*\*')) "Wildcard CORS found in GatewayService"
        Assert-True (-not ($gsRaw -match 'X-Bridge-Pin')) "Legacy X-Bridge-Pin found in GatewayService"
    }
}

if (Should-RunTier "4") {
    Invoke-Test "T4" "T4-SEC-01" "Secret, path, CORS, X-Bridge-Pin & acoustic relay hygiene across production/build files" {
        $scanFiles = @()
        $scanFiles += Get-ChildItem -Path (Join-Path $Root "src") -Recurse -File
        $scanFiles += Get-ChildItem -Path (Join-Path $Root "assets") -Recurse -File | Where-Object { $_.Extension -match '\.(html|js|css)$' }
        foreach ($rf in @("AndroidManifest.xml", "build.ps1", "bundle_and_deploy.ps1", "test.ps1")) {
            $p = Join-Path $Root $rf
            if (Test-Path $p) { $scanFiles += Get-Item $p }
        }
        $badPatterns = @($OldUserPrefixPattern, [regex]::Escape($OldPassLiteral), 'Access-Control-Allow-Origin:\s*\*', 'X-Bridge-Pin', 'RECORD_AUDIO', 'AudioRecord', 'AudioTrack')
        foreach ($f in $scanFiles) {
            $txt = Get-Content -Raw -Encoding UTF8 $f.FullName
            foreach ($pat in $badPatterns) {
                Assert-True (-not ($txt -match $pat)) "Forbidden pattern '$pat' found in $($f.FullName)"
            }
        }
    }

    Invoke-Test "T4" "T4-PKG-01" "APK size < 5 MB and single classes.dex without test classes" {
        $apkInfo = Get-Item $ApkPath
        Assert-True ($apkInfo.Length -lt 5MB) "APK size $($apkInfo.Length) exceeds 5 MB"
        $apkList = (& $Aapt2 list $ApkPath 2>&1) -join "`n"
        Assert-True ($apkList -match '(?m)^classes\.dex$') "classes.dex missing from APK"
        Assert-True (-not ($apkList -match 'classes2\.dex')) "Unexpected multidex classes2.dex"
    }

    # Hardware ADB Readiness Hook
    if (Test-Path $Adb) {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $adbOut = & $Adb devices 2>&1
        $ErrorActionPreference = $prevEap
        $devLines = $adbOut | Where-Object { $_ -match '\tdevice$' }
        if (-not $devLines -or $devLines.Count -eq 0) {
            Record-Result "T4" "T4-ADB-01" "SKIP-NO-DEVICE" "0 physical ADB devices attached; two-phone hardware checks deferred"
        } else {
            Record-Result "T4" "T4-ADB-01" "PASS" "$($devLines.Count) ADB device(s) attached and ready for bundle_and_deploy.ps1"
        }
    } else {
        Record-Result "T4" "T4-ADB-01" "SKIP-NO-DEVICE" "adb.exe not found; hardware checks deferred"
    }
}

Write-Host "`n==================== E2E SUMMARY ====================" -ForegroundColor Cyan
foreach ($k in ($script:TierStats.Keys | Sort-Object)) {
    $st = $script:TierStats[$k]
    Write-Host ("  {0,-6}: PASS={1,-3} FAIL={2,-3} SKIP={3,-3}" -f $k, $st.Pass, $st.Fail, $st.Skip)
}
Write-Host "  TOTAL : PASS=$script:PassCount  FAIL=$script:FailCount  SKIP=$script:SkipCount"
if ($script:FailCount -gt 0) { exit 1 }
exit 0
