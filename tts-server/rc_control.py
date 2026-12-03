"""远程桌面底层能力：屏幕采集 + 鼠标键盘注入。

被 tts_server.py 复用（/rc/* 接口），也可被独立脚本导入。
仅支持 Windows。
"""

import ctypes
import io
import logging
import os
import threading
import time
from ctypes import wintypes

from PIL import ImageGrab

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

# 64 位 Windows 上 ULONG_PTR 是 8 字节，用 c_ulong（4 字节）会让 INPUT 结构偏小，
# SendInput 直接返回 0，表现为鼠标能动但点击/滚轮/键盘全部无效。
ULONG_PTR = ctypes.c_size_t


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

BUTTON_DOWN = {"left": MOUSEEVENTF_LEFTDOWN, "right": MOUSEEVENTF_RIGHTDOWN,
               "middle": MOUSEEVENTF_MIDDLEDOWN}
BUTTON_UP = {"left": MOUSEEVENTF_LEFTUP, "right": MOUSEEVENTF_RIGHTUP,
             "middle": MOUSEEVENTF_MIDDLEUP}


def virtual_rect():
    """返回虚拟桌面 (x, y, width, height)。"""
    return (user32.GetSystemMetrics(SM_XVIRTUALSCREEN),
            user32.GetSystemMetrics(SM_YVIRTUALSCREEN),
            user32.GetSystemMetrics(SM_CXVIRTUALSCREEN),
            user32.GetSystemMetrics(SM_CYVIRTUALSCREEN))


user32.SendInput.argtypes = [wintypes.UINT, ctypes.POINTER(INPUT), ctypes.c_int]
user32.SendInput.restype = wintypes.UINT
user32.PeekMessageW.argtypes = [ctypes.POINTER(wintypes.MSG), wintypes.HWND,
                                wintypes.UINT, wintypes.UINT, wintypes.UINT]

_tls = threading.local()


def _ensure_message_queue():
    """工作线程第一次注入前先建消息队列。

    普通后台线程没有用户消息队列，SendInput 的按键/点击会返回 0（只有滚轮和
    指针移动不受影响），表现为能移动光标但点不动。先 PeekMessage 建立队列即可。
    """
    if getattr(_tls, "ready", False):
        return
    msg = wintypes.MSG()
    user32.PeekMessageW(ctypes.byref(msg), None, 0, 0, 0)
    _tls.ready = True


def _send_inputs(inputs):
    count = len(inputs)
    if not count:
        return 0
    _ensure_message_queue()
    array = (INPUT * count)(*inputs)
    sent = user32.SendInput(count, ctypes.cast(array, ctypes.POINTER(INPUT)),
                            ctypes.sizeof(INPUT))
    if sent != count:
        logging.getLogger("tts").warning(
            "SendInput 失败：%d/%d，错误码 %s，INPUT 大小 %d",
            sent, count, ctypes.get_last_error(), ctypes.sizeof(INPUT))
    return sent


def _mouse_event(flags, data=0):
    mi = MOUSEINPUT(0, 0, data, flags, 0, 0)
    return _send_inputs([INPUT(INPUT_MOUSE, _INPUTUNION(mi=mi))])


def move_pointer(nx, ny):
    """归一化坐标 (0~1) 映射到整个虚拟桌面。"""
    vx, vy, vw, vh = virtual_rect()
    px = int(vx + max(0.0, min(1.0, nx)) * max(0, vw - 1))
    py = int(vy + max(0.0, min(1.0, ny)) * max(0, vh - 1))
    user32.SetCursorPos(px, py)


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
    _send_inputs([INPUT(INPUT_KEYBOARD, _INPUTUNION(ki=KEYBDINPUT(vk, 0, flags, 0, 0)))])


def send_key_combo(keys):
    """按顺序按下 keys，再逆序释放，如 ["ctrl","c"]。返回按下的键数。"""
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
    """以 Unicode 方式逐字符输入（支持中文）。返回写入的 UTF-16 单元数。"""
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


VK_SPACE = 0x20
VK_MEDIA_PLAY_PAUSE = 0xB3

# 会响应空格暂停的窗口类名（小写前缀匹配）。
# Chrome_WidgetWin_1 也是 VS Code / Trae 等 Electron 应用的类名，所以浏览器
# 还要再看窗口标题，否则会把空格打进编辑器。
MEDIA_WINDOW_CLASSES = (
    "potplayer",              # PotPlayer
    "vlc",                    # VLC 3
    "qt5qwindowicon",         # VLC 3 (Qt)
    "qt6qwindowicon",         # VLC 4
    "mpv",
    "wmplayerapp",            # Windows Media Player
    "mediaplayerclassicw",    # MPC-HC
    "mpc-hc",
)
BROWSER_WINDOW_CLASSES = (
    "chrome_widgetwin_1",     # Chrome / Edge / Brave / Electron
    "mozilla",                # Firefox
    "operaglobalwindowclass",  # Opera
)
BROWSER_TITLE_WORDS = ("chrome", "edge", "firefox", "brave", "opera", "浏览器")


