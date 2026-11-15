$ErrorActionPreference = "Continue"

$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path -LiteralPath $adb)) {
    throw "adb not found: $adb"
}

$outputDir = Join-Path $PSScriptRoot "device-logs"
New-Item -ItemType Directory -Force -Path $outputDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"

& $adb devices -l | Tee-Object -FilePath (Join-Path $outputDir "devices-$stamp.txt")
& $adb logcat -d -s YY-CAR YY-SPEED YY-FOCUS YY-DEBUG YY-QUEUE YY-SKIP |
    Set-Content -Encoding UTF8 (Join-Path $outputDir "diag-$stamp.log")
& $adb logcat -d -b crash |
    Set-Content -Encoding UTF8 (Join-Path $outputDir "crash-$stamp.log")
& $adb shell run-as com.yinyue.player ls -l /data/data/com.yinyue.player/files/crash_last.txt 2>&1 |
    Set-Content -Encoding UTF8 (Join-Path $outputDir "crash-file-$stamp.txt")
$ErrorActionPreference = "Stop"

Write-Host "Logs saved to $outputDir"
