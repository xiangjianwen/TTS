# -*- mode: python ; coding: utf-8 -*-
import os

from PyInstaller.utils.hooks import collect_dynamic_libs
from PyInstaller.utils.hooks import collect_submodules

datas = [('quiz.db', '.')]

# WebDAV 账号随 exe 一起打包，运行时从 _MEIPASS 读取
if os.path.exists('webdav_secret.json'):
    datas.append(('webdav_secret.json', '.'))
binaries = []
hiddenimports = ['PIL.ImageDraw', 'PIL.ImageGrab', 'PIL.Image', 'rc_control', 'updater', 'quiz_guard', 'audio_mute', 'online_bank', 'sudoku', 'sudoku_panel']
binaries += collect_dynamic_libs('pythoncom')
binaries += collect_dynamic_libs('pywintypes')
hiddenimports += collect_submodules('pystray')
hiddenimports += ['win32com', 'win32com.client', 'win32com.client.dynamic']


a = Analysis(
    ['tray_server.py'],
    pathex=[],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=['av', 'numpy', 'sounddevice', 'scipy', 'matplotlib', 'pandas'],
    noarchive=False,
    optimize=0,
)
# 音频改用系统 MCI 播放，Pillow 的 AVIF 插件不需要
a.binaries = [b for b in a.binaries if 'pil\\_avif' not in b[0].lower()]
# 剪掉用不到的 pywin32 扩展（界面/测试/AX 脚本）
UNUSED_PYWIN = ('pythonwin', 'win32com\\test', 'win32com\\axscript',
                'win32com\\axcontrol', 'win32com\\mapifor', 'win32com\\demos')
a.binaries = [
    b for b in a.binaries
    if not any(key in b[0].lower() for key in UNUSED_PYWIN)
]
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='TtsServer',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=['tray.ico'],
)
