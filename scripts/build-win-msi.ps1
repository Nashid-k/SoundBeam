$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectDir = Split-Path -Parent $ScriptDir
Set-Location $ProjectDir

Write-Host "==> Compiling Windows WASAPI loopback audio helper..."
$CscPaths = @(
  "$env:SystemRoot\Microsoft.NET\Framework64\v4.0.30319\csc.exe",
  "$env:SystemRoot\Microsoft.NET\Framework\v4.0.30319\csc.exe"
)
$CscExe = $CscPaths | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $CscExe) {
  throw "Could not find .NET Framework csc.exe to compile WasapiLoopback.cs"
}
& $CscExe /nologo /optimize+ "/out:$ProjectDir\desktop\win\WasapiLoopback.exe" "$ProjectDir\desktop\win\WasapiLoopback.cs"
if ($LASTEXITCODE -ne 0) { throw "Failed to compile WasapiLoopback.exe" }

$ApkPath = Join-Path $ProjectDir "android\app\build\outputs\apk\debug\app-debug.apk"
if (-not (Test-Path $ApkPath)) {
  Write-Host "==> Building Android APK first..."
  if (-not $env:JAVA_HOME -and (Test-Path "D:\Dev\jdk-21")) { $env:JAVA_HOME = "D:\Dev\jdk-21" }
  if (-not $env:ANDROID_HOME -and (Test-Path "D:\Dev\android-sdk")) {
    $env:ANDROID_HOME = "D:\Dev\android-sdk"
    $env:ANDROID_SDK_ROOT = "D:\Dev\android-sdk"
  }
  & "$ProjectDir\android\gradlew.bat" -p "$ProjectDir\android" assembleDebug
  if ($LASTEXITCODE -ne 0) { throw "Android APK build failed" }
}

Write-Host "==> Packaging SoundBeam Windows MSI installer..."
npx --yes electron-builder@26.8.1 --win msi --x64 --publish never
if ($LASTEXITCODE -ne 0) { throw "electron-builder MSI build failed" }

Write-Host "==> Done! MSI artifacts in $ProjectDir\dist:"
Get-ChildItem "$ProjectDir\dist\*.msi" | Select-Object Name, Length, LastWriteTime
