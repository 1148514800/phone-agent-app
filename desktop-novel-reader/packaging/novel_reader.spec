# -*- mode: python ; coding: utf-8 -*-
"""Cross-platform PyInstaller spec for Novel Reader v0.1.5 (Windows, macOS & Linux)."""

import os
from pathlib import Path
import sys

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


def _collect_windows_msvc_runtime() -> list[tuple[str, str]]:
    """Explicitly bundle Visual C++ 2015-2022 runtime DLLs required by Qt6Core.dll.

    Prevents 'ImportError: DLL load failed while importing QtCore' on clean Windows
    machines or Wine environments without VC++ Redistributable preinstalled.
    """
    if sys.platform != "win32":
        return []

    dll_names = (
        "vcruntime140.dll",
        "vcruntime140_1.dll",
        "msvcp140.dll",
        "msvcp140_1.dll",
        "msvcp140_2.dll",
        "concrt140.dll",
    )
    search_dirs = [
        Path(os.environ.get("SystemRoot", r"C:\Windows")) / "System32",
        Path(sys.base_prefix),
        Path(sys.prefix),
    ]
    bundled: list[tuple[str, str]] = []
    seen: set[str] = set()
    for name in dll_names:
        for directory in search_dirs:
            candidate = directory / name
            if candidate.is_file() and name not in seen:
                bundled.append((str(candidate), "."))
                seen.add(name)
                break
    return bundled


a = Analysis(
    [ENTRY],
    pathex=[str(ROOT / "src")],
    binaries=_collect_windows_msvc_runtime(),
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
            "CFBundleShortVersionString": "0.1.5",
            "CFBundleVersion": "0.1.5",
            "LSUIElement": True,
            "NSHighResolutionCapable": True,
        },
    )
