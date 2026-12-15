# -*- mode: python ; coding: utf-8 -*-
"""Cross-platform PyInstaller spec for Novel Reader v0.1.1 (macOS & Windows)."""

import sys
from pathlib import Path

ROOT = Path(SPECPATH).resolve().parent
ENTRY = str(ROOT / "src" / "novel_reader" / "main.py")

EXCLUDED_MODULES = [
    "tkinter",
    "unittest",
    "pytest",
    "PySide6.QtNetwork",
    "PySide6.QtOpenGL",
    "PySide6.QtOpenGLWidgets",
    "PySide6.QtSql",
    "PySide6.QtTest",
    "PySide6.QtXml",
    "PySide6.QtQml",
    "PySide6.QtQuick",
    "PySide6.QtQuickWidgets",
    "PySide6.QtSvg",
    "PySide6.QtSvgWidgets",
]

a = Analysis(
    [ENTRY],
    pathex=[str(ROOT / "src")],
    binaries=[],
    datas=[],
    hiddenimports=[
        "novel_reader.platform.macos",
        "novel_reader.platform.windows",
    ],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=EXCLUDED_MODULES,
    noarchive=False,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="NovelReader",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    name="NovelReader",
)

if sys.platform == "darwin":
    app = BUNDLE(
        coll,
        name="NovelReader.app",
        icon=None,
        bundle_identifier="com.novelreader.desktop",
        info_plist={
            "CFBundleName": "Novel Reader",
            "CFBundleDisplayName": "Novel Reader",
            "CFBundleShortVersionString": "0.1.1",
            "CFBundleVersion": "0.1.1",
            "LSUIElement": True,
            "NSHighResolutionCapable": True,
        },
    )
