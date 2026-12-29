# Run after assembling the debug app and its instrumented tests.
[CmdletBinding()]
param([string]$Serial = '127.0.0.1:7555')

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$package = 'io.github.kniv001.apkworkbench'
$apk = Join-Path $root 'app/build/outputs/apk/debug/app-debug.apk'
$tests = Join-Path $root 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
foreach ($file in @($apk, $tests)) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) {
        throw "Missing $file. Run gradlew assembleDebug assembleDebugAndroidTest first."
    }
}

$adb = if ($env:ANDROID_HOME) {
    Join-Path $env:ANDROID_HOME 'platform-tools/adb.exe'
} else {
    (Get-Command adb -CommandType Application).Source
}

function Invoke-TargetAdb {
    $result = & $adb -s $Serial @args
    if ($LASTEXITCODE -ne 0) { throw "ADB failed on $Serial. $result" }
    $result
}

if ($Serial -match '^127\.0\.0\.1:\d+$') {
    & $adb connect $Serial
    if ($LASTEXITCODE -ne 0) { throw "Cannot connect to $Serial" }
}
if ((Invoke-TargetAdb get-state) -ne 'device') { throw "Device $Serial unavailable" }

foreach ($file in @($apk, $tests)) {
    $install = Invoke-TargetAdb install -r $file
    $install
    if (!($install -match '^Success\b')) { throw "Installation failed for $file" }
}

$report = Invoke-TargetAdb shell am instrument -w "$package.test/androidx.test.runner.AndroidJUnitRunner"
$report
if (!($report -match '^OK \([1-9][0-9]* tests?\)')) { throw 'Instrumented tests failed or did not run' }

# Leave the launcher activity open for manual inspection.
$start = Invoke-TargetAdb shell am start -W -S -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$package/.MainActivity"
$start
if (($start -match '^LaunchState:') -and !($start -match '^LaunchState: COLD')) {
    throw 'Expected a cold start'
}
if (!($start -match '^Status: ok') -or !($start -match [regex]::Escape($package))) {
    throw 'Cold start failed'
}
$focus = Invoke-TargetAdb shell dumpsys activity activities |
    Where-Object { $_ -match 'mResumedActivity|topResumedActivity|ResumedActivity:' } |
    Where-Object { $_.Contains("$package/") }
if (!$focus) { throw 'MainActivity did not resume' }
$focus
