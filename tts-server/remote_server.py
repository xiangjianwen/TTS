"""TTS 远程控制服务端 v2

提供屏幕画面推送与鼠标/键盘注入，供安卓客户端远程控制桌面。
配置：remote_config.json（与 tts_server.py 的 config.json 相互独立）
"""

import base64
import ctypes
import io
import json
import logging
import logging.handlers
import os
import socket
import sys
import threading
import time
from ctypes import wintypes
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from PIL import Image, ImageDraw, ImageGrab

if getattr(sys, "frozen", False):
    BASE_DIR = os.path.dirname(os.path.abspath(sys.executable))
else:
    BASE_DIR = os.path.dirname(os.path.abspath(__file__))
CONFIG_PATH = os.path.join(BASE_DIR, "remote_config.json")
LOG_DIR = os.path.join(BASE_DIR, "logs")

APP_NAME = "TTS 远程控制 v2"

DEFAULT_CONFIG = {
    "host": "0.0.0.0",
    "port": 8766,
    "token": "change-me",
    "jpeg_quality": 60,
    "max_width": 1600,
    "fps_limit": 15,
    "show_tray_icon": True,
    "log_level": "INFO",
}

log = logging.getLogger("remote")

# ---------------- Windows 输入注入 ----------------

user32 = ctypes.WinDLL("user32", use_last_error=True)

INPUT_MOUSE = 0
INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_MIDDLEDOWN = 0x0020
MOUSEEVENTF_MIDDLEUP = 0x0040
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_HWHEEL = 0x1000

SM_XVIRTUALSCREEN = 76
SM_YVIRTUALSCREEN = 77
SM_CXVIRTUALSCREEN = 78
SM_CYVIRTUALSCREEN = 79

ULONG_PTR = ctypes.c_ulong


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG),
                ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
                ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
                ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
                ("dwExtraInfo", ULONG_PTR)]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD),
                ("wParamH", wintypes.WORD)]


