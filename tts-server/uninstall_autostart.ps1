﻿# 停止并移除 TTS 服务端的自启动计划任务，同时结束正在运行的进程。
# 用法：powershell -ExecutionPolicy Bypass -File .\uninstall_autostart.ps1

param(
    [string]$TaskName = "TtsServer"
)

$ErrorActionPreference = "Continue"

if (Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue) {
    Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
    Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false
    Write-Host "计划任务已移除：$TaskName"
} else {
    Write-Host "计划任务不存在：$TaskName"
}

Get-CimInstance Win32_Process -Filter "Name='pythonw.exe'" |
    Where-Object { $_.CommandLine -like "*tts_server.py*" } |
    ForEach-Object {
        Stop-Process -Id $_.ProcessId -Force
        Write-Host "已结束进程 PID=$($_.ProcessId)"
    }

Write-Host "完成"
