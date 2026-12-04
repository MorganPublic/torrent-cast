# Builds Torrent Cast with the Java that comes with Android Studio.
#   .\build.ps1                  the debug APK (app\build\outputs\apk\debug)
#   .\build.ps1 testDebugUnitTest
param([Parameter(ValueFromRemainingArguments = $true)][string[]]$Tasks = @("assembleDebug"))

if (-not $env:JAVA_HOME) {
    $studioJava = "C:\Program Files\Android\Android Studio\jbr"
    if (Test-Path $studioJava) { $env:JAVA_HOME = $studioJava }
}
Push-Location $PSScriptRoot
try {
    & .\gradlew.bat --console=plain @Tasks
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
