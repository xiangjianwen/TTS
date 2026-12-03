# -*- coding: utf-8 -*-
"""文字转语音（TTS）服务端

用途：接收客户端发来的文字，用 Windows 自带的 SAPI 语音在本机扬声器播放。
形态：无界面常驻后台进程（用 pythonw.exe 运行），接口为 HTTP + JSON。

启动：pythonw tts_server.py
调试：python tts_server.py   （前台运行，日志同时打印到控制台）

依赖：pip install pywin32 pystray pillow
"""

import base64
import ctypes
import ctypes.wintypes
import json
import logging
import logging.handlers
import os
import queue
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from socketserver import TCPServer
from urllib.parse import parse_qs, urlparse

import pythoncom
import win32com.client

import rc_control
import quiz_guard
import updater

VERSION = "3.5.0"

if getattr(sys, "frozen", False):
    # PyInstaller 打包后 __file__ 指向临时解包目录，必须改用 exe 所在目录，
    # 否则 config.json / logs 每次运行都会丢
    BASE_DIR = os.path.dirname(os.path.abspath(sys.executable))
else:
    BASE_DIR = os.path.dirname(os.path.abspath(__file__))
CONFIG_PATH = os.path.join(BASE_DIR, "config.json")
LOG_DIR = os.path.join(BASE_DIR, "logs")

# SAPI 播报标志位
SVSF_ASYNC = 1
SVSF_PURGE_BEFORE = 2
SVSF_PURGE_ASYNC = SVSF_ASYNC | SVSF_PURGE_BEFORE

DEFAULT_CONFIG = {
    "host": "0.0.0.0",
    "port": 8765,
    "token": "change-me",
    "voice": "",
    "rate": 0,
    "volume": 100,
    "max_text_length": 5000,
    "log_level": "INFO",
    "show_popup": True,
    "show_tray_icon": True,
    "enable_exec": True,
    "exec_timeout": 60,
    "exec_output_limit": 20000,
    "upload_dir": "",
    "file_root": "",
    "max_file_mb": 50,
    "rc_enabled": True,
    "rc_jpeg_quality": 60,
    "rc_max_width": 1600,
    "rc_fps_limit": 15,
    "update_enabled": False,
    "update_auto_install": True,
    "update_remote_dir": "TtsServer",
    "update_check_interval": 1800,
}

log = logging.getLogger("tts")


def clamp(value, low, high):
    return max(low, min(high, value))


def load_config():
    config = dict(DEFAULT_CONFIG)
    if os.path.exists(CONFIG_PATH):
        try:
            with open(CONFIG_PATH, "r", encoding="utf-8-sig") as fp:
                config.update(json.load(fp))
        except Exception:
            log.exception("读取 config.json 失败，使用默认配置")
        # 坚果云账号已内置在 updater.py，旧配置里的明文账号（bookmark_* / update_webdav_*）清掉
        stale = [key for key in config
                 if key.startswith("bookmark_") or key.startswith("update_webdav_")]
        if stale:
            for key in stale:
                config.pop(key, None)
            save_config(config)
    else:
        save_config(config)
    return config


def save_config(config):
    with open(CONFIG_PATH, "w", encoding="utf-8") as fp:
        json.dump(config, fp, ensure_ascii=False, indent=2)


def setup_logging(level):
    os.makedirs(LOG_DIR, exist_ok=True)
    fmt = logging.Formatter("%(asctime)s [%(levelname)s] %(message)s")
    handler = logging.handlers.RotatingFileHandler(
        os.path.join(LOG_DIR, "server.log"),
        maxBytes=2 * 1024 * 1024,
        backupCount=3,
        encoding="utf-8",
    )
    handler.setFormatter(fmt)
    log.setLevel(getattr(logging, str(level).upper(), logging.INFO))
    log.addHandler(handler)

    if sys.stdout is not None:
        try:
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
        console = logging.StreamHandler(sys.stdout)
        console.setFormatter(fmt)
        log.addHandler(console)


def _decode_console(data):
    """控制台输出解码：优先 UTF-8，再退回中文 Windows 的 OEM/MBCS 编码。"""
    if not data:
        return ""
    for encoding in ("utf-8", "oem", "mbcs"):
        try:
            return data.decode(encoding)
        except (UnicodeDecodeError, LookupError):
            continue
    return data.decode("mbcs", "replace")


def _kill_process_tree(proc):
    """连同子进程一起结束，否则 cmd 派生的子进程会继续占用管道导致阻塞。"""
    try:
        subprocess.run(
            ["taskkill.exe", "/F", "/T", "/PID", str(proc.pid)],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            timeout=8,
        )
        return
    except Exception:
        pass
    try:
        proc.kill()
    except Exception:
        pass


