$ErrorActionPreference = "Stop"

$env:JAVA_HOME = "C:\Users\52249\.jdks\jdk-17.0.20.1+1"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
Set-Location -LiteralPath $PSScriptRoot

& .\gradlew.bat --no-daemon clean --continue assembleDebug
