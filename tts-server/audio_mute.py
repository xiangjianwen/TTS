"""答题期间静音 Windows 系统声音。

用 ctypes 调 Core Audio 的 IAudioEndpointVolume，不依赖 pycaw/comtypes，
打包成 exe 后也能用。静音前的状态会被记住，答完原样恢复。
"""

import atexit
import ctypes
import logging
import os
import threading
import time

log = logging.getLogger("tts.audio_mute")

_ole32 = ctypes.windll.ole32


class _GUID(ctypes.Structure):
    _fields_ = [("Data1", ctypes.c_uint32),
                ("Data2", ctypes.c_uint16),
                ("Data3", ctypes.c_uint16),
                ("Data4", ctypes.c_ubyte * 8)]

    def __init__(self, text):
        super().__init__()
        parts = text.strip("{}").split("-")
        self.Data1 = int(parts[0], 16)
        self.Data2 = int(parts[1], 16)
        self.Data3 = int(parts[2], 16)
        for i, byte in enumerate(bytes.fromhex(parts[3] + parts[4])):
            self.Data4[i] = byte


CLSID_MMDeviceEnumerator = _GUID("BCDE0395-E52F-467C-8E3D-C4579291692E")
IID_IMMDeviceEnumerator = _GUID("A95664D2-9614-4F35-A746-DE8DB63617E6")
IID_IAudioEndpointVolume = _GUID("5CDF2C82-841E-4546-9722-0CF74078229A")

_CLSCTX_ALL = 0x17
_COINIT_APARTMENTTHREADED = 0x2
_E_RENDER = 0
_E_MULTIMEDIA = 1

# 虚表下标（含 IUnknown 的 3 个方法）
_VT_GET_DEFAULT_ENDPOINT = 4   # IMMDeviceEnumerator
_VT_ACTIVATE = 3               # IMMDevice
_VT_SET_MUTE = 14              # IAudioEndpointVolume
_VT_GET_MUTE = 15
_VT_RELEASE = 2

_lock = threading.RLock()
_saved = None      # None 表示当前没接管静音；否则记录静音前的状态


