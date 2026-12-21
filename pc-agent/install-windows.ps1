# PurrCat Windows 一键安装与后台托盘驻留脚本.
# 功能：安装开机自启 + 无窗口后台驻留 + 系统托盘最小化图标 + 插上运行 PurrCat 的手机自动识别.
# 用法：powershell -ExecutionPolicy Bypass -File pc-agent\install-windows.ps1 [-BindHost 0.0.0.0] [-Port 29840] [-Permission operate] [-Uninstall]
param(
    [string]$BindHost = "0.0.0.0",
    [int]$Port = 29840,
    [ValidateSet("observe", "operate", "admin")]
    [string]$Permission = "operate",
    [string]$Relay = "",
    [string]$RelaySecret = "",
    [switch]$AutoTls,
    [switch]$Uninstall
)

[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$installRoot = Join-Path $HOME ".galiais-pc-agent"
$binDir = Join-Path $installRoot "bin"
$nativeTarget = Join-Path $binDir "galiais-desktop.exe"
$trayPs1Path = Join-Path $binDir "galiais-node-tray.ps1"
$taskName = "GaliaisDesktopAgent"
$runRegPath = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"

function Find-NativeExe {
    $candidates = @(
        (Join-Path $scriptDir "galiais-desktop.exe"),
        (Join-Path $scriptDir "galiais-desktop-windows-amd64.exe"),
        (Join-Path $scriptDir "galiais-desktop-windows-arm64.exe"),
        $nativeTarget
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { return (Resolve-Path $c).Path }
    }
    return $null
}

if ($Uninstall) {
    Write-Host "正在停止 PurrCat 电脑代理并卸载开机自启..." -ForegroundColor Yellow
    if (Test-Path $nativeTarget) {
        & $nativeTarget --uninstall-service 2>$null
    }
    schtasks.exe /End /TN $taskName 2>$null | Out-Null
    schtasks.exe /Delete /TN $taskName /F 2>$null | Out-Null
    schtasks.exe /End /TN "GaliaisPcAgent" 2>$null | Out-Null
    schtasks.exe /Delete /TN "GaliaisPcAgent" /F 2>$null | Out-Null
    Remove-ItemProperty -Path $runRegPath -Name $taskName -ErrorAction SilentlyContinue
    Remove-ItemProperty -Path $runRegPath -Name "GaliaisPcAgent" -ErrorAction SilentlyContinue
    Stop-Process -Name "galiais-desktop" -Force -ErrorAction SilentlyContinue
    Write-Host "已卸载 PurrCat 电脑代理开机自启并停止后台进程." -ForegroundColor Green
    exit 0
}

New-Item -ItemType Directory -Force -Path $binDir | Out-Null

# 1. 优先使用 Go 原生单文件代理 (内置原生 Win32 托盘、无黑框后台驻留、零轮询 USB 自动识别).
$foundNative = Find-NativeExe
if ($foundNative) {
    if ($foundNative -ne $nativeTarget) {
        Stop-Process -Name "galiais-desktop" -Force -ErrorAction SilentlyContinue
        Start-Sleep -Milliseconds 300
        Copy-Item -Path $foundNative -Destination $nativeTarget -Force
    }
    $argsList = @("--host", $BindHost, "--port", "$Port", "--permission", $Permission)
    if ($AutoTls) { $argsList += "--auto-tls" }
    if ($Relay) { $argsList += @("--relay", $Relay) }
    if ($RelaySecret) { $argsList += @("--relay-secret", $RelaySecret) }
    $argsList += "--install"
    Write-Host "正在安装 PurrCat 电脑代理，启用开机自启、托盘驻留和 USB 自动识别…" -ForegroundColor Cyan
    & $nativeTarget @argsList | Out-Host
    Write-Host "安装完成! 可在任务栏右下角托盘图标右键复制配对令牌/JSON 或管理急停/开机自启." -ForegroundColor Green
    exit 0
}

# 2. 若未提供原生 exe，则为 Node 代理生成内置 WinForms 系统托盘驻留宿主 + 开机自启.
$nodeCmd = Get-Command node -ErrorAction SilentlyContinue
if (-not $nodeCmd) {
    throw "未找到 galiais-desktop.exe，也未检测到 Node.js. 请先在手机「电脑操控 -> 构建部署」编译原生 exe 或安装 Node.js 18+."
}
$agentScript = Join-Path $scriptDir "galiais-pc-agent.mjs"
if (-not (Test-Path $agentScript)) {
    throw "未找到 $agentScript"
}

# 安全地预写 config.json (密钥不出现在命令行参数中).
$cfgPath = Join-Path $installRoot "config.json"
$cfgObj = @{}
if (Test-Path $cfgPath) {
    $raw = [IO.File]::ReadAllText($cfgPath)
    if (-not $raw.TrimStart().StartsWith('{')) { throw "config.json 必须是 JSON 对象" }
    $saved = ConvertFrom-Json -InputObject $raw -ErrorAction Stop
    foreach ($property in $saved.PSObject.Properties) { $cfgObj[$property.Name] = $property.Value }
}
$cfgObj["host"] = $BindHost
$cfgObj["port"] = $Port
$cfgObj["permissionLevel"] = $Permission
if ($Relay) { $cfgObj["relayUrl"] = $Relay }
if ($RelaySecret) { $cfgObj["relaySecret"] = $RelaySecret }
$tmp = "$cfgPath.$([guid]::NewGuid()).tmp"
try {
    [IO.File]::WriteAllText($tmp, ($cfgObj | ConvertTo-Json -Depth 100), (New-Object System.Text.UTF8Encoding($false)))
    if ([IO.File]::Exists($cfgPath)) { [IO.File]::Replace($tmp, $cfgPath, [System.Management.Automation.Language.NullString]::Value) }
    else { [IO.File]::Move($tmp, $cfgPath) }
} finally { [IO.File]::Delete($tmp) }

$trayHostCode = @'
param([string]$NodeExe, [string]$AgentPath, [string]$BindHost, [int]$Port, [string]$Permission, [string]$Relay = "")
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$cfgDir = Join-Path $HOME ".galiais-pc-agent"
$stopFile = Join-Path $cfgDir "STOP"
$logFile = Join-Path $cfgDir "agent.log"

$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = $NodeExe
$argStr = "`"$AgentPath`" --host $BindHost --port $Port --permission $Permission"
if ($Relay) { $argStr += " --relay `"$Relay`"" }
$psi.Arguments = $argStr
$psi.UseShellExecute = $false
$psi.CreateNoWindow = $true
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
$proc = [System.Diagnostics.Process]::Start($psi)

$tray = New-Object System.Windows.Forms.NotifyIcon
$tray.Icon = [System.Drawing.SystemIcons]::Application
$tray.Text = "PurrCat 电脑代理 · 在线 · 端口 $Port · USB 自动识别"
$tray.Visible = $true

$menu = New-Object System.Windows.Forms.ContextMenuStrip
$itemStatus = $menu.Items.Add("PurrCat 电脑代理 · 监听 $BindHost`:$Port")
$itemStatus.Enabled = $false
$menu.Items.Add("-") | Out-Null

$itemCopy = $menu.Items.Add("复制配对 JSON")
$itemCopy.Add_Click({
    try {
        $cfg = Get-Content (Join-Path $cfgDir "config.json") -Raw | ConvertFrom-Json
        $h = $env:COMPUTERNAME
        $pair = @{
            action = "add"
            id = ($h.ToLower() -replace '[^a-z0-9-]+','-')
            name = $h
            transport = $(if ($BindHost -eq "127.0.0.1") { "usb" } else { "lan" })
            address = $(if ($BindHost -eq "127.0.0.1") { "127.0.0.1" } else { (Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" } | Select-Object -First 1 -ExpandProperty IPAddress) })
            port = $Port
            permissionLevel = $Permission
            token = $cfg.token
        } | ConvertTo-Json -Compress
        [System.Windows.Forms.Clipboard]::SetText($pair)
        $tray.ShowBalloonTip(2500, "PurrCat 电脑代理", "已复制配对 JSON，请在手机端粘贴配对.", [System.Windows.Forms.ToolTipIcon]::Info)
    } catch {}
})

$itemStop = $menu.Items.Add("急停与恢复")
$itemStop.Add_Click({
    if (Test-Path $stopFile) {
        Remove-Item $stopFile -Force -ErrorAction SilentlyContinue
        $tray.ShowBalloonTip(2000, "PurrCat 电脑代理", "已解除急停保护.", [System.Windows.Forms.ToolTipIcon]::Info)
    } else {
        Set-Content -Path $stopFile -Value "stopped"
        $tray.ShowBalloonTip(2000, "PurrCat 电脑代理", "已开启急停保护，所有远程控制已拦截.", [System.Windows.Forms.ToolTipIcon]::Warning)
    }
})

$itemDir = $menu.Items.Add("打开配置与日志目录")
$itemDir.Add_Click({ Start-Process explorer.exe $cfgDir })

$menu.Items.Add("-") | Out-Null
$itemQuit = $menu.Items.Add("停止并退出 PurrCat 电脑代理")
$itemQuit.Add_Click({
    try { if (-not $proc.HasExited) { $proc.Kill() } } catch {}
    $tray.Visible = $false
    $tray.Dispose()
    [System.Windows.Forms.Application]::Exit()
})

$tray.ContextMenuStrip = $menu
$tray.ShowBalloonTip(2500, "PurrCat 电脑代理已驻留", "代理已在端口 $Port 运行。通过 USB 连接手机后将自动识别。", [System.Windows.Forms.ToolTipIcon]::Info)
[System.Windows.Forms.Application]::Run()
'@

Set-Content -Path $trayPs1Path -Value $trayHostCode -Encoding UTF8

$psExe = (Get-Command powershell.exe).Source
$trayArgs = "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$trayPs1Path`" -NodeExe `"$($nodeCmd.Source)`" -AgentPath `"$agentScript`" -BindHost `"$BindHost`" -Port $Port -Permission `"$Permission`""
if ($Relay) { $trayArgs += " -Relay `"$Relay`"" }

$xml = @"
<?xml version="1.0" encoding="UTF-8"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <Triggers><LogonTrigger><Enabled>true</Enabled></LogonTrigger></Triggers>
  <Principals><Principal id="Author"><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <StartWhenAvailable>true</StartWhenAvailable>
    <Enabled>true</Enabled>
    <Hidden>true</Hidden>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <RestartOnFailure><Interval>PT1M</Interval><Count>3</Count></RestartOnFailure>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>$([System.Security.SecurityElement]::Escape($psExe))</Command>
      <Arguments>$([System.Security.SecurityElement]::Escape($trayArgs))</Arguments>
      <WorkingDirectory>$([System.Security.SecurityElement]::Escape($scriptDir))</WorkingDirectory>
    </Exec>
  </Actions>
</Task>
"@
$tmpXml = Join-Path $env:TEMP "galiais-tray-task.xml"
Set-Content -Path $tmpXml -Value $xml -Encoding UTF8
schtasks.exe /Create /TN $taskName /XML $tmpXml /F 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    Set-ItemProperty -Path $runRegPath -Name $taskName -Value "`"$psExe`" $trayArgs"
}
Remove-Item $tmpXml -Force -ErrorAction SilentlyContinue

Start-Process -FilePath $psExe -ArgumentList $trayArgs -WindowStyle Hidden
Write-Host "已启用开机自启，代理已在端口 $Port 运行。通过 USB 连接手机后将自动识别。" -ForegroundColor Green
