# -*- coding: utf-8 -*-
"""TTS 服务端（托盘版）

无命令行窗口，启动后只在任务栏通知区域显示一个托盘图标（类似 ZeroTier）。
右键菜单提供：状态、服务地址、弹窗/开机启动/远程命令开关、隐藏托盘图标、
打开日志、打开配置目录、退出。

隐藏托盘图标：配置项 show_tray_icon；隐藏后服务仍在后台运行，
再次启动本程序会询问是否恢复显示。

打包：pyinstaller --noconsole --onefile --name TtsServer tray_server.py
"""

import ctypes
import functools
import os
import socket
import subprocess
import sys
import threading
import time

import pystray
from PIL import Image, ImageDraw

import tts_server
import rc_control
from quiz_guard import QuizGuard
from updater import Updater
from tts_server import (
    BASE_DIR,
    CONFIG_PATH,
    LOG_DIR,
    InputLocker,
    PopupManager,
    ReminderManager,
    SpeechEngine,
    TtsHttpServer,
    TtsRequestHandler,
    UsageSync,
    UsageTracker,
    log,
    load_config,
    save_config,
    setup_logging,
)

APP_NAME = "TTS 服务端"
COLOR_NORMAL = (26, 109, 214, 255)
COLOR_ERROR = (192, 57, 43, 255)
MUTEX_NAME = "TtsServerTrayIcon"
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_VALUE_NAME = "TtsServer"


def autostart_command():
    """开机启动命令行：打包版用 exe 自身；源码运行用 pythonw + 托盘脚本。"""
    if getattr(sys, "frozen", False):
        return '"%s"' % os.path.abspath(sys.executable)
    pythonw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
    launcher = pythonw if os.path.exists(pythonw) else sys.executable
    script = os.path.abspath(os.path.join(os.path.dirname(__file__), "tray_server.py"))
    return '"%s" "%s"' % (launcher, script)


def autostart_enabled():
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as key:
            value, _ = winreg.QueryValueEx(key, RUN_VALUE_NAME)
        return bool(value)
    except OSError:
        return False


def set_autostart(enable):
    import winreg
    with winreg.CreateKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as key:
        if enable:
            winreg.SetValueEx(key, RUN_VALUE_NAME, 0, winreg.REG_SZ, autostart_command())
        else:
            try:
                winreg.DeleteValue(key, RUN_VALUE_NAME)
            except FileNotFoundError:
                pass


