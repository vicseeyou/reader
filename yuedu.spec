# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller 打包配置（Windows 桌面版，onedir）。

用法（在 yuedu 目录下，用项目的 .venv）：
    .venv\\Scripts\\pyinstaller.exe --noconfirm --clean yuedu.spec

产物：
    dist\\阅读器\\阅读器.exe  +  dist\\阅读器\\_internal\\

安装目录 = dist\\阅读器 整个目录，旁边再放：
    .jdk\\                         JRE 17（bin\\java.exe）
    vendor\\unidbg-boot-server-*.jar  签名服务
运行时的 data\\、out\\、vendor\\signer-ui.log 会生成在 exe 同级目录。
"""
import sys
from pathlib import Path

PROJECT = Path(SPECPATH)
ICON = PROJECT / "assets" / "reader.ico"

# 用 conda 的 Python 建的 venv 里，OpenSSL / libffi / expat 等 DLL 在
# <base_prefix>\Library\bin 下，PyInstaller 不会自动找到，需要手动带上。
_EXTRA_DLL_NAMES = [
    "libssl-3-x64.dll", "libcrypto-3-x64.dll", "ffi.dll",
    "libexpat.dll", "liblzma.dll", "libbz2.dll",
]
_extra_binaries = []
for _dir in (Path(sys.base_prefix) / "Library" / "bin", Path(sys.base_prefix) / "DLLs"):
    for _name in _EXTRA_DLL_NAMES:
        _p = _dir / _name
        if _p.exists():
            _extra_binaries.append((str(_p), "."))

a = Analysis(
    [str(PROJECT / "ui.py")],
    pathex=[str(PROJECT)],
    binaries=_extra_binaries,
    datas=[(str(PROJECT / "assets"), "assets")],
    hiddenimports=["pypdf"],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[
        "numpy", "PIL", "tkinter",
        "solve_font", "bridge",
        "PySide6.QtWebEngineCore", "PySide6.QtWebEngineWidgets", "PySide6.QtWebEngineQuick",
        "PySide6.QtQml", "PySide6.QtQuick", "PySide6.QtQuickWidgets", "PySide6.QtQuickControls2",
        "PySide6.Qt3DCore", "PySide6.Qt3DRender", "PySide6.Qt3DInput", "PySide6.Qt3DLogic",
        "PySide6.Qt3DExtras", "PySide6.Qt3DAnimation",
        "PySide6.QtCharts", "PySide6.QtDataVisualization", "PySide6.QtGraphs",
        "PySide6.QtMultimedia", "PySide6.QtMultimediaWidgets", "PySide6.QtSpatialAudio",
        "PySide6.QtDesigner", "PySide6.QtTest", "PySide6.QtUiTools",
    ],
    noarchive=False,
    optimize=0,
)
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="阅读器",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=str(ICON),
)
coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name="阅读器",
)
