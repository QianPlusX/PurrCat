# PurrCat Windows 一键启动脚本（自动后台托盘驻留 + 零轮询 USB 手机自动识别）
param(
    [string]$BindHost = "127.0.0.1",
    [int]$Port = 29840,
    [ValidateSet("observe", "operate", "admin")]
    [string]$Permission = "operate",
    [string]$Relay = "",
    [string]$RelaySecret = "",
    [string]$AdbDevice = "",
    [switch]$SkipAdbReverse,
    [switch]$InstallAutostart,
    [switch]$BackgroundTray
)

[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path

if ($InstallAutostart) {
    $installer = Join-Path $scriptDir "install-windows.ps1"
    $instArgs = @("-BindHost", $BindHost, "-Port", "$Port", "-Permission", $Permission)
    if ($Relay) { $instArgs += @("-Relay", $Relay) }
    if ($RelaySecret) { $instArgs += @("-RelaySecret", $RelaySecret) }
    & $installer @instArgs
    exit $LASTEXITCODE
}

# 若同目录或 ~/.galiais-pc-agent/bin 已有原生 Go 单文件代理，优先使用原生版（自带 Win32 托盘与 USB 自动识别）
$nativeCandidates = @(
    (Join-Path $scriptDir "galiais-desktop.exe"),
    (Join-Path $HOME ".galiais-pc-agent\bin\galiais-desktop.exe")
)
$nativeExe = $nativeCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if ($nativeExe) {
    $goArgs = @("--host", $BindHost, "--port", "$Port", "--permission", $Permission)
    if ($Relay) { $goArgs += @("--relay", $Relay) }
    if ($RelaySecret) { $goArgs += @("--relay-secret", $RelaySecret) }
    if ($SkipAdbReverse) { $goArgs += "--no-usb-watch" }
    if ($BackgroundTray) { $goArgs += "--background" }
    & $nativeExe @goArgs
    exit $LASTEXITCODE
}

$agentScript = Join-Path $scriptDir "galiais-pc-agent.mjs"
if (-not $SkipAdbReverse) {
    $adb = Get-Command adb -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
    if (-not $adb -and $env:LOCALAPPDATA) {
        $sdkAdb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
        if (Test-Path $sdkAdb) { $adb = $sdkAdb }
    }
    if (-not $adb -and (Test-Path "E:\WorkSpace\android_sdk\platform-tools\adb.exe")) {
        $adb = "E:\WorkSpace\android_sdk\platform-tools\adb.exe"
    }
    if ($adb) {
        $devArgs = if ($AdbDevice) { @("-s", $AdbDevice) } else { @() }
        & $adb @devArgs reverse "tcp:$Port" "tcp:$Port" 2>$null
        if ($LASTEXITCODE -eq 0) {
            Write-Host "[USB] 已建立 adb reverse tcp:$Port -> tcp:$Port，手机可连接 127.0.0.1:$Port" -ForegroundColor Green
        }
    }
}

$nodeArgs = @($agentScript, "--host", $BindHost, "--port", "$Port", "--permission", $Permission)
if ($Relay) { $nodeArgs += @("--relay", $Relay) }
if ($RelaySecret) { $nodeArgs += @("--relay-secret", $RelaySecret) }
if ($SkipAdbReverse) { $nodeArgs += "--no-usb-watch" }

if ($BackgroundTray) {
    Start-Process -FilePath (Get-Command node).Source -ArgumentList $nodeArgs -WindowStyle Hidden
    Write-Host "PurrCat 电脑代理已在后台启动，端口为 $Port。" -ForegroundColor Green
} else {
    & node @nodeArgs
}