def pause_foreground_media():
    """暂停正在播放的视频，返回是否发送了按键。

    弹窗/出题前调用：前台是浏览器或常见播放器时发空格（精确暂停）；
    其他窗口（包括我们自己的弹窗、不认识的播放器）改用系统多媒体暂停键，
    它不依赖焦点、也不会往编辑框里插字符。
    """
    logger = logging.getLogger("tts")
    hwnd = user32.GetForegroundWindow()
    class_name = ""
    title_text = ""
    if hwnd:
        buffer = ctypes.create_unicode_buffer(256)
        user32.GetClassNameW(hwnd, buffer, 256)
        class_name = buffer.value or ""
        title = ctypes.create_unicode_buffer(512)
        user32.GetWindowTextW(hwnd, title, 512)
        title_text = title.value or ""

    pid = wintypes.DWORD()
    if hwnd:
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    own_window = bool(hwnd) and pid.value == os.getpid()
    name = class_name.lower()

    use_space = False
    if not own_window:
        if any(name.startswith(prefix) for prefix in BROWSER_WINDOW_CLASSES):
            text = title_text.lower()
            use_space = any(word in text for word in BROWSER_TITLE_WORDS)
        elif any(name.startswith(prefix) for prefix in MEDIA_WINDOW_CLASSES):
            use_space = True

    if use_space:
        _key_input(VK_SPACE, False)
        time.sleep(0.02)
        _key_input(VK_SPACE, True)
        logger.info("已向前台窗口 %s 发送空格，暂停视频", class_name)
        return True

    # 多媒体暂停键兜底：前台是我们自己的弹窗或识别不出播放器时也能暂停
    _key_input(VK_MEDIA_PLAY_PAUSE, False)
    time.sleep(0.02)
    _key_input(VK_MEDIA_PLAY_PAUSE, True)
    logger.info("前台窗口 %s（%s）不是播放器，已发送多媒体暂停键",
                class_name or "无", title_text[:40])
    return True


class FrameSource:
    """屏幕帧采集，按 fps 限流并缓存上一帧，避免多客户端重复截图。"""

    def __init__(self, config):
        self.config = config
        self.lock = threading.Lock()
        self.last_ts = 0.0
        self.last_jpeg = b""
        self.last_size = (0, 0)
        self.last_quality = None
        self.last_width = None
        self.frames = 0
        self.failures = 0
        self.started = time.time()

    def _int(self, value, key, default, low, high):
        try:
            number = int(value)
        except (TypeError, ValueError):
            number = int(self.config.get(key) or default)
        return max(low, min(high, number))

    def grab(self, quality=None, max_width=None):
        """返回 (jpeg_bytes, width, height)。"""
        q = self._int(quality, "rc_jpeg_quality", 60, 20, 95)
        mw = self._int(max_width, "rc_max_width", 1600, 320, 3840)
        fps = float(self.config.get("rc_fps_limit") or 15)
        min_interval = 1.0 / max(1.0, fps)

        with self.lock:
            now = time.time()
            if (self.last_jpeg and now - self.last_ts < min_interval
                    and self.last_quality == q and self.last_width == mw):
                return self.last_jpeg, self.last_size[0], self.last_size[1]
            try:
                image = ImageGrab.grab(all_screens=True)
            except Exception:
                self.failures += 1
                if self.last_jpeg:
                    return self.last_jpeg, self.last_size[0], self.last_size[1]
                raise
            if image.width > mw:
                ratio = mw / float(image.width)
                image = image.resize((mw, max(1, int(image.height * ratio))), 1)
            buffer = io.BytesIO()
            image.convert("RGB").save(buffer, format="JPEG", quality=q, optimize=False)
            data = buffer.getvalue()
            self.last_jpeg = data
            self.last_size = (image.width, image.height)
            self.last_ts = now
            self.last_quality = q
            self.last_width = mw
            self.frames += 1
            return data, image.width, image.height

    def stats(self):
        elapsed = max(0.001, time.time() - self.started)
        return {
            "frames": self.frames,
            "fps_avg": round(self.frames / elapsed, 2),
            "failures": self.failures,
        }
