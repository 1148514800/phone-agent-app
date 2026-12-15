"""Abstract platform adapter interfaces for window behavior and global hotkeys."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Callable


@dataclass(frozen=True)
class HotkeyRegistrationResult:
    """Status of global hotkey registration."""

    action: str
    shortcut_label: str
    registered: bool
    error: str = ""


class PlatformWindowAdapter:
    """Cross-platform base adapter using pure Qt capabilities."""

    def configure_application(self) -> None:
        """Apply optional OS-level application setup (e.g., macOS accessory policy)."""

    def configure_reader_window(self, widget) -> None:
        """Apply always-on-top, non-activating attributes to the reader window."""
        from PySide6.QtCore import Qt

        widget.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)

    def show_without_activating(self, widget) -> None:
        """Show the reader window on top without stealing keyboard focus."""
        from PySide6.QtCore import Qt

        widget.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        widget.show()

    def hide_window(self, widget) -> None:
        """Completely hide the reader window so it cannot intercept mouse events."""
        widget.hide()

    def set_transparent_style(self, widget, transparent: bool) -> None:
        """Adjust native window shadow/transparency hints for text-only transparent mode."""

    def activate_for_dialog(self, dialog=None) -> None:
        """Bring a modal/settings dialog cleanly to the foreground for user input."""
        if dialog is not None:
            dialog.raise_()
            dialog.activateWindow()


class GlobalHotkeyManager:
    """Base no-op global hotkey manager with graceful fallback."""

    def register_defaults(
        self,
        on_toggle_pause: Callable[[], None],
        on_toggle_pin: Callable[[], None],
        on_cycle_mode: Callable[[], None],
        on_toggle_transparent: Callable[[], None] | None = None,
    ) -> list[HotkeyRegistrationResult]:
        return [
            HotkeyRegistrationResult("toggle_pause", "未支持", False, "当前平台未启用全局快捷键"),
            HotkeyRegistrationResult("toggle_pin", "未支持", False, "当前平台未启用全局快捷键"),
            HotkeyRegistrationResult("cycle_mode", "未支持", False, "当前平台未启用全局快捷键"),
            HotkeyRegistrationResult("toggle_transparent", "未支持", False, "当前平台未启用全局快捷键"),
        ]

    def unregister_all(self) -> None:
        pass