def run_command(cmd, shell="cmd", timeout=60, cwd="", output_limit=20000):
    """在本机执行一条命令行，同步返回 stdout/stderr（超时则终止进程）。"""
    shell = (shell or "cmd").lower()
    if shell == "powershell":
        # -EncodedCommand 传入 UTF-16LE，并强制输出 UTF-8，避免中文乱码
        script = (
            "$ProgressPreference='SilentlyContinue'; "
            "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; " + cmd
        )
        encoded = base64.b64encode(script.encode("utf-16-le")).decode("ascii")
        argv = [
            "powershell.exe", "-NoProfile", "-NonInteractive",
            "-OutputFormat", "Text", "-EncodedCommand", encoded,
        ]
    else:
        shell = "cmd"
        argv = ["cmd.exe", "/c", cmd]

    started = time.time()
    timed_out = False
    proc = subprocess.Popen(
        argv,
        cwd=(cwd or None),
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    try:
        out, err = proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        timed_out = True
        _kill_process_tree(proc)
        try:
            out, err = proc.communicate(timeout=5)
        except Exception:
            out, err = b"", b""
    except Exception:
        proc.kill()
        raise

    stdout = _decode_console(out)
    stderr = _decode_console(err)
    truncated = False
    if len(stdout) > output_limit:
        stdout = stdout[:output_limit] + "\n...(输出过长已截断)"
        truncated = True
    if len(stderr) > output_limit:
        stderr = stderr[:output_limit] + "\n...(输出过长已截断)"
        truncated = True

    return {
        "ok": True,
        "command": cmd,
        "shell": shell,
        "code": proc.returncode,
        "stdout": stdout,
        "stderr": stderr,
        "duration": round(time.time() - started, 2),
        "timed_out": timed_out,
        "truncated": truncated,
    }


class PopupManager(threading.Thread):
    """居中置顶弹窗：在独立线程运行 tkinter（Tk 所有操作必须同一线程）。

    对外接口线程安全：show(text, title) 显示/更新窗口，hide() 立即隐藏。
    窗口不会自动关闭，需用户点「关闭」按钮或标题栏 X 手动关闭。
    """

    def __init__(self):
        super().__init__(daemon=True, name="popup")
        self._cmds = queue.Queue()

    def show(self, text, title=None, countdown=0):
        self._cmds.put(("show", text, title, countdown))

    def hide(self):
        self._cmds.put(("hide",))

    def shutdown(self):
        self._cmds.put(("quit",))

    def run(self):
        try:
            import tkinter as tk
        except Exception:
            log.warning("tkinter 不可用，弹窗功能已禁用")
            return

        root = tk.Tk()
        root.withdraw()
        win = {"w": None, "label": None, "text": "", "end": 0.0, "shown": ""}

        def make_window():
            w = tk.Toplevel(root)
            w.title("播报提示")
            w.attributes("-topmost", True)
            w.configure(bg="#1e293b")
            w.protocol("WM_DELETE_WINDOW", lambda: w.withdraw())
            label = tk.Label(
                w, text="", bg="#1e293b", fg="#f8fafc",
                font=("Microsoft YaHei", 34, "bold"),
                justify="center", padx=40, pady=30,
            )
            label.pack(fill="both", expand=True)
            close_btn = tk.Button(
                w, text="关闭", command=lambda: w.withdraw(),
                bg="#334155", fg="#f8fafc",
                activebackground="#475569", activeforeground="#f8fafc",
                font=("Microsoft YaHei", 14), relief="flat",
                padx=30, pady=6, cursor="hand2",
            )
            close_btn.pack(pady=(0, 18))
            win["w"] = w
            win["label"] = label
            return w

        def render():
            """按倒计时状态刷新文字，每 100ms 由 pump 调用一次。"""
            label = win["label"]
            if label is None:
                return
            text = win["text"]
            end = win["end"]
            if end:
                remain = int(max(0, round(end - time.time())))
                if remain <= 0:
                    win["end"] = 0.0
                    out = text
                else:
                    out = "%s\n\n倒计时 %02d:%02d" % (text, remain // 60, remain % 60)
            else:
                out = text
            if out != win["shown"]:
                win["shown"] = out
                label.config(text=out)

        def do_show(text, title=None, countdown=0):
            w = win["w"]
            if w is None or not w.winfo_exists():
                w = make_window()
            if title:
                w.title(title)
            win["text"] = text
            try:
                seconds = int(countdown or 0)
            except (TypeError, ValueError):
                seconds = 0
            win["end"] = time.time() + seconds if seconds > 0 else 0.0
            win["shown"] = ""
            render()
            w.update_idletasks()
            sw, sh = w.winfo_screenwidth(), w.winfo_screenheight()
            width = min(int(sw * 0.62), 1000)
            win["label"].config(wraplength=width - 80)
            w.update_idletasks()
            height = max(w.winfo_reqheight(), 160)
            x = (sw - width) // 2
            y = (sh - height) // 2
            w.geometry("%dx%d+%d+%d" % (width, height, x, y))
            w.deiconify()
            w.lift()
            w.attributes("-topmost", True)

        def pump():
            while True:
                try:
                    cmd, *args = self._cmds.get_nowait()
                except queue.Empty:
                    break
                if cmd == "show":
                    do_show(*args)
                elif cmd == "hide":
                    w = win["w"]
                    if w is not None and w.winfo_exists():
                        w.withdraw()
                elif cmd == "quit":
                    root.destroy()
                    return
            render()
            root.after(100, pump)

        root.after(100, pump)
        root.mainloop()
        log.info("弹窗线程已退出")


REMINDER_PATH = os.path.join(BASE_DIR, "reminders.json")
LOCK_STATE_PATH = os.path.join(BASE_DIR, "lock_state.json")
REST_PATH = os.path.join(BASE_DIR, "rest.json")
USAGE_PATH = os.path.join(BASE_DIR, "usage.json")
DEFAULT_REST_TEXT = "现在是休息时间，请让眼睛休息一下。"
DEFAULT_USAGE_TEXT = "今天的使用时间已用完，请休息。"
# 电脑端：超过该秒数没有键鼠操作视为空闲，不计入使用时长
USAGE_IDLE_SECONDS = 300
# 开机/重启后，计划时间过去多久之内仍补触发
REMINDER_GRACE_SECONDS = 1800


def parse_clock_minutes(value):
    """把 "HH:mm" 解析成当天分钟数，非法返回 None。"""
    try:
        parts = str(value or "").strip().split(":")
        if len(parts) != 2:
            return None
        hour, minute = int(parts[0]), int(parts[1])
    except (TypeError, ValueError):
        return None
    if not 0 <= hour <= 23 or not 0 <= minute <= 59:
        return None
    return hour * 60 + minute


def format_clock_minutes(minutes):
    return "%02d:%02d" % (minutes // 60, minutes % 60)


def clock_day_end(now, minutes):
    """返回 now 当天 minutes 时刻的时间戳。"""
    return now.replace(hour=minutes // 60, minute=minutes % 60,
                       second=0, microsecond=0).timestamp()


class InputLocker:
    """倒计时锁定：用低级键盘/鼠标钩子吞掉所有输入（Ctrl+Alt+Del 除外）。

    allow_own=True 时放行本进程窗口的输入（答题窗口要能点选项）；
    定时提醒必须设为 False，否则提醒窗口一旦获得焦点就能被点「关闭」。
    allow_own_when 提供一个动态判定：返回 True 时临时放行本进程窗口，
    用于"倒计时期间叠了答题窗口"——答题时能操作，答完回到倒计时又锁住。
    """

    def __init__(self, allow_own=True, allow_own_when=None):
        self.allow_own = allow_own
        self.allow_own_when = allow_own_when
        self._guard = threading.Lock()
        self._until = 0.0
        self._thread = None
        self._ready = threading.Event()

    def _start(self, until):
        """启动锁定线程并等钩子装好，返回时输入已被拦住。

        钩子是在后台线程里异步安装的，若不等待，弹窗出现后的数十毫秒到一秒内
        输入仍然有效，用户可以趁这个间隙把窗口关掉。
        """
        with self._guard:
            self._until = max(self._until, until)
            thread = self._thread
            if thread is not None and thread.is_alive():
                ready = self._ready
            else:
                self._ready = threading.Event()
                ready = self._ready
                self._thread = threading.Thread(
                    target=self._run, args=(ready,), daemon=True, name="input-lock")
                self._thread.start()
        ready.wait(3.0)

    def lock_for(self, seconds):
        try:
            seconds = int(seconds)
        except (TypeError, ValueError):
            return
        if seconds <= 0:
            return
        self._start(time.time() + seconds)

    def lock_forever(self):
        """锁定直到 release()（弹题守护用：答对才放行）。"""
        self._start(float("inf"))

    def release(self):
        """提前解除锁定（客户端远程解锁或倒计时被清除）。"""
        with self._guard:
            self._until = 0.0

    def _run(self, ready):
        user32 = ctypes.windll.user32
        kernel32 = ctypes.windll.kernel32
        hook_proc_type = ctypes.WINFUNCTYPE(
            ctypes.c_ssize_t, ctypes.c_int, ctypes.c_size_t, ctypes.c_ssize_t
        )
        own_pid = os.getpid()
        hooks = {"k": None, "m": None}

        user32.CallNextHookEx.argtypes = [
            ctypes.c_void_p, ctypes.c_int, ctypes.c_size_t, ctypes.c_ssize_t
        ]
        user32.CallNextHookEx.restype = ctypes.c_ssize_t
        user32.GetForegroundWindow.restype = ctypes.c_void_p
        user32.GetWindowThreadProcessId.argtypes = [
            ctypes.c_void_p, ctypes.POINTER(ctypes.wintypes.DWORD)
        ]

        def handler(n_code, w_param, l_param):
            if n_code < 0:
                return user32.CallNextHookEx(hooks["k"], n_code, w_param, l_param)
            # 弹题窗口属于本进程，必须放行，否则题目窗口自己也点不动；
            # 定时提醒锁定时不放行，防止用户关掉提醒窗口
            allow_own = self.allow_own
            if not allow_own and self.allow_own_when is not None:
                try:
                    allow_own = bool(self.allow_own_when())
                except Exception:
                    allow_own = False
            if allow_own:
                fg = user32.GetForegroundWindow()
                pid = ctypes.wintypes.DWORD()
                if fg:
                    user32.GetWindowThreadProcessId(fg, ctypes.byref(pid))
                if pid.value == own_pid:
                    return user32.CallNextHookEx(hooks["k"], n_code, w_param, l_param)
            return 1  # 其他程序的输入直接吞掉

        proc = hook_proc_type(handler)
        user32.SetWindowsHookExW.argtypes = [
            ctypes.c_int, hook_proc_type, ctypes.c_void_p, ctypes.c_uint
        ]
        user32.SetWindowsHookExW.restype = ctypes.c_void_p
        user32.UnhookWindowsHookEx.argtypes = [ctypes.c_void_p]
        kernel32.GetModuleHandleW.argtypes = [ctypes.c_wchar_p]
        kernel32.GetModuleHandleW.restype = ctypes.c_void_p
        module = kernel32.GetModuleHandleW(None)
        keyboard_hook = user32.SetWindowsHookExW(13, proc, module, 0)  # WH_KEYBOARD_LL
        mouse_hook = user32.SetWindowsHookExW(14, proc, module, 0)     # WH_MOUSE_LL
        hooks["k"] = keyboard_hook
        hooks["m"] = mouse_hook
        if not keyboard_hook and not mouse_hook:
            log.warning("输入锁定失败：无法安装键盘/鼠标钩子（错误码 %d）",
                        ctypes.windll.kernel32.GetLastError())
            ready.set()
            return
        ready.set()  # 钩子已生效，通知调用方可以安全弹窗
        if self._until == float("inf"):
            log.info("输入已锁定：无限期，等待答题通过")
        else:
            log.info("输入已锁定，预计 %.0f 秒", max(0, self._until - time.time()))
        msg = ctypes.wintypes.MSG()
        try:
            # 低级钩子回调依赖本线程的消息循环，必须持续 PeekMessage
            while time.time() < self._until:
                while user32.PeekMessageW(ctypes.byref(msg), None, 0, 0, 1):
                    user32.TranslateMessage(ctypes.byref(msg))
                    user32.DispatchMessageW(ctypes.byref(msg))
                time.sleep(0.02)
        finally:
            if keyboard_hook:
                user32.UnhookWindowsHookEx(keyboard_hook)
            if mouse_hook:
                user32.UnhookWindowsHookEx(mouse_hook)
            log.info("输入锁定已解除")


class ReminderManager(threading.Thread):
    """定时提醒：到点调用 PopupManager 弹窗，数据保存在 reminders.json。

    单条结构：{id, text, hour, minute, repeat: once|daily, date, lock_seconds, enabled, last_fired}
    repeat=daily 每天该时刻弹一次；repeat=once 在 date 当天弹一次后自动停用。
    lock_seconds>0 时弹窗显示倒计时，并在倒计时内锁定鼠标键盘。
    """

    def __init__(self, popup, gate=None):
        super().__init__(daemon=True, name="reminders")
        self.popup = popup
        self.locker = InputLocker(allow_own=False)
        self._lock_info = None
        self._lock = threading.Lock()
        self._gate = gate or threading.Lock()
        self._quiz_busy = lambda: False   # 由 set_quiz_busy 注入
        self._quiz_visible = lambda: False  # 由 set_quiz_visible 注入
        self._usage_busy = lambda: False  # 由 set_usage_busy 注入
        self._popup_shown = False         # 倒计时弹窗当前是否显示
        self._deferred = []               # 答题期间到点的提醒，答完后补弹
        self._stop_event = threading.Event()
        self._items = self._load()
        self._rest = self._load_rest()
        self._rest_active = False
        self._rest_end = 0.0
        self._released_until = 0.0

    def set_quiz_busy(self, callback):
        """注入答题状态检查：答题期间提醒顺延，避免全屏题目与倒计时窗口叠加。"""
        self._quiz_busy = callback or (lambda: False)

    def set_quiz_visible(self, callback):
        """注入答题窗口可见性：答题时收起倒计时弹窗，答完自动恢复。"""
        self._quiz_visible = callback or (lambda: False)

    def set_usage_busy(self, callback):
        """注入使用时长锁定状态：锁定时暂停提醒与休息弹窗。"""
        self._usage_busy = callback or (lambda: False)

    def suspend_for_usage(self):
        """使用时长锁定后收起提醒弹窗，并把休息标记复位。"""
        self._rest_active = False
        self._rest_end = 0.0
        self._released_until = 0.0
        try:
            self.locker.release()
        except Exception:
            pass
        self._clear_lock_state()
        self.popup.hide()
        self._popup_shown = False
        self._deferred.clear()

    def _sync_popup(self):
        """答题窗口显示时收起倒计时弹窗，答完带剩余时间恢复。

        两个窗口都是置顶的，弹窗会盖住题目中间部分，看起来像"点不动"。
        """
        info = self._lock_info
        if not info:
            self._popup_shown = False
            return
        remain = int(round(info.get("until", 0) - time.time()))
        if remain <= 0:
            return
        try:
            visible = bool(self._quiz_visible())
        except Exception:
            visible = False
        if visible:
            if self._popup_shown:
                self.popup.hide()
                self._popup_shown = False
                log.info("答题窗口已显示，收起倒计时弹窗")
            return
        if not self._popup_shown:
            self.popup.show(str(info.get("text") or ""),
                            title=str(info.get("title") or "定时提醒"),
                            countdown=remain)
            self.locker.lock_for(remain)
            self._popup_shown = True
            log.info("答题结束，恢复倒计时弹窗（剩余 %d 秒）", remain)

    def is_locking(self):
        """当前是否处于提醒倒计时锁定（弹题守护据此暂缓出题）。"""
        return bool(self._lock_info and self._lock_info.get("until", 0) > time.time())

    def _load(self):
        if not os.path.exists(REMINDER_PATH):
            return []
        try:
            with open(REMINDER_PATH, "r", encoding="utf-8") as fp:
                data = json.load(fp)
            if isinstance(data, list):
                return [item for item in data if isinstance(item, dict)]
        except Exception:
            log.exception("读取 reminders.json 失败，已忽略历史提醒")
        return []

    def _save_locked(self):
        # 调用方必须已持有 self._lock
        try:
            tmp = REMINDER_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fp:
                json.dump(self._items, fp, ensure_ascii=False, indent=2)
            os.replace(tmp, REMINDER_PATH)
        except Exception:
            log.exception("写入 reminders.json 失败")

    @staticmethod
    def _parse(data):
        text = str(data.get("text") or "").strip()
        if not text:
            raise ValueError("text 不能为空")
        if len(text) > 500:
            raise ValueError("text 最多 500 字")
        repeat = str(data.get("repeat") or "once").lower()
        if repeat not in ("once", "daily"):
            raise ValueError("repeat 只能是 once 或 daily")
        try:
            hour = int(data.get("hour"))
            minute = int(data.get("minute"))
        except (TypeError, ValueError):
            raise ValueError("hour/minute 必须是整数")
        if not 0 <= hour <= 23 or not 0 <= minute <= 59:
            raise ValueError("时间超出范围")
        date = ""
        if repeat == "once":
            date = str(data.get("date") or "").strip()
            try:
                when = datetime.strptime(date, "%Y-%m-%d").replace(hour=hour, minute=minute)
            except ValueError:
                raise ValueError("date 需要是 YYYY-MM-DD")
            if when < datetime.now() - timedelta(seconds=59):
                raise ValueError("该时间已经过去")
        try:
            lock_seconds = int(data.get("lock_seconds") or 0)
        except (TypeError, ValueError):
            raise ValueError("lock_seconds 必须是整数")
        if not 0 <= lock_seconds <= 3600:
            raise ValueError("锁定时间需在 0~3600 秒之间")
        return {
            "id": uuid.uuid4().hex[:10],
            "text": text,
            "hour": hour,
            "minute": minute,
            "repeat": repeat,
            "date": date,
            "lock_seconds": lock_seconds,
            "enabled": True,
            "last_fired": "",
        }

    def add(self, data):
        item = self._parse(data)
        with self._lock:
            self._items.append(item)
            self._items.sort(key=lambda x: (x.get("hour", 0), x.get("minute", 0)))
            self._save_locked()
        log.info("新增定时提醒 %02d:%02d（%s）：%s",
                 item["hour"], item["minute"], item["repeat"], item["text"][:60])
        return item

    def delete(self, reminder_id):
        with self._lock:
            before = len(self._items)
            self._items = [i for i in self._items if i.get("id") != reminder_id]
            if len(self._items) == before:
                return False
            self._save_locked()
        log.info("已删除定时提醒 %s", reminder_id)
        return True

    def set_enabled(self, reminder_id, enabled):
        with self._lock:
            for item in self._items:
                if item.get("id") == reminder_id:
                    item["enabled"] = bool(enabled)
                    self._save_locked()
                    return item
        return None

    def list_items(self):
        with self._lock:
            return [dict(item) for item in self._items]

    # ---------- 休息时段 ----------

    def _load_rest(self):
        default = {"enabled": False, "text": DEFAULT_REST_TEXT, "days": [], "windows": []}
        if not os.path.exists(REST_PATH):
            return default
        try:
            with open(REST_PATH, "r", encoding="utf-8-sig") as fp:
                data = json.load(fp)
            if not isinstance(data, dict):
                return default
            days = []
            for day in data.get("days") or []:
                try:
                    value = int(day)
                except (TypeError, ValueError):
                    continue
                if 1 <= value <= 7 and value not in days:
                    days.append(value)
            windows = []
            for window in data.get("windows") or []:
                if not isinstance(window, dict):
                    continue
                start = parse_clock_minutes(window.get("start"))
                end = parse_clock_minutes(window.get("end"))
                if start is None or end is None or start == end:
                    continue
                windows.append({"start": format_clock_minutes(start),
                                "end": format_clock_minutes(end)})
            return {
                "enabled": bool(data.get("enabled")),
                "text": str(data.get("text") or "").strip() or DEFAULT_REST_TEXT,
                "days": days,
                "windows": windows,
            }
        except Exception:
            log.exception("读取 rest.json 失败，已使用默认配置")
            return default

    def _save_rest_locked(self):
        # 调用方必须已持有 self._lock
        try:
            tmp = REST_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fp:
                json.dump(self._rest, fp, ensure_ascii=False, indent=2)
            os.replace(tmp, REST_PATH)
        except Exception:
            log.exception("写入 rest.json 失败")

    def rest_status(self):
        now = time.time()
        active = bool(self._rest_active and self._lock_info
                      and self._lock_info.get("until", 0) > now)
        remain = int(max(0, (self._lock_info or {}).get("until", 0) - now)) if active else 0
        return {
            "enabled": bool(self._rest.get("enabled")),
            "text": str(self._rest.get("text") or DEFAULT_REST_TEXT),
            "days": list(self._rest.get("days") or []),
            "windows": [dict(w) for w in (self._rest.get("windows") or [])],
            "active": active,
            "remain_seconds": remain,
            "released": self._released_until > now,
        }

    def save_rest(self, data):
        text = str(data.get("text") or "").strip() or DEFAULT_REST_TEXT
        if len(text) > 500:
            raise ValueError("text 最多 500 字")
        days = []
        for day in data.get("days") or []:
            try:
                value = int(day)
            except (TypeError, ValueError):
                continue
            if 1 <= value <= 7 and value not in days:
                days.append(value)
        windows = []
        for window in data.get("windows") or []:
            if isinstance(window, dict):
                start_text = window.get("start")
                end_text = window.get("end")
            else:
                parts = str(window or "").split("-")
                if len(parts) != 2:
                    continue
                start_text, end_text = parts
            start = parse_clock_minutes(start_text)
            end = parse_clock_minutes(end_text)
            if start is None:
                raise ValueError("开始时间需要 HH:mm")
            if end is None:
                raise ValueError("结束时间需要 HH:mm")
            if start == end:
                continue
            item = {"start": format_clock_minutes(start), "end": format_clock_minutes(end)}
            if item not in windows:
                windows.append(item)
        with self._lock:
            self._rest = {
                "enabled": bool(data.get("enabled")),
                "text": text,
                "days": days,
                "windows": windows,
            }
            self._save_rest_locked()
        log.info("休息时段已保存：%s，%s，%s",
                 "启用" if self._rest["enabled"] else "停用",
                 "每天" if not days else "星期" + ",".join(str(d) for d in days),
                 windows)
        return self.rest_status()

    def set_rest_enabled(self, enabled):
        with self._lock:
            self._rest["enabled"] = bool(enabled)
            self._save_rest_locked()
        log.info("休息时段已%s", "启用" if enabled else "停用")
        return self.rest_status()

    def _rest_window_end(self, now):
        """返回当前时刻所在休息时段的结束时间戳；不在时段内返回 None。"""
        windows = self._rest.get("windows") or []
        if not windows:
            return None
        minute = now.hour * 60 + now.minute
        days = set(self._rest.get("days") or [])

        def day_allowed(moment):
            return not days or moment.isoweekday() in days

        for window in windows:
            start = parse_clock_minutes(window.get("start"))
            end = parse_clock_minutes(window.get("end"))
            if start is None or end is None or start == end:
                continue
            if start < end:
                if day_allowed(now) and start <= minute < end:
                    return clock_day_end(now, end)
            else:
                if day_allowed(now) and minute >= start:
                    return clock_day_end(now, end) + 86400
                if minute < end and day_allowed(now - timedelta(days=1)):
                    return clock_day_end(now, end)
        return None

    def _write_lock_info(self, info):
        self._lock_info = info
        try:
            tmp = LOCK_STATE_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fp:
                json.dump(info, fp, ensure_ascii=False)
            os.replace(tmp, LOCK_STATE_PATH)
        except Exception:
            log.exception("写入 lock_state.json 失败")

    def _update_rest(self):
        now_ts = time.time()
        if self._released_until and now_ts >= self._released_until:
            self._released_until = 0.0
        end_at = None
        if self._rest.get("enabled") and self._released_until <= now_ts:
            end_at = self._rest_window_end(datetime.now())
        if end_at is not None:
            text = str(self._rest.get("text") or "").strip() or DEFAULT_REST_TEXT
            if not self._rest_active:
                self._rest_active = True
                self._rest_end = end_at
                self._start_rest(end_at, text)
            elif abs(end_at - self._rest_end) > 1:
                self._rest_end = end_at
                remain = int(max(0, round(end_at - now_ts)))
                self._write_lock_info({
                    "until": end_at, "text": text, "total": remain,
                    "kind": "rest", "title": "休息时间",
                })
                self.locker.lock_for(remain)
                if self._popup_shown:
                    self.popup.show(text, title="休息时间", countdown=remain)
        elif self._rest_active:
            self._end_rest()

    def _start_rest(self, end_at, text):
        remain = int(max(0, round(end_at - time.time())))
        self._write_lock_info({
            "until": end_at, "text": text, "total": remain,
            "kind": "rest", "title": "休息时间",
        })
        # 正在答题时不抢占界面，答完由 _sync_popup 自动恢复休息弹窗
        if self._quiz_busy():
            return
        rc_control.pause_foreground_media()
        self.locker.lock_for(remain)
        self.popup.show(text, title="休息时间", countdown=remain)
        self._popup_shown = True
        log.info("进入休息时段，锁定至 %s",
                 datetime.fromtimestamp(end_at).strftime("%H:%M"))

    def _end_rest(self):
        self._rest_active = False
        self._rest_end = 0.0
        if self._lock_info and self._lock_info.get("kind") == "rest":
            self.locker.release()
            self._clear_lock_state()
            self.popup.hide()
            log.info("休息时段结束，已自动解锁")

    def shutdown(self):
        self._stop_event.set()

    def run(self):
        log.info("定时提醒已启动，共 %d 条", len(self._items))
        try:
            self._update_rest()
        except Exception:
            log.exception("初始化休息时段失败")
        try:
            self._resume_lock()
        except Exception:
            log.exception("恢复锁定状态失败")
        try:
            self._catch_up()
        except Exception:
            log.exception("补触发检查失败")
        while not self._stop_event.wait(1):
            try:
                self._tick()
            except Exception:
                log.exception("检查定时提醒失败")

    def _save_lock_state(self, text, seconds):
        """把锁定结束时间写入 lock_state.json，重启后可续锁。"""
        until = time.time() + seconds
        if self._lock_info and self._lock_info.get("until", 0) > until:
            until = self._lock_info["until"]
        kind = str((self._lock_info or {}).get("kind") or "legacy")
        title = str((self._lock_info or {}).get("title") or "定时提醒")
        self._write_lock_info({
            "until": until, "text": text, "total": int(seconds),
            "kind": kind, "title": title,
        })

    def _clear_lock_state(self):
        self._lock_info = None
        self._popup_shown = False
        try:
            if os.path.exists(LOCK_STATE_PATH):
                os.remove(LOCK_STATE_PATH)
        except Exception:
            log.exception("删除 lock_state.json 失败")

    def _resume_lock(self):
        """启动时若上次锁定还没到期，继续弹窗并锁定剩余时间。"""
        if self._usage_busy():
            self._clear_lock_state()
            return
        if self._rest_active and self.is_locking():
            return
        if not os.path.exists(LOCK_STATE_PATH):
            return
        try:
            with open(LOCK_STATE_PATH, "r", encoding="utf-8-sig") as fp:
                info = json.load(fp)
            until = float(info.get("until") or 0)
        except Exception:
            log.exception("读取 lock_state.json 失败，已清除")
            self._clear_lock_state()
            return
        remain = int(round(until - time.time()))
        if remain <= 0:
            log.info("上次的锁定已到期，无需恢复")
            self._clear_lock_state()
            return
        text = str(info.get("text") or "")
        kind = str(info.get("kind") or "legacy")
        title = str(info.get("title") or ("休息时间" if kind == "rest" else "定时提醒"))
        self._lock_info = {
            "until": until,
            "text": text,
            "total": int(info.get("total") or remain),
            "kind": kind,
            "title": title,
        }
        if kind == "rest":
            self._rest_active = True
            self._rest_end = until
        log.info("恢复未结束的锁定：剩余 %d 秒", remain)
        rc_control.pause_foreground_media()
        self.locker.lock_for(remain)
        self.popup.show(text, title=title + "（重启恢复）", countdown=remain)
        self._popup_shown = True

    @staticmethod
    def _scheduled_at(item, now):
        """算出这条提醒"本该触发"的时间点，无法解析时返回 None。"""
        try:
            hour = int(item.get("hour"))
            minute = int(item.get("minute"))
        except (TypeError, ValueError):
            return None
        if item.get("repeat") == "once":
            try:
                return datetime.strptime(str(item.get("date")), "%Y-%m-%d").replace(
                    hour=hour, minute=minute
                )
            except ValueError:
                return None
        return now.replace(hour=hour, minute=minute, second=0, microsecond=0)

    def _catch_up(self):
        """服务端晚于计划时间启动时，宽限期内补触发（按计划结束时间算剩余锁定）。"""
        if self._usage_busy():
            return
        now = datetime.now()
        fired = []
        with self._lock:
            changed = False
            for item in self._items:
                if not item.get("enabled", True):
                    continue
                scheduled = self._scheduled_at(item, now)
                if scheduled is None or scheduled > now:
                    continue
                if (now - scheduled).total_seconds() > REMINDER_GRACE_SECONDS:
                    continue
                minute_key = scheduled.strftime("%Y-%m-%d %H:%M")
                if item.get("last_fired") == minute_key:
                    continue
                item["last_fired"] = minute_key
                if item.get("repeat") == "once":
                    item["enabled"] = False
                changed = True
                try:
                    lock_seconds = int(item.get("lock_seconds") or 0)
                except (TypeError, ValueError):
                    lock_seconds = 0
                fired.append((str(item.get("text") or ""), lock_seconds, scheduled))
            if changed:
                self._save_locked()
        rest_holding = self._rest_active and self.is_locking()
        for text, lock_seconds, scheduled in fired:
            if rest_holding:
                # 休息时段内不叠加普通提醒，时段结束后再补弹
                self._deferred.append((text, lock_seconds))
                continue
            remain = 0
            if lock_seconds > 0:
                deadline = scheduled + timedelta(seconds=lock_seconds)
                remain = max(0, int(round((deadline - now).total_seconds())))
            log.info("补触发定时提醒：%s（计划 %s，锁定剩余 %d 秒）",
                     text, scheduled.strftime("%m-%d %H:%M"), remain)
            if remain > 0:
                self._save_lock_state(text, remain)
            rc_control.pause_foreground_media()
            self.locker.lock_for(remain)
            self.popup.show(text, title="定时提醒（补触发）", countdown=remain)
            self._popup_shown = True

    def release_lock(self):
        """解除当前锁定，返回提前释放的秒数。休息时段则本时段不再弹出。"""
        remain = 0
        if self._lock_info:
            remain = max(0, int(round(self._lock_info.get("until", 0) - time.time())))
        if self._rest_active and remain > 0:
            self._released_until = self._lock_info.get("until", 0)
            self._rest_active = False
            log.info("休息时段已提前结束，本时段不再弹窗")
        self.locker.release()
        self._clear_lock_state()
        self.popup.hide()
        return remain

    def _tick(self):
        if self._usage_busy():
            if self._lock_info or self._popup_shown:
                self.suspend_for_usage()
            return
        self._update_rest()
        rest_holding = self._rest_active and self.is_locking()
        now = datetime.now()
        minute_key = now.strftime("%Y-%m-%d %H:%M")
        due = []
        if not rest_holding:
            with self._lock:
                changed = False
                for item in self._items:
                    if not item.get("enabled", True):
                        continue
                    if item.get("hour") != now.hour or item.get("minute") != now.minute:
                        continue
                    if item.get("repeat") == "once" and item.get("date") != now.strftime("%Y-%m-%d"):
                        continue
                    if item.get("last_fired") == minute_key:
                        continue
                    item["last_fired"] = minute_key
                    if item.get("repeat") == "once":
                        item["enabled"] = False  # 一次性提醒触发后自动停用
                    changed = True
                    try:
                        lock_seconds = int(item.get("lock_seconds") or 0)
                    except (TypeError, ValueError):
                        lock_seconds = 0
                    due.append((str(item.get("text") or ""), lock_seconds))
                if changed:
                    self._save_locked()
            for text, lock_seconds in due:
                with self._gate:
                    if self._quiz_busy():
                        log.info("正在答题，定时提醒顺延：%s", text)
                        self._deferred.append((text, lock_seconds))
                        continue
                    self._fire(text, lock_seconds)
            self._fire_deferred()
        if self._lock_info and time.time() >= self._lock_info.get("until", 0):
            log.info("倒计时锁定已结束")
            self._clear_lock_state()
        else:
            self._sync_popup()

    def _fire(self, text, lock_seconds, title="定时提醒"):
        log.info("触发定时提醒：%s（锁定 %d 秒）", text, lock_seconds)
        if lock_seconds > 0:
            self._save_lock_state(text, lock_seconds)
        # 先暂停正在播放的视频，再锁键鼠，最后弹窗
        rc_control.pause_foreground_media()
        self.locker.lock_for(lock_seconds)
        self.popup.show(text, title=title, countdown=lock_seconds)
        self._popup_shown = True

    def _fire_deferred(self):
        """答题结束后补弹被顺延的提醒。"""
        if not self._deferred:
            return
        if self._rest_active and self.is_locking():
            return
        with self._gate:
            if self._quiz_busy() or not self._deferred:
                return
            pending, self._deferred = self._deferred, []
            for text, lock_seconds in pending:
                self._fire(text, lock_seconds, title="定时提醒（答题后顺延）")


class UsageTracker(threading.Thread):
    """每日使用时长限制。

    - 只在会话解锁、最近有键鼠操作、非休息弹窗、非答题窗口时累计；
    - 达到额度后弹窗并锁定键鼠，手机端加时/重置或次日 0 点解除；
    - 状态写入 usage.json，重启后恢复。
    """

    def __init__(self, popup, quiz_busy=None, quiz_visible=None,
                 reminder_busy=None, on_lock=None):
        super().__init__(daemon=True, name="usage")
        self.popup = popup
        self.locker = InputLocker(allow_own=False)
        self._quiz_busy = quiz_busy or (lambda: False)
        self._quiz_visible = quiz_visible or (lambda: False)
        self._reminder_busy = reminder_busy or (lambda: False)
        self._on_lock = on_lock or (lambda: None)
        self._lock = threading.Lock()
        self._stop_event = threading.Event()
        self._popup_shown = False
        self._last_save = 0.0
        self._state = self._load()
        self._normalize_day()

    # ---------- 对外接口 ----------

    def is_locking(self):
        with self._lock:
            return bool(self._state.get("locked"))

    def blocks_quiz(self):
        with self._lock:
            return bool(self._state.get("locked")) and not bool(self._state.get("allow_quiz"))

    def status(self):
        self._normalize_day()
        with self._lock:
            snap = self._copy_locked()
        used = int(snap.get("used_seconds") or 0)
        peer = self._peer_locked(snap)
        total = used + peer
        limit = int(snap.get("limit_minutes") or 0) * 60 + int(snap.get("extra_seconds") or 0)
        history = dict(snap.get("history") or {})
        history[datetime.now().strftime("%Y-%m-%d")] = total
        return {
            "ok": True,
            "enabled": bool(snap.get("enabled")),
            "limit_minutes": int(snap.get("limit_minutes") or 0),
            "extra_seconds": int(snap.get("extra_seconds") or 0),
            "text": str(snap.get("text") or DEFAULT_USAGE_TEXT),
            "days": list(snap.get("days") or []),
            "allow_quiz": bool(snap.get("allow_quiz")),
            "date": str(snap.get("date") or ""),
            "used_seconds": used,
            "peer_seconds": peer,
            "total_used_seconds": total,
            "limit_seconds": limit,
            "remaining_seconds": max(0, limit - total),
            "locked": bool(snap.get("locked")),
            "history": history,
        }

    def history(self):
        with self._lock:
            return dict(self._state.get("history") or {})

    def save(self, data):
        try:
            limit = int(data.get("limit_minutes", 120))
        except (TypeError, ValueError):
            raise ValueError("limit_minutes 需要是整数")
        limit = max(0, min(1440, limit))
        text = str(data.get("text") or "").strip() or DEFAULT_USAGE_TEXT
        if len(text) > 500:
            raise ValueError("text 最多 500 字")
        days = []
        for day in data.get("days") or []:
            try:
                value = int(day)
            except (TypeError, ValueError):
                continue
            if 1 <= value <= 7 and value not in days:
                days.append(value)
        with self._lock:
            self._state.update({
                "enabled": bool(data.get("enabled")),
                "limit_minutes": limit,
                "text": text,
                "days": days,
                "allow_quiz": bool(data.get("allow_quiz")),
                "config_updated_at": int(time.time() * 1000),
            })
            self._save_locked()
        self._normalize_day()
        self._apply_limit_change()
        return self.status()

    def extend(self, minutes=15):
        try:
            add = int(minutes)
        except (TypeError, ValueError):
            add = 15
        add = max(1, min(720, add))
        with self._lock:
            self._state["extra_seconds"] = int(self._state.get("extra_seconds") or 0) + add * 60
            self._state["config_updated_at"] = int(time.time() * 1000)
            self._save_locked()
        self._apply_limit_change()
        return self.status()

    def reset_today(self):
        today = datetime.now().strftime("%Y-%m-%d")
        with self._lock:
            self._state.update({
                "date": today, "used_seconds": 0, "extra_seconds": 0, "locked": False,
                "reset_at": int(time.time() * 1000),
            })
            history = self._state.setdefault("history", {})
            history[today] = 0
            self._save_locked()
        self._hide_lock()
        return self.status()

    # ---------- 线程 ----------

    def run(self):
        if self.is_locking():
            self._on_lock()
            self._show_lock()
        while not self._stop_event.wait(1):
            try:
                self._tick()
            except Exception:
                log.exception("使用时长检查失败")

    def shutdown(self):
        self._stop_event.set()
        try:
            self.locker.release()
        except Exception:
            pass
        try:
            self.popup.hide()
        except Exception:
            pass

    # ---------- 内部实现 ----------

    def _tick(self):
        self._normalize_day()
        with self._lock:
            snap = self._copy_locked()
        enabled = bool(snap.get("enabled"))
        allowed = self._day_allowed(snap.get("days") or [])
        used = int(snap.get("used_seconds") or 0)
        peer = self._peer_locked(snap)
        total = used + peer
        limit = int(snap.get("limit_minutes") or 0) * 60 + int(snap.get("extra_seconds") or 0)

        if snap.get("locked"):
            if not enabled or not allowed or limit <= 0 or total < limit:
                self._unlock()
                return
            if bool(snap.get("allow_quiz")) and self._quiz_visible():
                self._hide_lock()
            else:
                self._show_lock()
            return

        if not enabled or not allowed or limit <= 0:
            return
        if not self._screen_in_use():
            return
        # 答题时间不计入使用时长
        if self._quiz_busy():
            return
        # 休息/提醒弹窗期间不计时
        if self._reminder_busy():
            return

        today = datetime.now().strftime("%Y-%m-%d")
        with self._lock:
            used += 1
            self._state["used_seconds"] = used
            peer = self._peer_locked(self._state)
            total = used + peer
            history = self._state.setdefault("history", {})
            history[today] = total
        if total >= limit:
            self._lock_now()
        elif time.time() - self._last_save >= 30:
            self._last_save = time.time()
            with self._lock:
                self._save_locked()

    def _apply_limit_change(self):
        with self._lock:
            snap = self._copy_locked()
        enabled = bool(snap.get("enabled"))
        allowed = self._day_allowed(snap.get("days") or [])
        used = int(snap.get("used_seconds") or 0)
        total = used + self._peer_locked(snap)
        limit = int(snap.get("limit_minutes") or 0) * 60 + int(snap.get("extra_seconds") or 0)
        if snap.get("locked"):
            if not enabled or not allowed or limit <= 0 or total < limit:
                self._unlock()
        elif enabled and allowed and limit > 0 and total >= limit:
            self._lock_now()

    def _peer_locked(self, snap):
        """取对端设备的今日已用秒数；日期不一致视为 0。"""
        if str(snap.get("peer_date") or "") != datetime.now().strftime("%Y-%m-%d"):
            return 0
        try:
            return max(0, int(snap.get("peer_seconds") or 0))
        except (TypeError, ValueError):
            return 0

    def apply_peer(self, data):
        """应用另一台设备同步来的使用时长、重置标记与配置。"""
        if not isinstance(data, dict):
            return False
        today = datetime.now().strftime("%Y-%m-%d")
        peer_date = str(data.get("date") or "")
        try:
            peer_used = max(0, int(data.get("used_seconds") or 0))
        except (TypeError, ValueError):
            peer_used = 0
        if peer_date != today:
            peer_used = 0
        try:
            peer_reset = int(data.get("reset_at") or 0)
        except (TypeError, ValueError):
            peer_reset = 0
        try:
            peer_config = int(data.get("config_updated_at") or 0)
        except (TypeError, ValueError):
            peer_config = 0

        reset_applied = False
        config_applied = False
        with self._lock:
            self._state["peer_seconds"] = peer_used
            self._state["peer_date"] = today
            if peer_reset > int(self._state.get("reset_at") or 0):
                self._state["reset_at"] = peer_reset
                self._state["used_seconds"] = 0
                self._state["extra_seconds"] = 0
                self._state["locked"] = False
                reset_applied = True
            if peer_config > int(self._state.get("config_updated_at") or 0):
                for key in ("enabled", "limit_minutes", "text", "days",
                            "allow_quiz", "extra_seconds"):
                    if key in data:
                        self._state[key] = data[key]
                self._state["config_updated_at"] = peer_config
                config_applied = True
            self._save_locked()
        if reset_applied:
            self._hide_lock()
        self._apply_limit_change()
        return reset_applied or config_applied

    def snapshot_for_sync(self):
        """生成写入云端的本机使用记录（含配置，供另一台设备同步）。"""
        self._normalize_day()
        with self._lock:
            snap = self._copy_locked()
        return {
            "device": "pc",
            "date": str(snap.get("date") or ""),
            "used_seconds": int(snap.get("used_seconds") or 0),
            "updated_at": int(time.time() * 1000),
            "reset_at": int(snap.get("reset_at") or 0),
            "config_updated_at": int(snap.get("config_updated_at") or 0),
            "enabled": bool(snap.get("enabled")),
            "limit_minutes": int(snap.get("limit_minutes") or 0),
            "extra_seconds": int(snap.get("extra_seconds") or 0),
            "text": str(snap.get("text") or DEFAULT_USAGE_TEXT),
            "days": list(snap.get("days") or []),
            "allow_quiz": bool(snap.get("allow_quiz")),
        }

    def _lock_now(self):
        with self._lock:
            self._state["locked"] = True
            self._save_locked()
            text = str(self._state.get("text") or DEFAULT_USAGE_TEXT)
        log.info("今日使用时长已用完，锁定电脑（%s）", text)
        try:
            self._on_lock()
        except Exception:
            log.exception("暂停提醒弹窗失败")
        self._show_lock()

    def _unlock(self):
        with self._lock:
            if not self._state.get("locked"):
                return
            self._state["locked"] = False
            self._save_locked()
        log.info("使用时长限制已解除")
        self._hide_lock()

    def _show_lock(self):
        if self._popup_shown:
            return
        with self._lock:
            text = str(self._state.get("text") or DEFAULT_USAGE_TEXT)
        try:
            self.locker.lock_forever()
        except Exception:
            log.exception("锁定键盘鼠标失败")
        self.popup.show(text, title="使用时间已用完", countdown=0)
        self._popup_shown = True

    def _hide_lock(self):
        if not self._popup_shown:
            return
        try:
            self.locker.release()
        except Exception:
            pass
        self.popup.hide()
        self._popup_shown = False

    def _screen_in_use(self):
        if self._session_locked():
            return False
        return self._idle_seconds() < USAGE_IDLE_SECONDS

    @staticmethod
    def _session_locked():
        try:
            user32 = ctypes.windll.user32
            handle = user32.OpenInputDesktop(0, False, 0x0100)
            if not handle:
                return True
            user32.CloseDesktop(handle)
            return False
        except Exception:
            return False

    @staticmethod
    def _idle_seconds():
        try:
            class LASTINPUTINFO(ctypes.Structure):
                _fields_ = [("cbSize", ctypes.wintypes.UINT),
                            ("dwTime", ctypes.wintypes.DWORD)]

            info = LASTINPUTINFO()
            info.cbSize = ctypes.sizeof(info)
            if not ctypes.windll.user32.GetLastInputInfo(ctypes.byref(info)):
                return 0.0
            tick = ctypes.windll.kernel32.GetTickCount() & 0xFFFFFFFF
            return max(0.0, ((tick - info.dwTime) & 0xFFFFFFFF) / 1000.0)
        except Exception:
            return 0.0

    @staticmethod
    def _day_allowed(days):
        if not days:
            return True
        return datetime.now().isoweekday() in [int(day) for day in days]

    def _normalize_day(self):
        today = datetime.now().strftime("%Y-%m-%d")
        changed = False
        with self._lock:
            old = str(self._state.get("date") or "")
            if old != today:
                history = self._state.setdefault("history", {})
                if old:
                    history[old] = int(self._state.get("used_seconds") or 0)
                self._prune_history(history)
                self._state.update({
                    "date": today, "used_seconds": 0, "extra_seconds": 0, "locked": False,
                    "peer_seconds": 0, "peer_date": today, "reset_at": 0,
                })
                changed = True
                self._save_locked()
        if changed and self._popup_shown:
            self._hide_lock()

    def _copy_locked(self):
        return json.loads(json.dumps(self._state))

    def _load(self):
        state = {
            "enabled": False,
            "limit_minutes": 120,
            "extra_seconds": 0,
            "text": DEFAULT_USAGE_TEXT,
            "days": [],
            "allow_quiz": False,
            "date": datetime.now().strftime("%Y-%m-%d"),
            "used_seconds": 0,
            "locked": False,
            "peer_seconds": 0,
            "peer_date": datetime.now().strftime("%Y-%m-%d"),
            "config_updated_at": 0,
            "reset_at": 0,
            "history": {},
        }
        if not os.path.exists(USAGE_PATH):
            return state
        try:
            with open(USAGE_PATH, "r", encoding="utf-8-sig") as fp:
                saved = json.load(fp)
            if isinstance(saved, dict):
                for key in state:
                    if key in saved:
                        state[key] = saved[key]
                if not state.get("date"):
                    state["date"] = datetime.now().strftime("%Y-%m-%d")
        except Exception:
            log.exception("读取 usage.json 失败，使用默认配置")
        return state

    def _save_locked(self):
        try:
            history = self._state.setdefault("history", {})
            self._prune_history(history)
            tmp = USAGE_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fp:
                json.dump(self._state, fp, ensure_ascii=False, indent=2)
            os.replace(tmp, USAGE_PATH)
        except Exception:
            log.exception("写入 usage.json 失败")

    @staticmethod
    def _prune_history(history):
        try:
            keys = sorted(history.keys())
            for key in keys[:-30]:
                history.pop(key, None)
        except Exception:
            pass


class UsageSync(threading.Thread):
    """使用时长云同步：本机写 usage_pc.json / usage_tv.json，读另一台设备的文件。

    每台设备只写自己的文件，避免并发覆盖；读取后累加为家庭总时长。
    """

    def __init__(self, usage, self_name="pc", peer_name="tv"):
        super().__init__(daemon=True, name="usage-sync")
        self.usage = usage
        self._stop_event = threading.Event()
        self._self_url = ""
        self._peer_url = ""
        self._auth = ""
        try:
            import updater
            url, user, password, remote_dir = updater.load_webdav()
            base = url.rstrip("/") + "/" + str(remote_dir or "TtsServer").strip("/") + "/"
            self._self_url = base + "usage_%s.json" % self_name
            self._peer_url = base + "usage_%s.json" % peer_name
            if user:
                import base64
                token = base64.b64encode(
                    ("%s:%s" % (user, password)).encode("utf-8")).decode("ascii")
                self._auth = "Basic " + token
            log.info("使用时长同步已启用：%s <-> %s", self._self_url, self._peer_url)
        except Exception:
            log.exception("初始化使用时长云同步失败")

    def run(self):
        if not self._self_url:
            return
        if self._stop_event.wait(5):
            return
        while not self._stop_event.is_set():
            try:
                self._pull()
                self._push()
            except Exception:
                log.debug("使用时长同步失败", exc_info=True)
            if self._stop_event.wait(20):
                break

    def shutdown(self):
        self._stop_event.set()

    def _pull(self):
        try:
            code, body = self._request(self._peer_url, "GET")
        except Exception:
            return
        if code != 200 or not body or len(body) > 65536:
            return
        try:
            data = json.loads(body.decode("utf-8"))
        except Exception:
            return
        if isinstance(data, dict):
            self.usage.apply_peer(data)

    def _push(self):
        payload = json.dumps(
            self.usage.snapshot_for_sync(), ensure_ascii=False).encode("utf-8")
        self._request(self._self_url, "PUT", payload)

    def _request(self, url, method, body=None):
        import urllib.error
        import urllib.request
        headers = {"User-Agent": "TtsServer/usage-sync"}
        if self._auth:
            headers["Authorization"] = self._auth
        if body is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
        request = urllib.request.Request(url, data=body, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as exc:
            return exc.code, b""


class SpeechEngine(threading.Thread):
    """独立线程 + 队列串行播报，保证多客户端同时发来的文字不会叠音。"""

    def __init__(self, config, popup=None):
        super().__init__(daemon=True, name="tts-worker")
        self.config = config
        self.popup = popup
        self._jobs = queue.Queue()
        self._lock = threading.Lock()
        self._stop_event = threading.Event()
        self._generation = 0
        self._speaking = False
        self._current_text = ""
        self._current_voice = ""
        self._error = ""
        self._voice_count = 0
        self._started_at = time.time()

    # ---------- 对外操作（HTTP 线程调用） ----------
    def enqueue(self, text, voice="", rate=None, volume=None):
        with self._lock:
            generation = self._generation
        self._jobs.put({
            "type": "text",
            "gen": generation,
            "text": text,
            "voice": voice,
            "rate": rate,
            "volume": volume,
        })
        return self._jobs.qsize()

    def enqueue_audio(self, file_path):
        with self._lock:
            generation = self._generation
        self._jobs.put({
            "type": "audio",
            "gen": generation,
            "path": file_path,
        })
        return self._jobs.qsize()

    def stop_playback(self, clear_queue=True):
        with self._lock:
            self._generation += 1
        if clear_queue:
            self._drain()
        self._stop_event.set()

    def clear_queue(self):
        return self._drain()

    def status(self):
        with self._lock:
            return {
                "ok": True,
                "speaking": self._speaking,
                "current_text": self._current_text,
                "queued": self._jobs.qsize(),
                "voice": self._current_voice,
                "voice_count": self._voice_count,
                "error": self._error,
                "uptime": int(time.time() - self._started_at),
            }

    def shutdown(self):
        self._stop_event.set()
        self._jobs.put(None)

    # ---------- 内部 ----------
    def _drain(self):
        count = 0
        while True:
            try:
                self._jobs.get_nowait()
                count += 1
            except queue.Empty:
                return count

    def _apply_voice(self, voice, name):
        if name:
            target = name.strip().lower()
            voices = voice.GetVoices()
            for index in range(voices.Count):
                item = voices.Item(index)
                if target in item.GetDescription().lower() or target == (item.Id or "").lower():
                    voice.Voice = item
                    break
            else:
                log.warning("未找到指定语音 %s，改用默认语音", name)
        try:
            self._current_voice = voice.Voice.GetDescription()
        except Exception:
            self._current_voice = ""

    def _apply_options(self, voice, job):
        self._apply_voice(voice, job.get("voice") or self.config.get("voice") or "")
        rate = job.get("rate")
        volume = job.get("volume")
        if rate is None:
            rate = self.config.get("rate", 0)
        if volume is None:
            volume = self.config.get("volume", 100)
        try:
            voice.Rate = clamp(int(rate), -10, 10)
            voice.Volume = clamp(int(volume), 0, 100)
        except Exception:
            log.warning("语速/音量参数无效，使用默认值")

    def run(self):
        pythoncom.CoInitialize()
        try:
            voice = win32com.client.Dispatch("SAPI.SpVoice")
            self._apply_options(voice, {})
            self._voice_count = voice.GetVoices().Count
        except Exception as exc:
            log.exception("语音引擎初始化失败")
            with self._lock:
                self._error = "语音引擎初始化失败: %s" % exc
            return

        log.info("语音引擎就绪：已安装语音 %d 个，当前语音 %s", self._voice_count, self._current_voice)

        while True:
            job = self._jobs.get()
            if job is None:
                break
            with self._lock:
                if job["gen"] != self._generation:
                    continue
                self._stop_event.clear()
                self._speaking = True

            job_type = job.get("type", "text")
            try:
                if job_type == "audio":
                    self._current_text = "[语音]"
                    self._play_audio(job["path"])
                else:
                    self._current_text = job["text"]
                    if self.popup and self.config.get("show_popup", True):
                        self.popup.show(job["text"])
                    self._apply_options(voice, job)
                    voice.Speak(job["text"], SVSF_ASYNC)
                    while True:
                        if self._stop_event.is_set():
                            voice.Speak("", SVSF_PURGE_ASYNC)
                            self._stop_event.clear()
                            log.info("已中断当前播报")
                            break
                        if voice.WaitUntilDone(25):
                            break
            except Exception:
                log.exception("播报失败")
            finally:
                with self._lock:
                    self._speaking = False
                    self._current_text = ""
                # 弹窗不自动关闭，保留最后一条文字，由用户手动点关闭

        try:
            voice.Speak("", SVSF_PURGE_ASYNC)
        except Exception:
            pass
        pythoncom.CoUninitialize()
        log.info("语音引擎已退出")

    def _play_mci(self, file_path):
        """用系统 MCI 播放 wav/mp3 等常用格式，无需第三方解码库。"""
        alias = "ttsplay%d" % (int(time.time() * 1000) % 1000000)
        winmm = ctypes.windll.winmm

        def call(command):
            buf = ctypes.create_unicode_buffer(256)
            code = winmm.mciSendStringW(command, buf, 255, None)
            return code, buf.value

        if call('open "%s" alias %s' % (file_path, alias))[0] != 0:
            return False
        try:
            call("set %s time format milliseconds" % alias)
            if call("play %s" % alias)[0] != 0:
                return False
            while True:
                if self._stop_event.is_set():
                    self._stop_event.clear()
                    call("stop %s" % alias)
                    log.info("已中断音频播放")
                    break
                if call("status %s mode" % alias)[1].strip() != "playing":
                    break
                time.sleep(0.1)
            return True
        finally:
            call("close %s" % alias)

    def _play_audio(self, file_path):
        """播放客户端上传的音频：wav/mp3 交给系统 MCI 直接播放。"""
        if not os.path.exists(file_path):
            log.warning("音频文件不存在：%s", file_path)
            return
        file_path = os.path.abspath(file_path)
        ext = os.path.splitext(file_path)[1].lower()
        log.info("播放音频：%s", os.path.basename(file_path))
        try:
            if self._play_mci(file_path):
                log.info("音频播放完毕")
            else:
                log.error("无法播放音频（仅支持 wav/mp3）：%s", ext)
        except Exception as exc:
            log.exception("音频播放失败：%s", exc)
        finally:
            try:
                os.remove(file_path)
            except Exception:
                pass


def list_voices():
    """HTTP 线程内临时初始化 COM，安全获取本机语音列表。"""
    pythoncom.CoInitialize()
    try:
        voice = win32com.client.Dispatch("SAPI.SpVoice")
        voices = voice.GetVoices()
        items = []
        for index in range(voices.Count):
            item = voices.Item(index)
            items.append({"name": item.GetDescription(), "id": item.Id})
        return items
    finally:
        pythoncom.CoUninitialize()


class TtsRequestHandler(BaseHTTPRequestHandler):
    server_version = "TtsServer/1.0"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        log.debug("%s - %s", self.address_string(), fmt % args)

    # ---------- 基础工具 ----------
    def _read_json(self, max_bytes=1024 * 1024):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return {}
        if length > max_bytes:
            raise ValueError("请求体过大")
        return json.loads(self.rfile.read(length).decode("utf-8"))

    def _drain_body(self):
        """无请求体的 POST 也要读完，否则 keep-alive 连接下个请求会错位。"""
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return
        try:
            self.rfile.read(min(length, 1024 * 1024))
        except Exception:
            pass

    def _send_json(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_bytes(self, code, data, content_type, extra=None):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        for key, value in (extra or {}).items():
            self.send_header(key, str(value))
        self.end_headers()
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _authorized(self):
        token = str(self.server.config.get("token") or "")
        if not token:
            return True
        given = self.headers.get("X-Token") or ""
        if not given:
            query = parse_qs(urlparse(self.path).query)
            given = (query.get("token") or [""])[0]
        return given == token

    def _guard(self):
        if not self._authorized():
            self.close_connection = True  # 未读取请求体，直接断开避免连接复用错乱
            self._send_json(401, {"ok": False, "error": "token 无效"})
            return False
        return True

    # ---------- 路由 ----------
    def do_GET(self):
        path = urlparse(self.path).path.rstrip("/") or "/"
        try:
            if path == "/health":
                self._send_json(200, {"ok": True, "service": "tts", "version": VERSION})
                return
            if not self._guard():
                return
            if path == "/status":
                self._send_json(200, self.server.engine.status())
                return
            if path == "/voices":
                try:
                    voices = list_voices()
                except Exception as exc:
                    self._send_json(500, {"ok": False, "error": "获取语音列表失败: %s" % exc})
                    return
                self._send_json(200, {
                    "ok": True,
                    "voices": voices,
                    "default": self.server.config.get("voice") or "",
                })
                return
            if path == "/browse":
                self._handle_browse()
                return
            if path == "/reminders":
                self._handle_reminder_list()
                return
            if path == "/usage/status":
                self._handle_usage_status()
                return
            if path == "/usage/history":
                self._handle_usage_history()
                return
            if path == "/quiz/status":
                self._quiz_get(lambda q: q.status())
                return
            if path == "/quiz/config":
                self._quiz_get(lambda q: {"ok": True, "config": {
                    k: v for k, v in q.config.items() if k != "pin_hash"},
                    "pin_set": q.pin_set(), "bank": q.status().get("bank", {})})
                return
            if path == "/quiz/stats":
                self._quiz_get(lambda q: q.stats_snapshot())
                return
            if path == "/quiz/wrong":
                limit = (parse_qs(urlparse(self.path).query).get("limit") or ["100"])[0]
                try:
                    limit = int(limit)
                except (TypeError, ValueError):
                    limit = 100
                self._quiz_get(lambda q: q.wrong_list(limit))
                return
            if path == "/quiz/units":
                params = parse_qs(urlparse(self.path).query)
                grade = self._query_int(params, "grade", 0)
                term = (params.get("term") or [""])[0]
                subject = (params.get("subject") or [""])[0]
                self._quiz_get(lambda q: q.units(grade, term, subject))
                return
            if path == "/quiz/questions":
                params = parse_qs(urlparse(self.path).query)
                self._quiz_get(lambda q: q.questions(
                    self._query_int(params, "grade", 0),
                    (params.get("term") or [""])[0],
                    (params.get("subject") or [""])[0],
                    (params.get("chapter") or [""])[0],
                    (params.get("q") or [""])[0],
                    self._query_int(params, "limit", 50),
                    self._query_int(params, "offset", 0),
                ))
                return
            if path == "/bank/online":
                params = parse_qs(urlparse(self.path).query)
                refresh = (params.get("refresh") or ["0"])[0] in ("1", "true", "yes")
                quiz = self._quiz_obj()
                if quiz is None:
                    return
                ok, message, data = quiz.online_bank(refresh)
                if ok:
                    payload = dict(data)
                    payload.update({"ok": True, "message": message})
                    self._send_json(200, payload)
                else:
                    self._send_json(400, {"ok": False, "error": message})
                return
            if path == "/update/status":
                self._send_json(200, self.server.updater.status())
                return
            if path == "/rc/info":
                if self._rc_ready():
                    self._handle_rc_info()
                return
            if path == "/rc/screen":
                if self._rc_ready():
                    self._handle_rc_screen()
                return
            if path == "/files":
                self._handle_files()
                return
            if path == "/download":
                self._handle_download()
                return
            self._send_json(404, {"ok": False, "error": "未知接口 %s" % path})
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as exc:
            log.exception("处理 GET %s 失败", path)
            try:
                self._send_json(500, {"ok": False, "error": str(exc)})
            except Exception:
                pass

    def do_POST(self):
        path = urlparse(self.path).path.rstrip("/") or "/"
        try:
            if not self._guard():
                return
            if path in ("/stop", "/clear", "/reminder/unlock", "/quiz/now",
                        "/update/check", "/update/apply", "/usage/reset"):
                self._drain_body()
            if path == "/speak":
                self._handle_speak()
                return
            if path == "/speak-audio":
                self._handle_speak_audio()
                return
            if path == "/upload":
                self._handle_upload()
                return
            if path == "/exec":
                self._handle_exec()
                return
            if path == "/reminder/add":
                self._handle_reminder_add(self._read_json())
                return
            if path == "/reminder/delete":
                self._handle_reminder_delete(self._read_json())
                return
            if path == "/reminder/toggle":
                self._handle_reminder_toggle(self._read_json())
                return
            if path == "/reminder/unlock":
                self._handle_reminder_unlock()
                return
            if path == "/rest/save":
                self._handle_rest_save(self._read_json())
                return
            if path == "/rest/toggle":
                self._handle_rest_toggle(self._read_json())
                return
            if path == "/usage/save":
                self._handle_usage_save(self._read_json())
                return
            if path == "/usage/extend":
                self._handle_usage_extend(self._read_json())
                return
            if path == "/usage/reset":
                self._handle_usage_reset()
                return
            if path == "/quiz/config":
                self._handle_quiz_config(self._read_json())
                return
            if path == "/quiz/now":
                self._handle_quiz_now()
                return
            if path == "/quiz/answer":
                self._handle_quiz_answer(self._read_json())
                return
            if path == "/quiz/skip":
                self._handle_quiz_skip(self._read_json())
                return
            if path == "/quiz/pin":
                self._handle_quiz_pin(self._read_json())
                return
            if path == "/quiz/wrong/clear":
                self._handle_quiz_wrong_clear(self._read_json())
                return
            if path == "/quiz/custom/add":
                self._handle_quiz_custom_add(self._read_json())
                return
            if path == "/quiz/custom/delete":
                self._handle_quiz_custom_delete(self._read_json())
                return
            if path == "/quiz/sound/save":
                self._handle_quiz_sound_save(self._read_json(max_bytes=4 * 1024 * 1024))
                return
            if path == "/quiz/sound/reset":
                self._handle_quiz_sound_reset(self._read_json())
                return
            if path == "/quiz/sound/test":
                self._handle_quiz_sound_test(self._read_json())
                return
            if path == "/bank/online/item/save":
                self._handle_bank_online_save(self._read_json())
                return
            if path == "/bank/online/item/delete":
                self._handle_bank_online_delete(self._read_json())
                return
            if path == "/bank/online/text/save":
                self._handle_bank_online_text(self._read_json())
                return
            if path == "/update/check":
                self._handle_update_check()
                return
            if path == "/update/apply":
                self._handle_update_apply()
                return
            if path == "/rc/input":
                if self._rc_ready():
                    self._handle_rc_input(self._read_json())
                return
            if path == "/rc/text":
                if self._rc_ready():
                    self._handle_rc_text(self._read_json())
                return
            if path == "/rc/key":
                if self._rc_ready():
                    self._handle_rc_key(self._read_json())
                return
            if path == "/stop":
                self.server.engine.stop_playback()
                self._send_json(200, {"ok": True, "action": "stop"})
                return
            if path == "/clear":
                cleared = self.server.engine.clear_queue()
                self._send_json(200, {"ok": True, "cleared": cleared})
                return
            self._send_json(404, {"ok": False, "error": "未知接口 %s" % path})
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as exc:
            log.exception("处理 POST %s 失败", path)
            try:
                self._send_json(500, {"ok": False, "error": str(exc)})
            except Exception:
                pass

    def _handle_exec(self):
        if not self.server.config.get("enable_exec", True):
            self._send_json(403, {"ok": False, "error": "服务端已关闭远程命令功能"})
            return
        try:
            data = self._read_json()
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": "请求体不是合法 JSON: %s" % exc})
            return

        cmd = str(data.get("cmd") or "").strip()
        if not cmd:
            self._send_json(400, {"ok": False, "error": "cmd 不能为空"})
            return
        shell = str(data.get("shell") or "cmd").lower()
        try:
            timeout = int(data.get("timeout") or self.server.config.get("exec_timeout") or 60)
        except (TypeError, ValueError):
            self._send_json(400, {"ok": False, "error": "timeout 必须是整数"})
            return
        timeout = clamp(timeout, 1, 300)
        output_limit = int(self.server.config.get("exec_output_limit") or 20000)

        log.info("收到命令执行请求（%s，超时 %ds）：%s", shell, timeout, cmd[:200])
        try:
            result = run_command(
                cmd,
                shell=shell,
                timeout=timeout,
                cwd=str(data.get("cwd") or ""),
                output_limit=output_limit,
            )
        except Exception as exc:
            log.exception("执行命令失败")
            self._send_json(500, {"ok": False, "error": "执行失败: %s" % exc})
            return

        log.info("命令执行结束：退出码 %s，耗时 %.2fs", result["code"], result["duration"])
        self._send_json(200, result)

    def _handle_speak(self):
        try:
            data = self._read_json()
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": "请求体不是合法 JSON: %s" % exc})
            return

        text = str(data.get("text") or "").strip()
        if not text:
            self._send_json(400, {"ok": False, "error": "text 不能为空"})
            return

        max_length = int(self.server.config.get("max_text_length") or 5000)
        if len(text) > max_length:
            self._send_json(413, {"ok": False, "error": "文字超出上限 %d 字" % max_length})
            return

        engine = self.server.engine
        if engine.status().get("error"):
            self._send_json(503, {"ok": False, "error": engine.status()["error"]})
            return

        rate = data.get("rate")
        volume = data.get("volume")
        voice = str(data.get("voice") or "")
        try:
            if rate is not None:
                rate = clamp(int(rate), -10, 10)
            if volume is not None:
                volume = clamp(int(volume), 0, 100)
        except (TypeError, ValueError):
            self._send_json(400, {"ok": False, "error": "rate/volume 必须是整数"})
            return

        queued = engine.enqueue(text, voice=voice, rate=rate, volume=volume)
        log.info("收到播报请求：%d 字，队列 %d 条", len(text), queued)
        self._send_json(200, {"ok": True, "queued": queued})

    def _handle_speak_audio(self):
        try:
            data = self._read_json()
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": "请求体不是合法 JSON: %s" % exc})
            return

        audio_b64 = str(data.get("audio") or "").strip()
        if not audio_b64:
            self._send_json(400, {"ok": False, "error": "audio 不能为空"})
            return

        fmt = str(data.get("format") or "wav").strip().lower()
        ext_map = {"wav": ".wav", "mp3": ".mp3"}
        if fmt not in ext_map:
            self._send_json(415, {
                "ok": False,
                "error": "服务端仅支持 wav/mp3 音频，收到：%s" % fmt,
            })
            return
        ext = ext_map[fmt]

        # 限制大小：base64 解码后 <= 5MB
        try:
            audio_bytes = base64.b64decode(audio_b64, validate=True)
        except Exception as exc:
            self._send_json(400, {"ok": False, "error": "base64 解码失败: %s" % exc})
            return

        max_bytes = 5 * 1024 * 1024
        if len(audio_bytes) > max_bytes:
            self._send_json(413, {"ok": False, "error": "音频超出上限 5MB（实际 %.1f MB）" % (len(audio_bytes) / 1024 / 1024)})
            return
        if len(audio_bytes) < 512:
            self._send_json(400, {"ok": False, "error": "音频过短，可能未录到内容"})
            return

        # 存临时文件
        try:
            audio_dir = os.path.join(tempfile.gettempdir(), "tts_audio")
            os.makedirs(audio_dir, exist_ok=True)
            fd, file_path = tempfile.mkstemp(suffix=ext, prefix="tts_", dir=audio_dir)
            with os.fdopen(fd, "wb") as fp:
                fp.write(audio_bytes)
        except Exception as exc:
            log.exception("保存音频临时文件失败")
            self._send_json(500, {"ok": False, "error": "保存音频失败: %s" % exc})
            return

        engine = self.server.engine
        queued = engine.enqueue_audio(file_path)
        log.info("收到音频请求：%.1f KB，格式 %s，队列 %d 条", len(audio_bytes) / 1024, fmt, queued)
        self._send_json(200, {"ok": True, "queued": queued, "size_kb": int(len(audio_bytes) / 1024)})

    # ---------- 文件传输 ----------
    def _file_root(self):
        d = str(self.server.config.get("file_root") or
                self.server.config.get("upload_dir") or "").strip()
        if d in ("*", "all", "ALL"):
            return "*"
        if not d:
            d = os.path.join(BASE_DIR, "uploads")
        os.makedirs(d, exist_ok=True)
        return d

    def _list_drives(self):
        import string
        return ["%s:" % c for c in string.ascii_uppercase
                if os.path.isdir("%s:\\" % c)]

    def _safe_join(self, rel):
        """把客户端相对路径解析为绝对路径；越界返回 None。
        file_root 为 "*" 时允许全盘浏览：rel 首段必须是盘符（如 C:），
        rel 为空时返回 "" 表示“列出所有驱动器”。"""
        root = self._file_root()
        rel = str(rel or "").strip().replace("\\", "/")
        parts = [p for p in rel.split("/") if p not in ("", ".", "..")]
        if root == "*":
            if not parts:
                return ""
            drive = parts[0]
            if len(drive) != 2 or drive[1] != ":" or not drive[0].isalpha():
                return None
            if drive.upper() not in [d.upper() for d in self._list_drives()]:
                return None
            return os.path.abspath(os.path.join(drive + "\\", *parts[1:]))
        root = os.path.abspath(root)
        full = os.path.abspath(os.path.join(root, *parts))
        try:
            if os.path.commonpath([full, root]) != root:
                return None
        except ValueError:
            return None
        return full

    def _max_file_bytes(self):
        try:
            return int(self.server.config.get("max_file_mb", 50)) * 1024 * 1024
        except Exception:
            return 50 * 1024 * 1024

    def _handle_upload(self):
        max_bytes = self._max_file_bytes()
        try:
            data = self._read_json(max_bytes=int(max_bytes * 1.5))
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": "请求体不是合法 JSON: %s" % exc})
            return

        raw_name = str(data.get("filename") or "").strip()
        # 防目录穿越：只保留文件名
        filename = os.path.basename(raw_name.replace("\\", "/"))
        if not filename or filename in (".", ".."):
            self._send_json(400, {"ok": False, "error": "filename 无效"})
            return

        file_b64 = str(data.get("data") or "").strip()
        if not file_b64:
            self._send_json(400, {"ok": False, "error": "data 不能为空"})
            return
        try:
            file_bytes = base64.b64decode(file_b64, validate=True)
        except Exception as exc:
            self._send_json(400, {"ok": False, "error": "base64 解码失败: %s" % exc})
            return
        if len(file_bytes) > max_bytes:
            self._send_json(413, {"ok": False, "error": "文件超出上限 %.0fMB（实际 %.1f MB）" % (
                max_bytes / 1024 / 1024, len(file_bytes) / 1024 / 1024)})
            return

        rel_dir = str(data.get("dir") or "")
        target_dir = self._safe_join(rel_dir)
        if target_dir is None:
            self._send_json(403, {"ok": False, "error": "目录越界"})
            return
        if not target_dir:
            self._send_json(400, {"ok": False, "error": "请先选择目标目录（如 C:/xxx）"})
            return

        try:
            os.makedirs(target_dir, exist_ok=True)
            dest = os.path.join(target_dir, filename)
            # 重名自动加序号
            base, ext = os.path.splitext(dest)
            n = 1
            while os.path.exists(dest):
                dest = "%s_%d%s" % (base, n, ext)
                n += 1
            with open(dest, "wb") as fp:
                fp.write(file_bytes)
        except Exception as exc:
            log.exception("保存上传文件失败")
            self._send_json(500, {"ok": False, "error": "保存失败: %s" % exc})
            return
        log.info("收到上传文件：%s（%.1f KB）", dest, len(file_bytes) / 1024)
        self._send_json(200, {"ok": True, "path": dest,
                              "name": os.path.basename(dest),
                              "size_kb": int(len(file_bytes) / 1024)})

    def _handle_browse(self):
        query = parse_qs(urlparse(self.path).query)
        rel = (query.get("path") or [""])[0]
        wild = self._file_root() == "*"
        full = self._safe_join(rel)
        if full is None:
            self._send_json(403, {"ok": False, "error": "路径越界或盘符无效"})
            return
        if wild and full == "":
            self._send_json(200, {"ok": True, "path": "", "parent": "",
                                  "root": "全部磁盘",
                                  "dirs": self._list_drives(), "files": []})
            return
        if not os.path.isdir(full):
            self._send_json(404, {"ok": False, "error": "目录不存在"})
            return
        try:
            dirs = []
            files = []
            for name in sorted(os.listdir(full)):
                fpath = os.path.join(full, name)
                try:
                    if os.path.isdir(fpath):
                        dirs.append(name)
                    elif os.path.isfile(fpath):
                        st = os.stat(fpath)
                        files.append({"name": name, "size": st.st_size,
                                      "mtime": int(st.st_mtime)})
                except OSError:
                    continue
        except PermissionError:
            self._send_json(403, {"ok": False, "error": "没有权限访问该目录"})
            return
        except Exception as exc:
            log.exception("浏览目录失败")
            self._send_json(500, {"ok": False, "error": "浏览目录失败: %s" % exc})
            return
        if wild:
            norm_rel = os.path.abspath(full).replace("\\", "/").rstrip("/")
            if len(norm_rel) <= 2:  # 盘符根，如 C:
                parent = ""
            else:
                parent = norm_rel.rsplit("/", 1)[0]
            root_disp = "全部磁盘"
        else:
            norm_rel = os.path.relpath(full, self._file_root())
            if norm_rel == ".":
                norm_rel = ""
            norm_rel = norm_rel.replace("\\", "/")
            parent = os.path.dirname(norm_rel).replace("\\", "/") if norm_rel else ""
            root_disp = self._file_root()
        self._send_json(200, {"ok": True, "path": norm_rel, "parent": parent,
                              "root": root_disp, "dirs": dirs, "files": files})

    def _handle_files(self):
        try:
            d = self._file_root()
            items = []
            for name in sorted(os.listdir(d)):
                full = os.path.join(d, name)
                if not os.path.isfile(full):
                    continue
                st = os.stat(full)
                items.append({"name": name, "size": st.st_size, "mtime": int(st.st_mtime)})
            self._send_json(200, {"ok": True, "dir": d, "files": items})
        except Exception as exc:
            log.exception("列出文件失败")
            self._send_json(500, {"ok": False, "error": "列出文件失败: %s" % exc})

    def _handle_download(self):
        query = parse_qs(urlparse(self.path).query)
        raw_name = (query.get("name") or [""])[0]
        filename = os.path.basename(raw_name.replace("\\", "/"))
        if not filename:
            self._send_json(400, {"ok": False, "error": "name 不能为空"})
            return
        rel_dir = (query.get("dir") or [""])[0]
        target_dir = self._safe_join(rel_dir)
        if target_dir is None:
            self._send_json(403, {"ok": False, "error": "目录越界"})
            return
        if not target_dir:
            self._send_json(400, {"ok": False, "error": "请指定文件所在目录"})
            return
        full = os.path.join(target_dir, filename)
        if not os.path.isfile(full):
            self._send_json(404, {"ok": False, "error": "文件不存在"})
            return
        try:
            with open(full, "rb") as fp:
                data = fp.read()
        except Exception as exc:
            self._send_json(500, {"ok": False, "error": "读取失败: %s" % exc})
            return
        try:
            from urllib.parse import quote
            encoded = quote(filename)
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Disposition",
                             "attachment; filename*=UTF-8''%s" % encoded)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            log.info("文件被下载：%s（%.1f KB）", filename, len(data) / 1024)
        except (BrokenPipeError, ConnectionResetError):
            pass


    # ---------- 远程桌面 ----------
    def _rc_ready(self):
        if not self.server.config.get("rc_enabled", True):
            self._send_json(403, {"ok": False, "error": "服务端已关闭远程控制功能"})
            return False
        if self.server.frames is None:
            self._send_json(503, {"ok": False, "error": "屏幕采集不可用"})
            return False
        return True

    def _handle_rc_info(self):
        vx, vy, vw, vh = rc_control.virtual_rect()
        self._send_json(200, {
            "ok": True,
            "hostname": socket.gethostname(),
            "screen": {"width": vw, "height": vh, "x": vx, "y": vy},
            "config": {
                "jpeg_quality": self.server.config.get("rc_jpeg_quality"),
                "max_width": self.server.config.get("rc_max_width"),
                "fps_limit": self.server.config.get("rc_fps_limit"),
            },
            "stats": self.server.frames.stats(),
        })

    def _handle_rc_screen(self):
        query = parse_qs(urlparse(self.path).query)
        quality = (query.get("quality") or [None])[0]
        max_width = (query.get("maxw") or [None])[0]
        data, width, height = self.server.frames.grab(quality, max_width)
        self._send_bytes(200, data, "image/jpeg",
                         {"X-Screen-W": width, "X-Screen-H": height})

    def _handle_rc_input(self, data):
        kind = str(data.get("type") or "").lower()
        x = data.get("x")
        y = data.get("y")
        if x is not None and y is not None:
            rc_control.move_pointer(float(x), float(y))
        if kind == "move":
            pass
        elif kind in ("down", "up"):
            rc_control.mouse_button(data.get("button"), kind == "down")
        elif kind == "click":
            button = data.get("button") or "left"
            rc_control.mouse_button(button, True)
            rc_control.mouse_button(button, False)
        elif kind == "dblclick":
            button = data.get("button") or "left"
            for _ in range(2):
                rc_control.mouse_button(button, True)
                rc_control.mouse_button(button, False)
                time.sleep(0.04)
        elif kind == "scroll":
            rc_control.mouse_wheel(int(data.get("delta") or 0))
        elif kind == "hscroll":
            rc_control.mouse_hwheel(int(data.get("delta") or 0))
        else:
            self._send_json(400, {"ok": False, "error": "未知输入类型：%s" % kind})
            return
        self._send_json(200, {"ok": True})

    def _handle_rc_text(self, data):
        count = rc_control.send_text(str(data.get("text") or ""))
        self._send_json(200, {"ok": True, "count": count})

    def _handle_rc_key(self, data):
        keys = data.get("keys") or []
        try:
            repeat = int(data.get("repeat") or 1)
        except (TypeError, ValueError):
            repeat = 1
        repeat = max(1, min(200, repeat))
        count = 0
        for _ in range(repeat):
            count += rc_control.send_key_combo(keys)
        self._send_json(200, {"ok": bool(count), "count": count})

    # ---------- 自动更新 ----------
    def _handle_update_check(self):
        outcome = self.server.updater.check(download=True)
        self._send_json(200 if outcome.get("ok") else 502, {
            "ok": outcome.get("ok"),
            "error": outcome.get("error") or "",
            "result": outcome.get("result") or {},
            "status": self.server.updater.status(),
        })

    def _handle_update_apply(self):
        outcome = self.server.updater.apply()
        self._send_json(200 if outcome.get("ok") else 400, outcome)

    # ---------- 定时提醒 ----------
    def _handle_reminder_list(self):
        self._send_json(200, {
            "ok": True,
            "now": datetime.now().strftime("%Y-%m-%d %H:%M"),
            "reminders": self.server.reminders.list_items(),
            "rest": self.server.reminders.rest_status(),
        })

    def _handle_reminder_add(self, data):
        try:
            item = self.server.reminders.add(data)
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        self._send_json(200, {"ok": True, "reminder": item})

    def _handle_reminder_delete(self, data):
        ok = self.server.reminders.delete(str(data.get("id") or ""))
        self._send_json(200, {"ok": ok, "error": "" if ok else "未找到该提醒"})

    def _handle_reminder_toggle(self, data):
        item = self.server.reminders.set_enabled(
            str(data.get("id") or ""), bool(data.get("enabled", True))
        )
        if item is None:
            self._send_json(404, {"ok": False, "error": "未找到该提醒"})
        else:
            self._send_json(200, {"ok": True, "reminder": item})

    def _handle_reminder_unlock(self):
        released = self.server.reminders.release_lock()
        log.info("已通过客户端解除倒计时锁定（剩余 %d 秒）", released)
        self._send_json(200, {"ok": True, "released": released})

    def _handle_rest_save(self, data):
        try:
            rest = self.server.reminders.save_rest(data)
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        self._send_json(200, {"ok": True, "rest": rest})

    def _handle_rest_toggle(self, data):
        rest = self.server.reminders.set_rest_enabled(bool(data.get("enabled")))
        self._send_json(200, {"ok": True, "rest": rest})

    def _usage_obj(self):
        usage = getattr(self.server, "usage", None)
        if usage is None:
            self._send_json(503, {"ok": False, "error": "使用时长限制未启动"})
            return None
        return usage

    def _handle_usage_status(self):
        usage = self._usage_obj()
        if usage is not None:
            self._send_json(200, usage.status())

    def _handle_usage_history(self):
        usage = self._usage_obj()
        if usage is not None:
            self._send_json(200, {"ok": True, "history": usage.history()})

    def _handle_usage_save(self, data):
        usage = self._usage_obj()
        if usage is None:
            return
        try:
            result = usage.save(data)
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        self._send_json(200, result)

    def _handle_usage_extend(self, data):
        usage = self._usage_obj()
        if usage is None:
            return
        self._send_json(200, usage.extend(data.get("minutes") or 15))

    def _handle_usage_reset(self):
        usage = self._usage_obj()
        if usage is not None:
            self._send_json(200, usage.reset_today())

    # ---------- 弹题守护 ----------
    @staticmethod
    def _query_int(params, key, default=0):
        try:
            return int((params.get(key) or [default])[0])
        except (TypeError, ValueError):
            return default

    def _quiz_obj(self):
        quiz = getattr(self.server, "quiz", None)
        if quiz is None:
            self._send_json(503, {"ok": False, "error": "弹题守护未启动"})
            return None
        return quiz

    def _quiz_get(self, getter):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        self._send_json(200, getter(quiz))

    def _handle_quiz_config(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        # 关闭守护、修改配置都可通过 token 完成；但关闭守护需要家长密码
        if data.get("enabled") is False and quiz.pin_set() \
                and not quiz.check_pin(data.get("pin")):
            self._send_json(403, {"ok": False, "error": "家长密码不正确"})
            return
        ok, error = quiz.set_config(data)
        if not ok:
            self._send_json(400, {"ok": False, "error": error})
            return
        self._send_json(200, {"ok": True, "status": quiz.status()})

    def _handle_quiz_now(self):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, error = quiz.trigger_now()
        self._send_json(200 if ok else 409, {"ok": ok, "error": error})

    def _handle_quiz_answer(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok = quiz.answer(data.get("index"))
        self._send_json(200 if ok else 400,
                        {"ok": ok, "error": "" if ok else "选项不合法"})

    def _handle_quiz_skip(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, message = quiz.skip(data.get("pin"))
        self._send_json(200 if ok else 403,
                        {"ok": ok, "message": message, "error": "" if ok else message})

    def _handle_quiz_pin(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        new_pin = str(data.get("new_pin") or "").strip()
        if new_pin:
            ok, error = quiz.set_pin(data.get("pin"), new_pin)
            self._send_json(200 if ok else (400 if "4-8" in error else 403),
                            {"ok": ok, "pin_set": quiz.pin_set(), "error": error})
            return
        # new_pin 为空：清除密码（需校验旧密码）
        ok, error = quiz.clear_pin(data.get("pin"))
        self._send_json(200 if ok else 403,
                        {"ok": ok, "pin_set": quiz.pin_set(), "error": error})

    def _handle_quiz_wrong_clear(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, error = quiz.clear_wrong(data.get("pin"))
        self._send_json(200 if ok else 403, {"ok": ok, "error": error})

    def _handle_quiz_custom_add(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, result = quiz.add_question(data)
        if ok:
            self._send_json(200, {"ok": True, "id": result})
        else:
            self._send_json(400, {"ok": False, "error": result})

    def _handle_quiz_custom_delete(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, error = quiz.delete_question(data.get("id"), data.get("source", ""))
        self._send_json(200 if ok else 400, {"ok": ok, "error": error})

    def _handle_quiz_sound_save(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        try:
            raw = base64.b64decode(str(data.get("data") or ""), validate=True)
            sound = quiz.save_sound(data.get("kind"), raw, data.get("filename", ""))
        except Exception as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        self._send_json(200, {"ok": True, "sound": sound})

    def _handle_quiz_sound_reset(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        try:
            sound = quiz.reset_sound(data.get("kind"))
        except Exception as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        self._send_json(200, {"ok": True, "sound": sound})

    def _handle_quiz_sound_test(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        try:
            quiz.preview_sound(data.get("kind"))
        except Exception as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        self._send_json(200, {"ok": True})

    def _handle_bank_online_save(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, result = quiz.save_online_item(data)
        if ok:
            self._send_json(200, {"ok": True, "index": result})
        else:
            self._send_json(400, {"ok": False, "error": result})

    def _handle_bank_online_delete(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, error = quiz.delete_online_item(data.get("index"))
        self._send_json(200 if ok else 400, {"ok": ok, "error": error})

    def _handle_bank_online_text(self, data):
        quiz = self._quiz_obj()
        if quiz is None:
            return
        ok, result = quiz.save_online_text(data.get("text"), bool(data.get("append")))
        if ok:
            self._send_json(200, {"ok": True, "total": result.get("total", 0)})
        else:
            self._send_json(400, {
                "ok": False,
                "error": result.get("error", ""),
                "errors": result.get("errors", []),
            })


class TtsHttpServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address, handler, config, engine, reminders, updater_obj, quiz=None, usage=None):
        super().__init__(address, handler)
        self.config = config
        self.engine = engine
        self.reminders = reminders
        self.updater = updater_obj
        self.quiz = quiz
        self.usage = usage
        self.frames = rc_control.FrameSource(config) if config.get("rc_enabled", True) else None

    def server_bind(self):
        # 跳过标准库里的 getfqdn 反向解析，避免启动时卡住十几秒
        TCPServer.server_bind(self)
        host, port = self.server_address[:2]
        self.server_name = host
        self.server_port = port

    def handle_error(self, request, client_address):
        # 客户端（尤其手机轮询）随手断开时不要打整段 traceback
        exc = sys.exc_info()[1]
        if isinstance(exc, (ConnectionResetError, ConnectionAbortedError, BrokenPipeError)):
            return
        super().handle_error(request, client_address)


def main():
    config = load_config()
    setup_logging(config.get("log_level", "INFO"))
    log.info("TTS 服务端启动，配置：%s", CONFIG_PATH)

    token = str(config.get("token") or "")
    if token == "" or token == DEFAULT_CONFIG["token"]:
        log.warning("当前 token 为空或使用默认值，公网部署请务必修改 config.json 中的 token")

    popup = PopupManager()
    popup.start()
    engine = SpeechEngine(config, popup=popup)
    engine.start()
    # 定时提醒与弹题守护互斥：答题时不弹提醒（顺延到答完）；倒计时期间允许出题
    activity_gate = threading.Lock()
    reminders = ReminderManager(popup, gate=activity_gate)
    def _pause_before_quiz():
        # 倒计时弹窗出现时已经暂停过视频，再发一次会把视频重新播起来
        if not reminders.is_locking():
            rc_control.pause_foreground_media()

    quiz = quiz_guard.QuizGuard(InputLocker(), gate=activity_gate,
                                before_lock=_pause_before_quiz)
    # 倒计时锁定期间若叠了答题窗口，临时放行本进程输入，答完自动恢复锁定
    reminders.locker.allow_own_when = quiz.is_window_visible
    reminders.set_quiz_busy(quiz.is_busy)
    reminders.set_quiz_visible(quiz.is_window_visible)
    usage = UsageTracker(popup, quiz_busy=quiz.is_busy,
                         quiz_visible=quiz.is_window_visible,
                         reminder_busy=reminders.is_locking,
                         on_lock=reminders.suspend_for_usage)
    reminders.set_usage_busy(usage.is_locking)
    quiz.blocked_by = lambda: reminders.is_locking() or usage.blocks_quiz()
    reminders.start()
    usage.start()
    usage_sync = UsageSync(usage, "pc", "tv")
    usage_sync.start()
    quiz.start()
    updater_obj = updater.Updater(config, BASE_DIR, VERSION)
    updater_obj.start()

    address = (str(config.get("host") or "0.0.0.0"), int(config.get("port") or 8765))
    httpd = TtsHttpServer(address, TtsRequestHandler, config, engine, reminders,
                          updater_obj, quiz, usage)
    log.info("监听 http://%s:%s", address[0], address[1])

    try:
        httpd.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        log.info("收到 Ctrl+C，准备退出")
    finally:
        httpd.server_close()
        quiz.shutdown()
        usage.shutdown()
        usage_sync.shutdown()
        reminders.shutdown()
        engine.shutdown()
        popup.shutdown()
        popup.join(timeout=3)
        log.info("服务端已停止")
        # tkinter 在子线程注册过 Tcl 异步处理器，走正常解释器收尾会在退出时
        # 触发 "Tcl_AsyncDelete: wrong thread" 崩溃（可能弹出 WerFault 错误框），
        # 因此冲刷日志后直接 os._exit 跳过解释器清理
        for handler in log.handlers:
            try:
                handler.flush()
            except Exception:
                pass
        os._exit(0)


if __name__ == "__main__":
    main()
