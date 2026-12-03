﻿# 前台调试运行（有控制台窗口和实时日志），关闭窗口或 Ctrl+C 即停止。
# 用法：powershell -ExecutionPolicy Bypass -File .\run_foreground.ps1

$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $here
$env:PYTHONIOENCODING = "utf-8"
python tts_server.py
