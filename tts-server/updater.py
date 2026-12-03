# -*- coding: utf-8 -*-
"""服务端自动更新

从 WebDAV（webdav_secret.json 配置，构建时打进 exe）检查 version.json，
发现新版本后下载 TtsServer.exe，校验 sha256，然后写一个 update.cmd：
等旧进程退出 → 备份旧 exe → 替换 → 重新启动。

远端目录结构：
    TtsServer/version.json   {"version": "2.1.1", "file": "TtsServer/TtsServer.exe",
                              "sha256": "...", "size": 60485472, "notes": "..."}
    TtsServer/TtsServer.exe
"""

import base64
import hashlib
import json
import logging
import os
import subprocess
import sys
import threading
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import quote

log = logging.getLogger("tts")

UPDATE_SCRIPT_PREFIX = "update_"
PACKAGE_META = "TtsServer.new.json"
RESULT_FILE = "update_result.json"
# 安装失败后的冷却时间，避免"失败→重启→立刻再试"的循环
APPLY_FAIL_COOLDOWN = 600

# WebDAV 兜底账号；正式使用请通过 webdav_secret.json 或环境变量注入
WEBDAV_URL = "https://your-webdav.example.com/dav/"
WEBDAV_USER = ""
WEBDAV_PASSWORD = ""

# 该文件在构建时被打进 exe（见 TtsServer.spec），运行时从 _MEIPASS 读取
WEBDAV_SECRET = "webdav_secret.json"

# 单线程下载会被服务端限速到几十 KB/s，8 线程可到 2~3 MB/s；再高会返回 503
DOWNLOAD_THREADS = 8
DOWNLOAD_MIN_BYTES = 4 * 1024 * 1024


def _secret_dirs():
    dirs = []
    meipass = getattr(sys, "_MEIPASS", "")
    if meipass:
        dirs.append(meipass)
    if getattr(sys, "frozen", False):
        dirs.append(os.path.dirname(os.path.abspath(sys.executable)))
    dirs.append(os.path.dirname(os.path.abspath(__file__)))
    return dirs


def load_webdav():
    """读取内置或同目录的 webdav_secret.json，缺失时回退到坚果云账号。"""
    for folder in _secret_dirs():
        path = os.path.join(folder, WEBDAV_SECRET)
        try:
            with open(path, "r", encoding="utf-8-sig") as fp:
                data = json.load(fp)
        except Exception:
            continue
        url = str(data.get("url") or "").strip()
        user = str(data.get("user") or "").strip()
        password = str(data.get("password") or "")
        remote_dir = str(data.get("remote_dir") or "TtsServer").strip().strip("/")
        if url and user and password:
            return url, user, password, remote_dir
    return WEBDAV_URL, WEBDAV_USER, WEBDAV_PASSWORD, "TtsServer"


def parse_version(text):
    """把 2.1.0 / v2.1.10 之类转成可比较的元组。"""
    parts = []
    for chunk in str(text or "").strip().lstrip("vV").split("."):
        digits = "".join(ch for ch in chunk if ch.isdigit())
        parts.append(int(digits) if digits else 0)
    return tuple(parts) or (0,)