def _vtable(ptr):
    return ctypes.cast(ptr, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents


def _call(ptr, index, restype, *argtypes):
    proto = ctypes.WINFUNCTYPE(restype, ctypes.c_void_p, *argtypes)
    return proto(_vtable(ptr)[index])


def _apply(muted):
    """把系统设成 muted；返回操作前的静音状态，失败返回 None。

    muted 为 None 时只读取当前状态，不做修改。
    """
    co_init = False
    enum = ctypes.c_void_p()
    device = ctypes.c_void_p()
    vol = ctypes.c_void_p()
    try:
        hr = _ole32.CoInitializeEx(None, _COINIT_APARTMENTTHREADED)
        co_init = hr in (0, 1)
        hr = _ole32.CoCreateInstance(
            ctypes.byref(CLSID_MMDeviceEnumerator), None, _CLSCTX_ALL,
            ctypes.byref(IID_IMMDeviceEnumerator), ctypes.byref(enum))
        if hr != 0 or not enum:
            return None
        hr = _call(enum, _VT_GET_DEFAULT_ENDPOINT, ctypes.c_long,
                   ctypes.c_int, ctypes.c_int,
                   ctypes.POINTER(ctypes.c_void_p))(
            enum, _E_RENDER, _E_MULTIMEDIA, ctypes.byref(device))
        if hr != 0 or not device:
            return None
        hr = _call(device, _VT_ACTIVATE, ctypes.c_long,
                   ctypes.POINTER(_GUID), ctypes.c_uint32, ctypes.c_void_p,
                   ctypes.POINTER(ctypes.c_void_p))(
            device, ctypes.byref(IID_IAudioEndpointVolume), _CLSCTX_ALL, None,
            ctypes.byref(vol))
        if hr != 0 or not vol:
            return None

        current = ctypes.c_int(0)
        hr = _call(vol, _VT_GET_MUTE, ctypes.c_long,
                   ctypes.POINTER(ctypes.c_int))(vol, ctypes.byref(current))
        if hr != 0:
            return None
        previous = bool(current.value)
        if muted is not None and muted != previous:
            hr = _call(vol, _VT_SET_MUTE, ctypes.c_long,
                       ctypes.c_int, ctypes.c_void_p)(
                vol, 1 if muted else 0, None)
            if hr != 0:
                return None
        return previous
    except Exception:
        log.exception("访问系统音频失败")
        return None
    finally:
        for ptr in (vol, device, enum):
            if ptr:
                try:
                    _call(ptr, _VT_RELEASE, ctypes.c_ulong)(ptr)
                except Exception:
                    pass
        if co_init:
            _ole32.CoUninitialize()


def is_muted():
    """当前系统是否静音；读取失败返回 None。"""
    return _apply(None)


def mute():
    """答题开始时调用：静音并记住原状态（可重复调用）。"""
    global _saved
    with _lock:
        if _saved is not None:
            return True
        previous = _apply(True)
        if previous is None:
            log.warning("答题静音失败：无法访问系统音频")
            return False
        _saved = previous
        log.info("答题期间已关闭系统声音")
        return True


def restore():
    """答题结束时调用：恢复静音前的状态。"""
    global _saved
    with _lock:
        if _saved is None:
            return
        _apply(_saved)
        _saved = None
        log.info("已恢复系统声音")


_effect_lock = threading.Lock()

# 自定义音效最长播放时长，避免临时放行的系统声音长时间漏出
MAX_EFFECT_SECONDS = 3.0


def _mci_play(path, volume):
    """用系统 MCI 播放 mp3/wav，音量 0-100，最多 3 秒。"""
    winmm = ctypes.windll.winmm
    alias = "quizsfx%d" % (int(time.time() * 1000) % 1000000)

    def call(command):
        buf = ctypes.create_unicode_buffer(256)
        code = winmm.mciSendStringW(command, buf, 255, None)
        return code, buf.value

    if call('open "%s" alias %s' % (path, alias))[0] != 0:
        return False
    try:
        level = max(0, min(1000, int(volume) * 10))
        call("setaudio %s volume to %d" % (alias, level))
        if call("play %s" % alias)[0] != 0:
            return False
        deadline = time.time() + MAX_EFFECT_SECONDS
        while time.time() < deadline:
            if call("status %s mode" % alias)[1].strip() != "playing":
                return True
            time.sleep(0.05)
        call("stop %s" % alias)
        return True
    finally:
        call("close %s" % alias)


def _play_effect(path, alias, volume):
    """答题期间系统处于静音状态，播报音效时临时放行，播完重新静音。"""
    import winsound

    with _effect_lock:
        with _lock:
            # 原本就是静音（_saved 为 True）时保持静音，不替用户打开声音
            muted_here = _saved is not None and not _saved
            if muted_here:
                _apply(False)
        try:
            played = False
            if path and os.path.exists(path):
                played = _mci_play(path, volume)
            if not played:
                winsound.PlaySound(
                    alias,
                    winsound.SND_ALIAS | winsound.SND_ASYNC | winsound.SND_NODEFAULT,
                )
                if muted_here:
                    time.sleep(0.8)   # 系统音效拿不到时长，固定等一小段
        except Exception:
            log.exception("播放答题音效失败")
        finally:
            if muted_here:
                with _lock:
                    if _saved is not None:
                        _apply(True)


def play_effect(path="", alias="SystemAsterisk", volume=100):
    """异步播放音效：有自定义文件用 MCI 并应用音量，否则用系统提示音。"""
    threading.Thread(target=_play_effect, args=(path, alias, volume), daemon=True,
                     name="quiz-sound").start()


atexit.register(restore)