class _INPUTUNION(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", wintypes.DWORD), ("union", _INPUTUNION)]


VK = {
    "backspace": 0x08, "tab": 0x09, "enter": 0x0D, "esc": 0x1B,
    "space": 0x20, "pageup": 0x21, "pagedown": 0x22, "end": 0x23,
    "home": 0x24, "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28,
    "insert": 0x2D, "delete": 0x2E,
    "shift": 0x10, "ctrl": 0x11, "alt": 0x12, "win": 0x5B,
    "capslock": 0x14, "printscreen": 0x2C,
}
for _i in range(1, 13):
    VK["f%d" % _i] = 0x6F + _i


def _virtual_rect():
    return (user32.GetSystemMetrics(SM_XVIRTUALSCREEN),
            user32.GetSystemMetrics(SM_YVIRTUALSCREEN),
            user32.GetSystemMetrics(SM_CXVIRTUALSCREEN),
            user32.GetSystemMetrics(SM_CYVIRTUALSCREEN))


def _send_inputs(inputs):
    n = len(inputs)
    if not n:
        return
    arr = (INPUT * n)(*inputs)
    user32.SendInput(n, ctypes.byref(arr), ctypes.sizeof(INPUT))


def _mouse_event(flags, data=0):
    mi = MOUSEINPUT(0, 0, data, flags, 0, 0)
    _send_inputs([INPUT(INPUT_MOUSE, _INPUTUNION(mi=mi))])


def move_pointer(nx, ny):
    """归一化坐标 (0~1) 映射到整个虚拟桌面。"""
    vx, vy, vw, vh = _virtual_rect()
    px = int(vx + max(0.0, min(1.0, nx)) * max(0, vw - 1))
    py = int(vy + max(0.0, min(1.0, ny)) * max(0, vh - 1))
    user32.SetCursorPos(px, py)


BUTTON_DOWN = {"left": MOUSEEVENTF_LEFTDOWN, "right": MOUSEEVENTF_RIGHTDOWN,
               "middle": MOUSEEVENTF_MIDDLEDOWN}
BUTTON_UP = {"left": MOUSEEVENTF_LEFTUP, "right": MOUSEEVENTF_RIGHTUP,
             "middle": MOUSEEVENTF_MIDDLEUP}


def mouse_button(button, down):
    flags = (BUTTON_DOWN if down else BUTTON_UP).get(button or "left")
    if flags:
        _mouse_event(flags)


def mouse_wheel(delta):
    _mouse_event(MOUSEEVENTF_WHEEL, int(delta) & 0xFFFFFFFF)


def mouse_hwheel(delta):
    _mouse_event(MOUSEEVENTF_HWHEEL, int(delta) & 0xFFFFFFFF)


def _key_input(vk, up):
    flags = KEYEVENTF_KEYUP if up else 0
    ki = KEYBDINPUT(vk, 0, flags, 0, 0)
    _send_inputs([INPUT(INPUT_KEYBOARD, _INPUTUNION(ki=ki))])


def send_key_combo(keys):
    """按顺序按下 keys，再逆序释放。keys 为名称列表，如 ["ctrl","c"]。"""
    codes = []
    for name in keys or []:
        key = str(name).strip().lower()
        if key in VK:
            codes.append(VK[key])
        elif len(key) == 1:
            codes.append(ord(key.upper()))
    if not codes:
        return 0
    for code in codes:
        _key_input(code, False)
        time.sleep(0.02)
    for code in reversed(codes):
        _key_input(code, True)
        time.sleep(0.02)
    return len(codes)


def send_text(text):
    """以 Unicode 方式逐字符输入（支持中文）。"""
    count = 0
    for ch in str(text):
        data = ch.encode("utf-16-le")
        for i in range(0, len(data), 2):
            unit = int.from_bytes(data[i:i + 2], "little")
            down = KEYBDINPUT(0, unit, KEYEVENTF_UNICODE, 0, 0)
            up = KEYBDINPUT(0, unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, 0, 0)
            _send_inputs([INPUT(INPUT_KEYBOARD, _INPUTUNION(ki=down))])
            _send_inputs([INPUT(INPUT_KEYBOARD, _INPUTUNION(ki=up))])
            count += 1
    return count


# ---------------- 屏幕采集 ----------------


class FrameSource:
    def __init__(self, config):
        self.config = config
        self.lock = threading.Lock()
        self.last_ts = 0.0
        self.last_jpeg = b""
        self.last_size = (0, 0)
        self.frames = 0
        self.started = time.time()
        self.capture_failures = 0
        self.last_q = None
        self.last_mw = None

    def _quality(self, quality):
        try:
            q = int(quality)
        except (TypeError, ValueError):
            q = int(self.config.get("jpeg_quality") or 60)
        return max(20, min(95, q))

    def _max_width(self, max_width):
        try:
            w = int(max_width)
        except (TypeError, ValueError):
            w = int(self.config.get("max_width") or 1600)
        return max(320, min(3840, w))

    def grab(self, quality=None, max_width=None):
        """返回 (jpeg_bytes, width, height)；受 fps_limit 限制复用上一帧。"""
        q = self._quality(quality)
        mw = self._max_width(max_width)
        fps = float(self.config.get("fps_limit") or 15)
        min_interval = 1.0 / max(1.0, fps)

        with self.lock:
            now = time.time()
            if self.last_jpeg and now - self.last_ts < min_interval and self.last_q == q and self.last_mw == mw:
                return self.last_jpeg, self.last_size[0], self.last_size[1]
            try:
                img = ImageGrab.grab(all_screens=True)
            except Exception:
                self.capture_failures += 1
                if self.last_jpeg:
                    return self.last_jpeg, self.last_size[0], self.last_size[1]
                raise
            if img.width > mw:
                ratio = mw / float(img.width)
                img = img.resize((mw, max(1, int(img.height * ratio))), Image.BILINEAR)
            buf = io.BytesIO()
            img.convert("RGB").save(buf, format="JPEG", quality=q, optimize=False)
            data = buf.getvalue()
            self.last_jpeg = data
            self.last_size = (img.width, img.height)
            self.last_ts = now
            self.last_q = q
            self.last_mw = mw
            self.frames += 1
            return data, img.width, img.height

    def stats(self):
        elapsed = max(0.001, time.time() - self.started)
        return {
            "frames": self.frames,
            "fps_avg": round(self.frames / elapsed, 2),
            "failures": self.capture_failures,
        }


# ---------------- HTTP ----------------


def clamp(value, low, high):
    return max(low, min(high, value))


def load_config():
    config = dict(DEFAULT_CONFIG)
    if os.path.exists(CONFIG_PATH):
        try:
            with open(CONFIG_PATH, "r", encoding="utf-8") as fh:
                config.update(json.load(fh) or {})
        except Exception as exc:
            log.warning("读取配置失败，使用默认值：%s", exc)
    else:
        try:
            save_config(config)
        except Exception:
            pass
    return config


def save_config(config):
    data = {k: v for k, v in config.items() if not str(k).startswith("_")}
    with open(CONFIG_PATH, "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=2)


def setup_logging(level):
    os.makedirs(LOG_DIR, exist_ok=True)
    root = logging.getLogger()
    root.setLevel(getattr(logging, str(level).upper(), logging.INFO))
    fmt = logging.Formatter("%(asctime)s %(levelname)s %(message)s")
    file_handler = logging.handlers.RotatingFileHandler(
        os.path.join(LOG_DIR, "remote_server.log"),
        maxBytes=2 * 1024 * 1024, backupCount=3, encoding="utf-8")
    file_handler.setFormatter(fmt)
    if not root.handlers:
        root.addHandler(file_handler)
    if sys.stderr is not None:
        stream = logging.StreamHandler()
        stream.setFormatter(fmt)
        root.addHandler(stream)


def local_addresses():
    result = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in result:
                result.append(ip)
    except Exception:
        pass
    return result


class RcRequestHandler(BaseHTTPRequestHandler):
    server_version = "TtsRemote/2.0"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        log.debug("%s - %s", self.address_string(), fmt % args)

    # ---------- 基础 ----------
    def _read_json(self, max_bytes=4 * 1024 * 1024):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return {}
        if length > max_bytes:
            raise ValueError("请求体过大")
        return json.loads(self.rfile.read(length).decode("utf-8"))

    def _send_json(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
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
            self.close_connection = True
            self._send_json(401, {"ok": False, "error": "token 无效"})
            return False
        return True

    # ---------- 路由 ----------
    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)
        if path == "/health":
            self._send_json(200, {"ok": True, "service": "remote", "version": "2.0"})
            return
        if not self._guard():
            return
        try:
            if path == "/rc/info":
                self._handle_info()
            elif path == "/rc/screen":
                self._handle_screen(query)
            else:
                self._send_json(404, {"ok": False, "error": "接口不存在"})
        except Exception as exc:
            log.exception("处理 GET %s 失败", path)
            self._send_json(500, {"ok": False, "error": str(exc)})

    def do_POST(self):
        path = urlparse(self.path).path
        if not self._guard():
            return
        try:
            data = self._read_json()
            if path == "/rc/input":
                self._handle_input(data)
            elif path == "/rc/text":
                count = send_text(str(data.get("text") or ""))
                self._send_json(200, {"ok": True, "count": count})
            elif path == "/rc/key":
                keys = data.get("keys") or []
                try:
                    repeat = int(data.get("repeat") or 1)
                except (TypeError, ValueError):
                    repeat = 1
                repeat = max(1, min(200, repeat))
                count = 0
                for _ in range(repeat):
                    count += send_key_combo(keys)
                self._send_json(200, {"ok": bool(count), "count": count})
            else:
                self._send_json(404, {"ok": False, "error": "接口不存在"})
        except Exception as exc:
            log.exception("处理 POST %s 失败", path)
            self._send_json(500, {"ok": False, "error": str(exc)})

    # ---------- 处理 ----------
    def _handle_info(self):
        vx, vy, vw, vh = _virtual_rect()
        self._send_json(200, {
            "ok": True,
            "hostname": socket.gethostname(),
            "screen": {"width": vw, "height": vh, "x": vx, "y": vy},
            "config": {
                "jpeg_quality": self.server.config.get("jpeg_quality"),
                "max_width": self.server.config.get("max_width"),
                "fps_limit": self.server.config.get("fps_limit"),
            },
            "stats": self.server.frames.stats(),
        })

    def _handle_screen(self, query):
        quality = (query.get("quality") or [None])[0]
        max_width = (query.get("maxw") or [None])[0]
        data, width, height = self.server.frames.grab(quality, max_width)
        self._send_bytes(200, data, "image/jpeg",
                         {"X-Screen-W": width, "X-Screen-H": height})

    def _handle_input(self, data):
        kind = str(data.get("type") or "").lower()
        x = data.get("x")
        y = data.get("y")
        if x is not None and y is not None:
            move_pointer(float(x), float(y))
        if kind == "move":
            pass
        elif kind in ("down", "up"):
            mouse_button(data.get("button"), kind == "down")
        elif kind == "click":
            button = data.get("button") or "left"
            mouse_button(button, True)
            mouse_button(button, False)
        elif kind == "dblclick":
            button = data.get("button") or "left"
            for _ in range(2):
                mouse_button(button, True)
                mouse_button(button, False)
                time.sleep(0.04)
        elif kind == "scroll":
            mouse_wheel(int(data.get("delta") or 0))
        elif kind == "hscroll":
            mouse_hwheel(int(data.get("delta") or 0))
        else:
            self._send_json(400, {"ok": False, "error": "未知输入类型：%s" % kind})
            return
        self._send_json(200, {"ok": True})


class RcHttpServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, address, handler, config, frames):
        self.config = config
        self.frames = frames
        super().__init__(address, handler)

    def server_bind(self):
        self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        super().server_bind()


# ---------------- 托盘 ----------------


def create_icon_image():
    image = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((4, 8, 60, 44), radius=6, fill=(37, 99, 235, 255))
    draw.rectangle((10, 14, 54, 38), fill=(226, 232, 240, 255))
    draw.rectangle((28, 44, 36, 52), fill=(37, 99, 235, 255))
    draw.rectangle((18, 52, 46, 57), fill=(37, 99, 235, 255))
    draw.line((32, 20, 32, 32), fill=(220, 38, 38, 255), width=4)
    return image


def run_tray(config, httpd):
    try:
        import pystray
    except Exception as exc:
        log.warning("未能加载托盘组件：%s", exc)
        return False

    port = int(config.get("port") or 8766)
    addresses = local_addresses()

    def status_text(item=None):
        return "监听 0.0.0.0:%d" % port

    def address_text(item=None):
        if addresses:
            return "http://%s:%d" % (addresses[0], port)
        return "http://127.0.0.1:%d" % port

    def on_quit(icon=None, item=None):
        log.info("托盘退出")
        try:
            httpd.shutdown()
        except Exception:
            pass
        if icon:
            icon.stop()

    def on_hide(icon=None, item=None):
        log.info("隐藏托盘图标，服务继续运行")
        icon.visible = False

    menu = pystray.Menu(
        pystray.MenuItem(status_text, None, enabled=False),
        pystray.MenuItem(address_text, None, enabled=False),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("隐藏托盘图标", on_hide),
        pystray.MenuItem("退出", on_quit),
    )
    icon = pystray.Icon("tts-remote", create_icon_image(), APP_NAME, menu=menu)
    if not bool(config.get("show_tray_icon", True)):
        icon.visible = False
    icon.run()
    return True


def main():
    config = load_config()
    setup_logging(config.get("log_level") or "INFO")
    host = str(config.get("host") or "0.0.0.0")
    port = int(config.get("port") or 8766)

    frames = FrameSource(config)
    httpd = RcHttpServer((host, port), RcRequestHandler, config, frames)
    thread = threading.Thread(target=httpd.serve_forever, name="rc-http", daemon=True)
    thread.start()
    log.info("远程控制服务端已启动：%s:%d（画面 %dpx / %dfps）",
             host, port, int(config.get("max_width") or 1600),
             int(config.get("fps_limit") or 15))

    console_mode = "--console" in sys.argv
    if console_mode or not run_tray(config, httpd):
        try:
            while True:
                time.sleep(1)
        except KeyboardInterrupt:
            pass
    httpd.shutdown()


if __name__ == "__main__":
    main()