def create_icon_image(color=COLOR_NORMAL):
    """用 Pillow 画一个喇叭图标，避免依赖外部图片文件。"""
    image = Image.new("RGBA", (128, 128), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((0, 0, 127, 127), radius=26, fill=color)
    # 喇叭主体
    draw.rounded_rectangle((16, 50, 33, 78), radius=4, fill="white")
    draw.polygon([(30, 78), (58, 94), (58, 34), (30, 50)], fill="white")
    # 声波
    for radius in (14, 24, 34):
        box = (60 - radius, 64 - radius, 60 + radius, 64 + radius)
        draw.arc(box, start=-50, end=50, fill="white", width=5)
    return image


class _SOCKADDR_IN(ctypes.Structure):
    _fields_ = [
        ("sin_family", ctypes.c_ushort),
        ("sin_port", ctypes.c_ushort),
        ("sin_addr", ctypes.c_ubyte * 4),
        ("sin_zero", ctypes.c_ubyte * 8),
    ]


class _SOCKET_ADDRESS(ctypes.Structure):
    _fields_ = [
        ("lpSockaddr", ctypes.c_void_p),
        ("iSockaddrLength", ctypes.c_int),
    ]


class _UNICAST_ADDRESS(ctypes.Structure):
    pass


_UNICAST_ADDRESS._fields_ = [
    ("Length", ctypes.c_ulong),
    ("Flags", ctypes.c_ulong),
    ("Next", ctypes.POINTER(_UNICAST_ADDRESS)),
    ("Address", _SOCKET_ADDRESS),
]


class _ADAPTER_ADDRESSES(ctypes.Structure):
    pass


# 只定义到 FriendlyName 之前的字段，偏移与 Windows 原生结构一致
_ADAPTER_ADDRESSES._fields_ = [
    ("Length", ctypes.c_ulong),
    ("IfIndex", ctypes.c_ulong),
    ("Next", ctypes.POINTER(_ADAPTER_ADDRESSES)),
    ("AdapterName", ctypes.c_char_p),
    ("FirstUnicastAddress", ctypes.POINTER(_UNICAST_ADDRESS)),
    ("FirstAnycastAddress", ctypes.c_void_p),
    ("FirstMulticastAddress", ctypes.c_void_p),
    ("FirstDnsServerAddress", ctypes.c_void_p),
    ("DnsSuffix", ctypes.c_wchar_p),
    ("Description", ctypes.c_wchar_p),
    ("FriendlyName", ctypes.c_wchar_p),
]


def _address_rank(ip, alias):
    """排序权重：Tailscale 优先，其次内网地址，最后其他。"""
    if ip.startswith("100.") or "tailscale" in alias.lower():
        return 0
    if ip.startswith(("192.168.", "10.", "172.")):
        return 1
    return 2


def get_ipv4_addresses():
    """枚举所有网卡的 IPv4，返回 [(ip, 网卡名)]，含 Tailscale / WLAN / 以太网。"""
    AF_INET = 2
    flags = 0x02 | 0x04 | 0x08  # 跳过 anycast / multicast / DNS 服务器
    size = ctypes.c_ulong(16 * 1024)
    buffer = None
    while True:
        buffer = ctypes.create_string_buffer(size.value)
        result = ctypes.windll.iphlpapi.GetAdaptersAddresses(
            ctypes.c_ulong(AF_INET),
            ctypes.c_ulong(flags),
            None,
            buffer,
            ctypes.byref(size),
        )
        if result == 0:
            break
        if result != 111:  # ERROR_BUFFER_OVERFLOW 之外都是失败
            return []

    found = []
    seen = set()
    node = ctypes.cast(buffer, ctypes.POINTER(_ADAPTER_ADDRESSES))
    while node:
        adapter = node.contents
        alias = adapter.FriendlyName or ""
        unicast = adapter.FirstUnicastAddress
        while unicast:
            entry = unicast.contents
            if entry.Address.lpSockaddr:
                sock = ctypes.cast(
                    entry.Address.lpSockaddr, ctypes.POINTER(_SOCKADDR_IN)
                ).contents
                if sock.sin_family == AF_INET:
                    ip = socket.inet_ntoa(bytes(bytearray(sock.sin_addr)))
                    if (
                        ip not in seen
                        and not ip.startswith("127.")
                        and not ip.startswith("169.254.")
                    ):
                        seen.add(ip)
                        found.append((ip, alias))
            unicast = entry.Next
        node = adapter.Next

    return sorted(found, key=lambda item: (_address_rank(item[0], item[1]), item[0]))


def copy_to_clipboard(text):
    try:
        subprocess.run(
            ["clip.exe"],
            input=text.encode("utf-8"),
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            check=False,
        )
        return True
    except Exception:
        return False


def show_message(text, title=APP_NAME):
    ctypes.windll.user32.MessageBoxW(0, text, title, 0x40)


def acquire_single_instance():
    """命名互斥体，防止重复启动出现两个托盘图标。"""
    handle = ctypes.windll.kernel32.CreateMutexW(None, False, MUTEX_NAME)
    if ctypes.windll.kernel32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS
        return None
    return handle


class TrayApp:
    def __init__(self):
        self.config = {}
        self.engine = None
        self.reminders = None
        self.updater = None
        self.usage = None
        self.usage_sync = None
        self.quiz = None
        self.popup = PopupManager()
        self.httpd = None
        self.error = ""
        self.port = 8765
        self.token = ""
        self.started_at = time.time()
        self._stop_flag = False
        self._addresses = []
        self._selected_ip = ""
        self.icon = pystray.Icon("tts-server", create_icon_image(), APP_NAME, menu=self._build_menu())

    # ---------- 菜单 ----------
    def _build_menu(self):
        items = [
            pystray.MenuItem(lambda item: self._status_text(), None, enabled=False),
            pystray.MenuItem(lambda item: self._address_item_text(), self._on_copy_address, default=True),
            pystray.Menu.SEPARATOR,
        ]
        if self._addresses:
            for ip, alias in self._addresses:
                items.append(
                    pystray.MenuItem(
                        self._address_label(ip, alias),
                        functools.partial(self._on_select_address, ip),
                        checked=lambda item, ip=ip: ip == self._selected_ip,
                        radio=True,
                    )
                )
        else:
            items.append(pystray.MenuItem("未检测到网络地址", None, enabled=False))
        items.extend([
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(
                "弹窗提示",
                self._on_toggle_popup,
                checked=lambda item: bool(self.config.get("show_popup", True)),
            ),
            pystray.MenuItem(
                "开机启动",
                self._on_toggle_autostart,
                checked=lambda item: autostart_enabled(),
            ),
            pystray.MenuItem("隐藏托盘图标", self._on_hide_tray),
            pystray.MenuItem(
                "允许远程命令",
                self._on_toggle_exec,
                checked=lambda item: bool(self.config.get("enable_exec", True)),
            ),
            pystray.MenuItem("打开日志", self._on_open_logs),
            pystray.MenuItem("打开配置目录", self._on_open_config_dir),
            pystray.MenuItem("检查并安装更新", self._on_check_update),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("退出", self._on_quit),
        ])
        return pystray.Menu(*items)

    def _status_text(self):
        if self.error:
            return "启动失败：" + self.error[:38]
        if not self.engine:
            return "启动中…"
        try:
            status = self.engine.status()
        except Exception:
            status = {}
        parts = ["运行中 · 端口 %d" % self.port]
        if status.get("speaking"):
            parts.append("播报中")
        queued = status.get("queued") or 0
        if queued:
            parts.append("队列 %d" % queued)
        voice = str(status.get("voice") or "")
        if voice:
            short = voice.replace("Microsoft ", "").replace(" Desktop", "")
            parts.append(short)
        return " · ".join(parts)

    def _address_item_text(self):
        return "复制当前地址  %s" % self._http_url()

    def _address_label(self, ip, alias):
        mark = "● " if ip == self._selected_ip else "○ "
        return "%s%s:%d  %s" % (mark, ip, self.port, alias or "网络")

    def _http_url(self):
        return "http://%s:%d" % (self._selected_ip or "127.0.0.1", self.port)

    def _title_text(self):
        text = self._status_text()
        if self._selected_ip:
            text += " · %s:%d" % (self._selected_ip, self.port)
        return text

    def _refresh_addresses(self):
        """重新枚举网卡地址，返回地址列表或当前选择是否变化。"""
        addresses = get_ipv4_addresses()
        ips = [ip for ip, _ in addresses]
        old_ips = [ip for ip, _ in self._addresses]
        old_selected = self._selected_ip
        self._addresses = addresses
        if not ips:
            self._selected_ip = ""
        elif self._selected_ip not in ips:
            saved = str(self.config.get("advertised_host") or "")
            self._selected_ip = saved if saved in ips else ips[0]
            if saved and saved not in ips:
                log.info("原地址 %s 已不可用，改用 %s", saved, self._selected_ip)
        return ips != old_ips or self._selected_ip != old_selected

    def _on_select_address(self, ip, icon=None, item=None):
        if ip == self._selected_ip:
            return
        self._selected_ip = ip
        self.config["advertised_host"] = ip
        try:
            save_config(self.config)
        except Exception:
            log.warning("写入 config.json 失败")
        try:
            self.icon.title = self._title_text()
            self.icon.menu = self._build_menu()
        except Exception:
            pass
        log.info("当前服务地址切换为 %s", self._http_url())
        self._notify("已切换当前地址\n%s" % self._http_url())

    def _on_copy_address(self, icon=None, item=None):
        url = self._http_url()
        if copy_to_clipboard(url):
            self._notify("已复制 %s" % url)
        else:
            show_message(url, "服务地址")

    def _on_toggle_popup(self, icon=None, item=None):
        enabled = not bool(self.config.get("show_popup", True))
        self.config["show_popup"] = enabled
        try:
            save_config(self.config)
        except Exception:
            log.warning("写入 config.json 失败")
        try:
            self.icon.update_menu()
        except Exception:
            pass
        log.info("弹窗提示已%s", "开启" if enabled else "关闭")
        if not enabled:
            self.popup.hide()

    def _on_toggle_exec(self, icon=None, item=None):
        enabled = not bool(self.config.get("enable_exec", True))
        self.config["enable_exec"] = enabled
        try:
            save_config(self.config)
        except Exception:
            log.warning("写入 config.json 失败")
        try:
            self.icon.update_menu()
        except Exception:
            pass
        log.info("远程命令已%s", "允许" if enabled else "禁止")

    def _on_hide_tray(self, icon=None, item=None):
        """隐藏托盘图标（服务继续后台运行）。"""
        answer = ctypes.windll.user32.MessageBoxW(
            0,
            "隐藏后任务栏将不再显示托盘图标，服务仍在后台运行。\n\n"
            "恢复方法：再次启动本程序，按提示恢复显示。\n\n"
            "确定隐藏吗？",
            APP_NAME,
            0x04 | 0x30,  # MB_YESNO | MB_ICONWARNING
        )
        if answer != 6:  # IDYES
            return
        self.config["show_tray_icon"] = False
        try:
            save_config(self.config)
        except Exception:
            log.warning("写入 config.json 失败")
        try:
            self.icon.visible = False
        except Exception:
            log.exception("隐藏托盘图标失败")
            return
        log.info("托盘图标已隐藏，服务继续后台运行")

    def _sync_tray_visibility(self):
        """监视 config.json 中的 show_tray_icon，支持外部改配置后即时生效
        （再次启动程序恢复图标也走这条路径）。"""
        try:
            disk = load_config()
        except Exception:
            return
        desired = bool(disk.get("show_tray_icon", True))
        if desired == bool(self.icon.visible):
            return
        self.config["show_tray_icon"] = desired
        try:
            self.icon.visible = desired
            self.icon.update_menu()
            log.info("托盘图标已%s（依据 config.json）", "显示" if desired else "隐藏")
        except Exception:
            log.exception("切换托盘图标可见性失败")

    def _on_toggle_autostart(self, icon=None, item=None):
        enable = not autostart_enabled()
        try:
            set_autostart(enable)
        except Exception as exc:
            log.exception("设置开机启动失败")
            show_message("设置开机启动失败：%s" % exc, "错误")
            return
        try:
            self.icon.update_menu()
        except Exception:
            pass
        log.info("开机启动已%s（%s）", "开启" if enable else "关闭", autostart_command() if enable else "已移除注册表项")

    def _on_open_logs(self, icon=None, item=None):
        try:
            os.makedirs(LOG_DIR, exist_ok=True)
            os.startfile(LOG_DIR)
        except Exception as exc:
            show_message("打开日志目录失败：%s" % exc, "错误")

    def _on_open_config_dir(self, icon=None, item=None):
        try:
            os.startfile(BASE_DIR)
        except Exception as exc:
            show_message("打开目录失败：%s" % exc, "错误")

    def _on_check_update(self, icon=None, item=None):
        def worker():
            if not self.updater:
                return
            self._notify("正在检查更新…")
            outcome = self.updater.check(download=True)
            result = outcome.get("result") or {}
            if not outcome.get("ok"):
                self._notify("检查更新失败：" + (outcome.get("error") or "")[:60])
                return
            if not result.get("available"):
                self._notify("已是最新版本 %s" % self.updater.version)
                return
            if result.get("downloaded") and self.config.get("update_auto_install", True):
                self._notify("发现新版本 %s，正在重启更新" % result.get("remote"))
                self.updater.apply()
            else:
                self._notify("发现新版本 %s，请在配置中开启自动安装或用接口安装"
                             % result.get("remote"))
        threading.Thread(target=worker, daemon=True).start()

    def _on_quit(self, icon=None, item=None):
        self._stop_flag = True
        try:
            if self.httpd:
                self.httpd.shutdown()
                self.httpd.server_close()
        except Exception:
            pass
        try:
            if self.reminders:
                self.reminders.shutdown()
        except Exception:
            pass
        try:
            if self.quiz:
                self.quiz.shutdown()
        except Exception:
            pass
        try:
            if self.usage:
                self.usage.shutdown()
        except Exception:
            pass
        try:
            if self.usage_sync:
                self.usage_sync.shutdown()
        except Exception:
            pass
        try:
            if self.updater:
                self.updater.shutdown()
        except Exception:
            pass
        try:
            if self.engine:
                self.engine.shutdown()
        except Exception:
            pass
        try:
            if self.popup:
                self.popup.shutdown()
                self.popup.join(timeout=3)
        except Exception:
            pass
        log.info("托盘版服务端已退出")
        for handler in log.handlers:
            try:
                handler.flush()
            except Exception:
                pass
        try:
            self.icon.stop()
        except Exception:
            pass

    def _notify(self, message):
        try:
            self.icon.notify(message, APP_NAME)
        except Exception:
            pass

    # ---------- 启动 ----------
    def run(self):
        self.icon.run(setup=self._setup)

    def _setup(self, icon):
        try:
            self.config = load_config()
            setup_logging(self.config.get("log_level", "INFO"))
            log.info("托盘版服务端启动，根目录：%s", BASE_DIR)
            self.port = int(self.config.get("port") or 8765)
            self.token = str(self.config.get("token") or "")
            self._refresh_addresses()
            log.info("当前对外地址：%s", self._http_url())

            self.popup.start()
            self.engine = SpeechEngine(self.config, popup=self.popup)
            self.engine.start()
            # 定时提醒与弹题守护互斥：答题中不弹提醒（顺延到答完）；
            # 出题前先暂停前台视频，倒计时期间叠了答题窗口时临时放行本进程输入
            gate = threading.Lock()
            self.reminders = ReminderManager(self.popup, gate=gate)

            def _pause_before_quiz():
                # 倒计时弹窗出现时已经暂停过视频，这里再发一次会把视频重新播起来
                if not self.reminders.is_locking():
                    rc_control.pause_foreground_media()

            self.quiz = QuizGuard(InputLocker(), gate=gate,
                                  before_lock=_pause_before_quiz)
            self.reminders.locker.allow_own_when = self.quiz.is_window_visible
            self.reminders.set_quiz_busy(self.quiz.is_busy)
            self.reminders.set_quiz_visible(self.quiz.is_window_visible)
            self.usage = UsageTracker(
                self.popup,
                quiz_busy=self.quiz.is_busy,
                quiz_visible=self.quiz.is_window_visible,
                reminder_busy=self.reminders.is_locking,
                on_lock=self.reminders.suspend_for_usage,
            )
            self.reminders.set_usage_busy(self.usage.is_locking)
            self.quiz.blocked_by = lambda: self.reminders.is_locking() or self.usage.blocks_quiz()
            self.reminders.start()
            self.usage.start()
            self.usage_sync = UsageSync(self.usage, "pc", "tv")
            self.usage_sync.start()
            self.quiz.start()
            self.updater = Updater(self.config, BASE_DIR, tts_server.VERSION)
            self.updater.start()

            address = (str(self.config.get("host") or "0.0.0.0"), self.port)
            self.httpd = TtsHttpServer(address, TtsRequestHandler, self.config, self.engine,
                                       self.reminders, self.updater, self.quiz, self.usage)
            threading.Thread(
                target=self.httpd.serve_forever,
                kwargs={"poll_interval": 0.5},
                daemon=True,
                name="http-server",
            ).start()
            log.info("监听 http://%s:%s", address[0], address[1])
            # 自定义 setup 回调不会自动显示图标，必须显式设置可见性，
            # 否则 Shell_NotifyIcon 不会被调用。是否显示由 config.show_tray_icon 决定。
            show_icon = bool(self.config.get("show_tray_icon", True))
            icon.visible = show_icon
            try:
                icon.menu = self._build_menu()
            except Exception:
                pass
            if show_icon:
                self._notify("服务已启动，%s" % self._http_url())
            else:
                log.info("按配置隐藏托盘图标，服务在后台运行")
            # Windows 10/11 会把新图标默认折叠到“隐藏的图标”里，程序无法强制移到主区，
            # 因此首次运行提示一次位置，之后不再打扰（图标被隐藏时跳过）
            if show_icon and self.config.get("show_tray_tip", True):
                self.config["show_tray_tip"] = False
                try:
                    save_config(self.config)
                except Exception:
                    log.warning("写入 config.json 失败")
                threading.Thread(target=self._first_run_tip, daemon=True, name="tray-tip").start()
        except Exception as exc:
            self.error = str(exc)
            log.exception("托盘版启动失败")
            icon.icon = create_icon_image(COLOR_ERROR)
            icon.visible = True
            self._notify("启动失败：%s" % self.error)
        threading.Thread(target=self._tick, daemon=True, name="tray-ticker").start()

    def _first_run_tip(self):
        show_message(
            "服务端已在后台运行，图标在任务栏右下角。\n\n"
            "如果没直接看到，请点击任务栏上的 ^ 展开“隐藏的图标”，\n"
            "把图标拖到任务栏上即可常驻显示。\n\n"
            "右键该图标可查看/切换服务地址、打开日志或退出。"
        )

    def _tick(self):
        last = ""
        while not self._stop_flag:
            self._sync_tray_visibility()
            addresses_changed = self._refresh_addresses()
            current = self._title_text()
            if addresses_changed or current != last:
                last = current
                try:
                    self.icon.title = current
                    if addresses_changed:
                        self.icon.menu = self._build_menu()
                    else:
                        self.icon.update_menu()
                except Exception:
                    pass
            time.sleep(2)


def heal_after_update():
    """启动时自愈：修正自启路径，清理已应用更新留下的 new/old 残留。

    更新脚本若中途失败，目录里可能剩下 TtsServer.new.exe / TtsServer.old.exe；
    自启注册表也可能指向旧路径。每次启动顺手修正，避免"连不上 + 自启失效"。
    """
    try:
        exe = os.path.abspath(sys.executable)
        base = os.path.dirname(exe)
        if not getattr(sys, "frozen", False):
            return
        # 1) 自启项存在但路径不对 -> 重写为当前 exe
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as key:
                value, _ = winreg.QueryValueEx(key, RUN_VALUE_NAME)
            expected = '"%s"' % exe
            if value and os.path.normcase(value.strip('"')) != os.path.normcase(exe):
                with winreg.CreateKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as key:
                    winreg.SetValueEx(key, RUN_VALUE_NAME, 0, winreg.REG_SZ, expected)
        except OSError:
            pass  # 没开自启，无需处理
        except Exception:
            pass
        # 2) 当前 exe 已不旧于残留包，说明更新已应用/已回滚，可安全清理
        try:
            exe_mtime = os.path.getmtime(exe)
        except OSError:
            return
        for name in ("TtsServer.new.exe", "TtsServer.old.exe", "TtsServer.new.exe.tmp"):
            path = os.path.join(base, name)
            try:
                if os.path.exists(path) and exe_mtime >= os.path.getmtime(path):
                    os.remove(path)
            except OSError:
                pass
    except Exception:
        pass


def main():
    # windowed 模式下崩溃没有控制台输出，启用 faulthandler 把原生崩溃栈写入文件
    try:
        import faulthandler
        os.makedirs(LOG_DIR, exist_ok=True)
        _fault_fp = open(os.path.join(LOG_DIR, "crash.log"), "a", encoding="utf-8")
        faulthandler.enable(_fault_fp)
    except Exception:
        pass

    heal_after_update()
    mutex = acquire_single_instance()
    if mutex is None:
        # 已在运行：若托盘图标被隐藏，提供恢复入口
        try:
            config = load_config()
        except Exception:
            config = {}
        if not bool(config.get("show_tray_icon", True)):
            answer = ctypes.windll.user32.MessageBoxW(
                0,
                "TTS 服务端正在后台运行，托盘图标当前已隐藏。\n\n"
                "是：恢复显示托盘图标\n否：保持隐藏",
                APP_NAME,
                0x04 | 0x40,  # MB_YESNO | MB_ICONQUESTION
            )
            if answer == 6:  # IDYES
                config["show_tray_icon"] = True
                try:
                    save_config(config)
                    show_message("已恢复显示托盘图标，请在任务栏通知区域查看。", APP_NAME)
                except Exception as exc:
                    show_message("恢复托盘图标失败：%s" % exc, "错误")
        else:
            show_message("TTS 服务端已在运行，请查看任务栏通知区域。", "提示")
        return

    app = TrayApp()
    try:
        app.run()
        try:
            log.info("icon.run 已返回，进程即将退出")
            for handler in log.handlers:
                handler.flush()
        except Exception:
            pass
    finally:
        if mutex:
            ctypes.windll.kernel32.CloseHandle(mutex)
        # 跳过解释器收尾：tkinter 子线程留下的 Tcl 异步处理器会在
        # Py_Finalize 时触发 "Tcl_AsyncDelete: wrong thread" 崩溃弹框
        os._exit(0)


if __name__ == "__main__":
    main()
