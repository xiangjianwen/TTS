# -*- mode: python ; coding: utf-8 -*-
from PyInstaller.utils.hooks import collect_dynamic_libs
from PyInstaller.utils.hooks import collect_submodules
from PyInstaller.utils.hooks import collect_all

datas = [('quiz.db', '.')]
binaries = []
hiddenimports = ['PIL.ImageDraw', 'PIL.ImageGrab', 'PIL.Image', 'rc_control', 'updater', 'quiz_guard']
binaries += collect_dynamic_libs('pythoncom')
binaries += collect_dynamic_libs('pywintypes')
hiddenimports += collect_submodules('pystray')
hiddenimports += ['win32com', 'win32com.client', 'win32com.client.dynamic']
tmp_ret = collect_all('av')
datas += tmp_ret[0]; binaries += tmp_ret[1]; hiddenimports += tmp_ret[2]


a = Analysis(
    ['tray_server.py'],
    pathex=[],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=['numpy', 'sounddevice', 'scipy', 'matplotlib', 'pandas'],
    noarchive=False,
    optimize=0,
)
# 只保留音频解码需要的 FFmpeg 组件，剔除纯视频/编码器 DLL（体积大头）
VIDEO_ONLY = (
    'libx265', 'libaom', 'avfilter', 'libvpx', 'libx264', 'libdav1d',
    'libwebp', 'swscale', 'libtwolame', 'libmp3lame', 'libvorbisenc',
    'postproc', 'avdevice', 'libspeex',
)
a.binaries = [
    b for b in a.binaries
    if not any(key in b[0].lower() for key in VIDEO_ONLY)
]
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
    name='TtsDebug',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=True,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=['tray.ico'],
)