class Updater(threading.Thread):
    def __init__(self, config, base_dir, app_version, on_before_restart=None):
        super().__init__(daemon=True, name="updater")
        self.config = config
        self.base_dir = base_dir
        self.version = app_version
        self.on_before_restart = on_before_restart
        self.exe_path = os.path.join(base_dir, "TtsServer.exe")
        self.new_path = os.path.join(base_dir, "TtsServer.new.exe")
        self.meta_path = os.path.join(base_dir, PACKAGE_META)
        self.result_path = os.path.join(base_dir, RESULT_FILE)
        self._stop_event = threading.Event()
        self._last_attempt = 0.0
        self._lock = threading.Lock()
        self._applying = False
        self.last_check = ""
        self.last_result = None
        self.last_error = ""

    # ---------- WebDAV ----------
    def _settings(self):
        url, user, password, secret_dir = load_webdav()
        remote_dir = str(self.config.get("update_remote_dir") or secret_dir or "TtsServer").strip().strip("/")
        return url, user, password, remote_dir

    @staticmethod
    def _auth_headers(user="", password=""):
        headers = {"User-Agent": "TtsServer/updater"}
        if user:
            token = base64.b64encode(("%s:%s" % (user, password)).encode("utf-8")).decode("ascii")
            headers["Authorization"] = "Basic " + token
        return headers

    def _fetch(self, url, user="", password="", timeout=60):
        request = urllib.request.Request(url, headers=self._auth_headers(user, password))
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.read()

    def _fetch_range(self, url, user, password, start, end, timeout=120, retries=3):
        headers = self._auth_headers(user, password)
        headers["Range"] = "bytes=%d-%d" % (start, end)
        last = None
        for attempt in range(retries):
            try:
                request = urllib.request.Request(url, headers=headers)
                with urllib.request.urlopen(request, timeout=timeout) as response:
                    if response.status != 206:
                        raise RuntimeError("状态码 %s" % response.status)
                    data = response.read()
                if len(data) != end - start + 1:
                    raise RuntimeError("分片长度异常（%d/%d）" % (len(data), end - start + 1))
                return data
            except Exception as exc:
                last = exc
                if attempt + 1 < retries:
                    time.sleep(1 + attempt)
        raise last

    def _fetch_parallel(self, url, user, password, size):
        """按 Range 分段并发下载，避开单连接限速。"""
        chunk = (size + DOWNLOAD_THREADS - 1) // DOWNLOAD_THREADS
        ranges = []
        for index in range(DOWNLOAD_THREADS):
            start = index * chunk
            if start >= size:
                break
            ranges.append((start, min(start + chunk, size) - 1))
        with ThreadPoolExecutor(max_workers=len(ranges)) as pool:
            parts = list(pool.map(
                lambda item: self._fetch_range(url, user, password, item[0], item[1]),
                ranges,
            ))
        return b"".join(parts)

    @staticmethod
    def _read_json(path):
        try:
            with open(path, "r", encoding="utf-8-sig") as fp:
                data = json.load(fp)
            return data if isinstance(data, dict) else None
        except Exception:
            return None

    @staticmethod
    def _write_json(path, data):
        try:
            tmp = path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fp:
                json.dump(data, fp, ensure_ascii=False, indent=2)
            os.replace(tmp, path)
            return True
        except Exception:
            log.exception("写入 %s 失败", os.path.basename(path))
            return False

    def _apply_fail(self, message):
        with self._lock:
            self.last_error = message
            self._applying = False
        log.warning(message)
        return {"ok": False, "error": message}

    def _recent_failure(self):
        """上次安装失败是否还在冷却期内。"""
        result = self._read_json(self.result_path)
        if not result or result.get("ok"):
            return False
        try:
            when = time.mktime(time.strptime(str(result.get("time") or ""),
                                            "%Y-%m-%d %H:%M:%S"))
        except (TypeError, ValueError):
            return False
        return time.time() - when < APPLY_FAIL_COOLDOWN

    def _cleanup_package(self):
        """版本已是最新或安装成功时，清掉残留的下载包与元数据。"""
        for path in (self.new_path, self.meta_path):
            try:
                if os.path.exists(path):
                    os.remove(path)
                    log.info("已清理残留文件 %s", os.path.basename(path))
            except Exception:
                pass

    # ---------- 检查 / 下载 ----------
    def check(self, download=False):
        url, user, password, remote_dir = self._settings()
        now = time.strftime("%Y-%m-%d %H:%M:%S")
        with self._lock:
            self.last_check = now
        if not url:
            return self._finish(False, "未配置更新 WebDAV 地址")
        meta_url = url.rstrip("/") + "/" + quote(remote_dir + "/version.json")
        try:
            meta = json.loads(self._fetch(meta_url, user, password, 30).decode("utf-8"))
        except Exception as exc:
            return self._finish(False, "检查更新失败：%s" % exc)

        remote_version = str(meta.get("version") or "")
        available = parse_version(remote_version) > parse_version(self.version)
        result = {
            "ok": True,
            "current": self.version,
            "remote": remote_version,
            "available": available,
            "notes": str(meta.get("notes") or ""),
            "downloaded": False,
        }
        if not available:
            # 已是最新版本，清掉上次失败留下的下载包，避免目录里一直挂着 new.exe
            self._cleanup_package()
            return self._finish(True, "", result)

        if download:
            file_rel = str(meta.get("file") or (remote_dir + "/TtsServer.exe")).lstrip("/")
            file_url = url.rstrip("/") + "/" + quote(file_rel)
            size = int(meta.get("size") or 0)
            expected = str(meta.get("sha256") or "").strip().lower()
            local_meta = self._read_json(self.meta_path) or {}
            reused = False
            # 上次已下载但安装失败时直接复用，不再重复下载 18MB
            if (os.path.exists(self.new_path)
                    and str(local_meta.get("version") or "") == remote_version
                    and (not expected
                         or str(local_meta.get("sha256") or "").lower() == expected)):
                try:
                    with open(self.new_path, "rb") as fp:
                        local_hash = hashlib.sha256(fp.read()).hexdigest()
                except Exception:
                    local_hash = ""
                if local_hash and (not expected or local_hash == expected):
                    reused = True
                    result["downloaded"] = True
                    log.info("复用已下载的更新包 %s", remote_version)
            if not reused:
                data = None
                if size >= DOWNLOAD_MIN_BYTES:
                    try:
                        data = self._fetch_parallel(file_url, user, password, size)
                    except Exception as exc:
                        log.warning("分段下载失败，回退单线程：%s", exc)
                if data is None:
                    try:
                        data = self._fetch(file_url, user, password, 600)
                    except Exception as exc:
                        return self._finish(False, "下载更新包失败：%s" % exc, result)
                actual = hashlib.sha256(data).hexdigest()
                if expected and expected != actual:
                    return self._finish(False, "更新包校验失败（sha256 不一致）", result)
                if len(data) < 1024 * 1024:
                    return self._finish(False, "更新包大小异常（%d 字节）" % len(data), result)
                try:
                    tmp = self.new_path + ".tmp"
                    with open(tmp, "wb") as fp:
                        fp.write(data)
                    os.replace(tmp, self.new_path)
                except Exception as exc:
                    return self._finish(False, "保存更新包失败：%s" % exc, result)
                self._write_json(self.meta_path, {
                    "version": remote_version,
                    "sha256": actual,
                    "size": len(data),
                })
                result["downloaded"] = True
                log.info("已下载新版本 %s（%d 字节）", remote_version, len(data))
        return self._finish(True, "", result)

    def _finish(self, ok, error, result=None):
        with self._lock:
            self.last_error = error if not ok else ""
            self.last_result = result if result is not None else {"ok": ok, "error": error}
        if not ok:
            log.warning(error)
        return {"ok": ok, "error": error, "result": result or {}}

    def status(self):
        package_meta = self._read_json(self.meta_path) or {}
        last_apply = self._read_json(self.result_path)
        with self._lock:
            return {
                "ok": True,
                "version": self.version,
                "enabled": bool(self.config.get("update_enabled", False)),
                "auto_install": bool(self.config.get("update_auto_install", True)),
                "interval": self.config.get("update_check_interval"),
                "last_check": self.last_check,
                "last_error": self.last_error,
                "last_result": self.last_result,
                "last_apply": last_apply,
                "applying": self._applying,
                "package_ready": os.path.exists(self.new_path),
                "package_version": str(package_meta.get("version") or ""),
            }

    # ---------- 应用更新 ----------
    def apply(self):
        if not getattr(sys, "frozen", False):
            return self._apply_fail("当前是源码运行，无法自动替换 exe")
        if not os.path.exists(self.new_path):
            return self._apply_fail("尚未下载更新包，请先检查更新")
        with self._lock:
            if self._applying:
                return {"ok": False, "error": "更新正在进行中"}
            self._applying = True

        try:
            port = int(self.config.get("port") or 8765)
        except (TypeError, ValueError):
            port = 8765
        package_meta = self._read_json(self.meta_path) or {}
        target_version = str(package_meta.get("version") or "")
        expected = str(package_meta.get("sha256") or "").strip().lower()
        script = os.path.join(
            self.base_dir,
            UPDATE_SCRIPT_PREFIX + time.strftime("%Y%m%d_%H%M%S") + ".ps1",
        )

        content = "\n".join([
            "$ErrorActionPreference = 'SilentlyContinue'",
            "$self = $MyInvocation.MyCommand.Path",
            "$dir = Split-Path -Parent $self",
            "$log = Join-Path $dir 'update.log'",
            "$exe = Join-Path $dir 'TtsServer.exe'",
            "$new = Join-Path $dir 'TtsServer.new.exe'",
            "$meta = Join-Path $dir 'TtsServer.new.json'",
            "$resultFile = Join-Path $dir 'update_result.json'",
            "function Write-Log($msg) { Add-Content -LiteralPath $log -Value ((Get-Date -Format 'yyyy-MM-dd HH:mm:ss') + ' ' + $msg) }",
            "function Write-Result($ok, $msg) {",
            "  $obj = [ordered]@{ ok = $ok; message = $msg; version = '%s'; time = (Get-Date -Format 'yyyy-MM-dd HH:mm:ss') }" % target_version,
            "  try { ($obj | ConvertTo-Json) | Set-Content -LiteralPath $resultFile -Encoding UTF8 } catch {}",
            "}",
            "function Get-Servers {",
            "  try {",
            "    $list = @(Get-CimInstance Win32_Process -Filter \"Name = 'TtsServer.exe'\" -ErrorAction Stop | Where-Object { $_.ExecutablePath -and ($_.ExecutablePath -eq $exe) })",
            "    if ($list.Count -gt 0) { return $list }",
            "  } catch {}",
            "  return @(Get-Process -Name 'TtsServer' -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe } | ForEach-Object { [pscustomobject]@{ ProcessId = $_.Id } })",
            "}",
            "function Test-Port($port) {",
            "  try {",
            "    $client = New-Object System.Net.Sockets.TcpClient",
            "    $task = $client.BeginConnect('127.0.0.1', $port, $null, $null)",
            "    if (-not $task.AsyncWaitHandle.WaitOne(1500)) { $client.Close(); return $false }",
            "    $client.EndConnect($task)",
            "    $client.Close()",
            "    return $true",
            "  } catch { return $false }",
            "}",
            "function Start-Server($path) {",
            "  try {",
            "    $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = ('\"' + $path + '\"'); CurrentDirectory = $dir }",
            "  } catch { $r = $null }",
            "  if ($null -ne $r -and $r.ReturnValue -eq 0) { Write-Log ('wmi start pid=' + $r.ProcessId); return }",
            "  Write-Log 'wmi start failed, use start-process'",
            "  Start-Process -FilePath $path -WorkingDirectory $dir",
            "}",
            "Write-Log ('update start, target %s')" % target_version,
            "Write-Result $false 'running'",
            "Start-Sleep -Seconds 2",
            "for ($i = 0; $i -lt 120; $i++) {",
            "  $procs = @(Get-Servers)",
            "  if ($procs.Count -eq 0) { break }",
            "  Start-Sleep -Milliseconds 500",
            "}",
            "$left = @(Get-Servers)",
            "if ($left.Count -gt 0) {",
            "  Write-Log ('force kill ' + $left.Count + ' process(es)')",
            "  foreach ($p in $left) { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }",
            "}",
            "Start-Sleep -Seconds 2",
            "Write-Log 'old process exited'",
            "$expected = '%s'" % expected,
            "$newHash = ''",
            "if (Test-Path -LiteralPath $new) { $newHash = (Get-FileHash -LiteralPath $new -Algorithm SHA256).Hash }",
            "if (-not $newHash) {",
            "  Write-Log 'package missing or unreadable'",
            "  Write-Result $false 'package missing'",
            "  if (Test-Path -LiteralPath $exe) { Start-Server $exe }",
            "  Remove-Item -LiteralPath $self -Force -ErrorAction SilentlyContinue",
            "  return",
            "}",
            "if ($expected -and ($newHash -ne $expected)) {",
            "  Write-Log ('package hash mismatch: ' + $newHash)",
            "  Write-Result $false 'package hash mismatch'",
            "  if (Test-Path -LiteralPath $exe) { Start-Server $exe }",
            "  Remove-Item -LiteralPath $self -Force -ErrorAction SilentlyContinue",
            "  return",
            "}",
            "if (Test-Path -LiteralPath $exe) {",
            "  for ($i = 0; $i -lt 40; $i++) {",
            "    try { $fs = [System.IO.File]::Open($exe, 'Open', 'ReadWrite', 'None'); $fs.Close(); break }",
            "    catch { Start-Sleep -Milliseconds 250 }",
            "  }",
            "}",
            "$old = Join-Path $dir 'TtsServer.old.exe'",
            "if (Test-Path -LiteralPath $old) {",
            "  for ($i = 0; $i -lt 12; $i++) {",
            "    Remove-Item -LiteralPath $old -Force -ErrorAction SilentlyContinue",
            "    if (-not (Test-Path -LiteralPath $old)) { break }",
            "    Start-Sleep -Milliseconds 250",
            "  }",
            "  if (Test-Path -LiteralPath $old) { $old = Join-Path $dir ('TtsServer.old.' + (Get-Date -Format 'yyyyMMddHHmmss') + '.exe') }",
            "}",
            "$replaced = $false",
            "$backedUp = $false",
            "for ($i = 0; $i -lt 240; $i++) {",
            "  try {",
            "    if (-not (Test-Path -LiteralPath $new)) { throw 'package disappeared' }",
            "    if ((-not $backedUp) -and (Test-Path -LiteralPath $exe)) {",
            "      try { Move-Item -LiteralPath $exe -Destination $old -Force -ErrorAction Stop }",
            "      catch { Copy-Item -LiteralPath $exe -Destination $old -Force -ErrorAction Stop }",
            "      $backedUp = $true",
            "    }",
            "    Copy-Item -LiteralPath $new -Destination $exe -Force -ErrorAction Stop",
            "    $hash = (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash",
            "    if ($hash -ne $newHash) { throw ('hash mismatch: ' + $hash) }",
            "    $replaced = $true",
            "    Write-Log 'replace done (hash verified)'",
            "    break",
            "  } catch {",
            "    Write-Log ('replace retry: ' + $_.Exception.Message)",
            "    Start-Sleep -Milliseconds 500",
            "  }",
            "}",
            "if (-not $replaced) {",
            "  Write-Log 'replace failed, revert'",
            "  if (Test-Path -LiteralPath $old) { Copy-Item -LiteralPath $old -Destination $exe -Force }",
            "  if (Test-Path -LiteralPath $exe) { Start-Server $exe }",
            "  Write-Result $false 'replace failed'",
            "  Remove-Item -LiteralPath $self -Force -ErrorAction SilentlyContinue",
            "  return",
            "}",
            "$listening = $false",
            "for ($attempt = 1; $attempt -le 2; $attempt++) {",
            "  Start-Server $exe",
            "  for ($i = 0; $i -lt 60; $i++) {",
            "    Start-Sleep -Seconds 1",
            "    if (Test-Port %d) { $listening = $true; break }" % port,
            "  }",
            "  if ($listening) { break }",
            "  Write-Log ('attempt ' + $attempt + ' not listening, kill and retry')",
            "  $procs = @(Get-Servers)",
            "  foreach ($p in $procs) { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }",
            "  Start-Sleep -Seconds 2",
            "}",
            "if ($listening) {",
            "  Write-Log 'update done, port is listening'",
            "  Write-Result $true 'ok'",
            "  Remove-Item -LiteralPath $new -Force -ErrorAction SilentlyContinue",
            "  Remove-Item -LiteralPath $meta -Force -ErrorAction SilentlyContinue",
            "  Remove-Item -LiteralPath ($new + '.tmp') -Force -ErrorAction SilentlyContinue",
            "  Remove-Item -LiteralPath $old -Force -ErrorAction SilentlyContinue",
            "  $runKey = 'HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Run'",
            "  if (Get-ItemProperty -Path $runKey -Name 'TtsServer' -ErrorAction SilentlyContinue) {",
            "    Set-ItemProperty -Path $runKey -Name 'TtsServer' -Value ('\"' + $exe + '\"')",
            "    Write-Log 'autorun refreshed'",
            "  }",
            "} else {",
            "  Write-Log 'new version not listening, revert to backup'",
            "  if (Test-Path -LiteralPath $old) { Copy-Item -LiteralPath $old -Destination $exe -Force }",
            "  if (Test-Path -LiteralPath $exe) { Start-Server $exe }",
            "  Write-Result $false 'new version not listening'",
            "}",
            "Get-ChildItem -LiteralPath $dir -Filter 'update_*.ps1' -ErrorAction SilentlyContinue | Where-Object { ($_.FullName -ne $self) -and ($_.LastWriteTime -lt (Get-Date).AddHours(-1)) } | Remove-Item -Force -ErrorAction SilentlyContinue",
            "Remove-Item -LiteralPath $self -Force -ErrorAction SilentlyContinue",
            "",
        ])
        try:
            # Windows PowerShell 5.1 默认按 ANSI 读取 .ps1，必须带 BOM
            with open(script, "w", encoding="utf-8-sig", newline="\r\n") as fp:
                fp.write(content)
        except Exception as exc:
            return self._apply_fail("写入更新脚本失败：%s" % exc)

        flags = (getattr(subprocess, "CREATE_NO_WINDOW", 0)
                 | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0))
        log_path = os.path.join(self.base_dir, "update.log")
        try:
            if os.path.exists(self.result_path):
                os.remove(self.result_path)
        except Exception:
            pass
        proc = None
        try:
            with open(log_path, "ab") as log_fp:
                proc = subprocess.Popen(
                    ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script],
                    cwd=self.base_dir,
                    stdin=subprocess.DEVNULL,
                    stdout=log_fp,
                    stderr=log_fp,
                    creationflags=flags,
                )
        except Exception as exc:
            return self._apply_fail("启动更新脚本失败：%s" % exc)

        # 确认脚本真的跑起来了再退出，避免脚本被安全策略拦截后
        # 服务退出却没人替换，留下 new.exe 一直"更新不了"。
        deadline = time.time() + 6
        started = False
        while time.time() < deadline:
            outcome = self._read_json(self.result_path) or {}
            if str(outcome.get("message") or "") == "running":
                started = True
                break
            time.sleep(0.3)
        if not started:
            try:
                if proc is not None:
                    proc.kill()
            except Exception:
                pass
            return self._apply_fail(
                "更新脚本未启动（可能被杀毒软件或系统策略拦截），已取消本次更新")

        log.info("更新脚本已启动：%s", os.path.basename(script))
        log.info("更新包已就绪，服务即将退出并由脚本替换 exe 后重启")
        threading.Thread(target=self._exit_when_ready, daemon=True, name="update-exit").start()
        return {"ok": True, "message": "正在重启以完成更新"}


    def _exit_when_ready(self):
        time.sleep(1.5)
        try:
            if self.on_before_restart:
                self.on_before_restart()
        except Exception:
            pass
        logging.shutdown()
        os._exit(0)

    # ---------- 周期检查 ----------
    def shutdown(self):
        self._stop_event.set()

    def run(self):
        last = self._read_json(self.result_path)
        if last:
            if last.get("ok"):
                log.info("上次更新成功（%s），清理残留更新包", last.get("time"))
                self._cleanup_package()
            else:
                log.warning("上次更新未完成：%s",
                            last.get("message") or last.get("error") or "未知原因")
        # 启动后稍等，等服务完全就绪再检查
        if not self._stop_event.wait(20):
            self._tick()
        while not self._stop_event.wait(10):
            self._tick()

    def _tick(self):
        if not self.config.get("update_enabled", False):
            return
        try:
            interval = max(300, int(self.config.get("update_check_interval") or 1800))
        except (TypeError, ValueError):
            interval = 1800
        if time.time() - self._last_attempt < interval:
            return
        self._last_attempt = time.time()
        try:
            outcome = self.check(download=True)
        except Exception:
            log.exception("检查更新出现异常")
            return
        result = outcome.get("result") or {}
        if result.get("available") and result.get("downloaded"):
            if self.config.get("update_auto_install", True):
                if self._recent_failure():
                    last = self._read_json(self.result_path) or {}
                    log.warning("上次更新失败（%s），%d 分钟内暂不自动安装",
                                last.get("message") or "未知原因",
                                APPLY_FAIL_COOLDOWN // 60)
                    return
                log.info("发现新版本 %s，自动安装并重启", result.get("remote"))
                applied = self.apply()
                if not applied.get("ok"):
                    log.warning("自动安装失败：%s", applied.get("error"))
