"""Platform factory returning OS-appropriate window and hotkey adapters."""

from __future__ import annotations

import sys

from novel_reader.platform.base import (
    GlobalHotkeyManager,
    HotkeyRegistrationResult,
    PlatformWindowAdapter,
)


def create_window_adapter() -> PlatformWindowAdapter:
    if sys.platform == "darwin":
        from novel_reader.platform.macos import MacOSWindowAdapter

        return MacOSWindowAdapter()
    if sys.platform == "win32":
        from novel_reader.platform.windows import WindowsWindowAdapter

        return WindowsWindowAdapter()
    return PlatformWindowAdapter()


def create_hotkey_manager() -> GlobalHotkeyManager:
    if sys.platform == "darwin":
        from novel_reader.platform.macos import MacOSHotkeyManager

        return MacOSHotkeyManager()
    if sys.platform == "win32":
        from novel_reader.platform.windows import WindowsHotkeyManager

        return WindowsHotkeyManager()
    return GlobalHotkeyManager()


__all__ = [
    "GlobalHotkeyManager",
    "HotkeyRegistrationResult",
    "PlatformWindowAdapter",
    "create_hotkey_manager",
    "create_window_adapter",
]
