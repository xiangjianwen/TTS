﻿# 注册“登录时自动隐藏启动 TTS 服务端”的计划任务，并额外添加防火墙入站规则。
# 用法（在 server 目录下右键“使用 PowerShell 运行”，或执行）：
#   powershell -ExecutionPolicy Bypass -File .\install_autostart.ps1

param(
    [string]$TaskName = "TtsServer"
)

$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

# 1. 决定启动方式：优先托盘版 exe（免安装、无窗口），其次托盘版源码
$exe = Join-Path $here "dist\TtsServer.exe"
$trayScript = Join-Path $here "tray_server.py"
$serverScript = Join-Path $here "tts_server.py"

if (Test-Path $exe) {
    $execute = $exe
    $arguments = ""
    $workDir = Split-Path -Parent $exe
    Write-Host "启动方式：托盘版 exe（无窗口）"
} elseif (Test-Path $trayScript) {
    $execute = (Get-Command pythonw.exe -ErrorAction SilentlyContinue).Source
    if (-not $execute) { throw "未找到 pythonw.exe，请先安装 Python 3 并勾选 Add to PATH" }
    $arguments = '"' + $trayScript + '"'
    $workDir = $here
    Write-Host "启动方式：托盘版源码 pythonw"
    Write-Host "== 检查依赖 pywin32 / pystray =="
    & python.exe -c "import win32com.client, pystray" 2>$null
    if ($LASTEXITCODE -ne 0) {
        & python.exe -m pip install --no-warn-script-location pywin32 pystray pillow
        if ($LASTEXITCODE -ne 0) { throw "依赖安装失败，请手动执行: pip install pywin32 pystray pillow" }
    }
} else {
    throw "未找到 TtsServer.exe 或 tray_server.py，请把 server 目录完整拷贝过来"
}

# 2. 注册计划任务：当前用户登录时触发，可正常使用声卡
$action = New-ScheduledTaskAction -Execute $execute -Argument $arguments -WorkingDirectory $workDir
$trigger = New-ScheduledTaskTrigger -AtLogOn
$settings = New-ScheduledTaskSettingsSet `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -StartWhenAvailable `
    -ExecutionTimeLimit ([TimeSpan]::Zero) `
    -MultipleInstances IgnoreNew `
    -RestartCount 3 `
    -RestartInterval (New-TimeSpan -Minutes 1)

Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger `
    -Settings $settings -Description "TTS 文字转语音播放服务端" -Force | Out-Null
Write-Host "计划任务已注册：$TaskName（登录后自动隐藏启动）"

# 3. 添加防火墙入站规则
$configPath = Join-Path $workDir "config.json"
if (-not (Test-Path $configPath)) {
    # exe 首次运行才会生成 config.json，这里先按默认端口 8765 放行
    $port = 8765
} else {
    $port = [int]((Get-Content $configPath -Raw | ConvertFrom-Json).port)
}
try {
    $ruleName = "TTS Server TCP $port"
    if (-not (Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue)) {
        New-NetFirewallRule -DisplayName $ruleName -Direction Inbound -Action Allow `
            -Protocol TCP -LocalPort $port -Profile Any | Out-Null
        Write-Host "已添加防火墙入站规则：TCP $port"
    } else {
        Write-Host "防火墙规则已存在：TCP $port"
    }
} catch {
    Write-Host "添加防火墙规则失败（需要管理员权限）：$($_.Exception.Message)"
    Write-Host "请以管理员身份执行下面命令："
    Write-Host "  New-NetFirewallRule -DisplayName 'TTS Server' -Direction Inbound -Action Allow -Protocol TCP -LocalPort <端口>"
}

# 4. 立即启动
Start-ScheduledTask -TaskName $TaskName
Start-Sleep -Seconds 2
$conn = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
if ($conn) {
    Write-Host "服务端已启动，正在监听端口 $port"
} else {
    Write-Host "未检测到监听端口，请查看日志：$(Join-Path $workDir 'logs\server.log')"
}
