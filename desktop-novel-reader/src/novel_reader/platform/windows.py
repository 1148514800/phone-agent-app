"""Windows platform adapter using Win32 ctypes (WS_EX_NOACTIVATE + RegisterHotKey).

Does not use low-level keyboard hooks or require administrator privileges.
"""

from __future__ import annotations

import ctypes
from ctypes import wintypes
import logging
from typing import Callable

from PySide6.QtCore import QAbstractNativeEventFilter, QCoreApplication, QTimer, Qt

from novel_reader.platform.base import (
    GlobalHotkeyManager,
    HotkeyRegistrationResult,
    PlatformWindowAdapter,
)

logger = logging.getLogger(__name__)

# Win32 window style constants
_GWL_EXSTYLE = -20
_WS_EX_TOOLWINDOW = 0x00000080
_WS_EX_NOACTIVATE = 0x08000000

_SW_SHOWNOACTIVATE = 4
_HWND_TOPMOST = -1
_SWP_NOSIZE = 0x0001
_SWP_NOMOVE = 0x0002
_SWP_NOACTIVATE = 0x0010
_SWP_SHOWWINDOW = 0x0040

# Win32 hotkey constants
_WM_HOTKEY = 0x0312
_MOD_ALT = 0x0001
_MOD_CONTROL = 0x0002
_MOD_NOREPEAT = 0x4000

_VK_P = 0x50
_VK_F = 0x46
_VK_R = 0x52


class WindowsWindowAdapter(PlatformWindowAdapter):
    """Win32 adapter for focusless always-on-top display."""

    def __init__(self) -> None:
        self._user32 = getattr(ctypes, "windll", None)
        if self._user32 is not None:
            self._user32 = self._user32.user32

    def configure_reader_window(self, widget) -> None:
        super().configure_reader_window(widget)
        if self._user32 is None:
            return
        try:
            hwnd = int(widget.winId())
            if not hwnd:
                return
            get_long = getattr(self._user32, "GetWindowLongPtrW", self._user32.GetWindowLongW)
            set_long = getattr(self._user32, "SetWindowLongPtrW", self._user32.SetWindowLongW)
            ex_style = get_long(hwnd, _GWL_EXSTYLE)
            desired = ex_style | _WS_EX_NOACTIVATE | _WS_EX_TOOLWINDOW
            if desired != ex_style:
                set_long(hwnd, _GWL_EXSTYLE, desired)
        except Exception as exc:
            logger.warning("Failed to apply Win32 WS_EX_NOACTIVATE: %s", exc)

    def show_without_activating(self, widget) -> None:
        widget.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        self.configure_reader_window(widget)
        widget.show()
        if self._user32 is None:
            return
        try:
            hwnd = int(widget.winId())
            if hwnd:
                self._user32.ShowWindow(hwnd, _SW_SHOWNOACTIVATE)
                self._user32.SetWindowPos(
                    hwnd,
                    _HWND_TOPMOST,
                    0,
                    0,
                    0,
                    0,
                    _SWP_NOMOVE | _SWP_NOSIZE | _SWP_NOACTIVATE | _SWP_SHOWWINDOW,
                )
        except Exception as exc:
            logger.debug("Win32 show_without_activating failed: %s", exc)


class _Win32HotkeyEventFilter(QAbstractNativeEventFilter):
    def __init__(self, callbacks: dict[int, Callable[[], None]]) -> None:
        super().__init__()
        self._callbacks = callbacks

    def nativeEventFilter(self, event_type, message):
        if event_type in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
            try:
                msg = ctypes.cast(int(message), ctypes.POINTER(wintypes.MSG)).contents
                if msg.message == _WM_HOTKEY:
                    cb = self._callbacks.get(int(msg.wParam))
                    if cb is not None:
                        QTimer.singleShot(0, cb)
                        return True, 0
            except Exception as exc:
                logger.debug("Win32 WM_HOTKEY parse error: %s", exc)
        return False, 0


class WindowsHotkeyManager(GlobalHotkeyManager):
    """Global hotkey manager using Win32 RegisterHotKey."""

    def __init__(self) -> None:
        self._user32 = getattr(ctypes, "windll", None)
        if self._user32 is not None:
            self._user32 = self._user32.user32
        self._registered_ids: list[int] = []
        self._callbacks: dict[int, Callable[[], None]] = {}
        self._filter: _Win32HotkeyEventFilter | None = None

    def register_defaults(
        self,
        on_toggle_pause: Callable[[], None],
        on_toggle_pin: Callable[[], None],
        on_cycle_mode: Callable[[], None],
    ) -> list[HotkeyRegistrationResult]:
        self.unregister_all()
        specs = [
            (101, "toggle_pause", "Ctrl+Alt+P", _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, _VK_P, on_toggle_pause),
            (102, "toggle_pin", "Ctrl+Alt+F", _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, _VK_F, on_toggle_pin),
            (103, "cycle_mode", "Ctrl+Alt+R", _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, _VK_R, on_cycle_mode),
        ]
        if self._user32 is None:
            return [
                HotkeyRegistrationResult(action, label, False, "Win32 user32 不可用")
                for _, action, label, _, _, _ in specs
            ]

        results: list[HotkeyRegistrationResult] = []
        for hk_id, action, label, mods, vk, cb in specs:
            ok = bool(self._user32.RegisterHotKey(None, hk_id, mods, vk))
            if ok:
                self._registered_ids.append(hk_id)
                self._callbacks[hk_id] = cb
                results.append(HotkeyRegistrationResult(action, label, True))
            else:
                results.append(
                    HotkeyRegistrationResult(action, label, False, "快捷键已被占用或系统拒绝")
                )

        if self._registered_ids:
            app = QCoreApplication.instance()
            if app is not None:
                self._filter = _Win32HotkeyEventFilter(self._callbacks)
                app.installNativeEventFilter(self._filter)
        return results

    def unregister_all(self) -> None:
        if self._filter is not None:
            app = QCoreApplication.instance()
            if app is not None:
                app.removeNativeEventFilter(self._filter)
            self._filter = None
        if self._user32 is not None:
            for hk_id in self._registered_ids:
                try:
                    self._user32.UnregisterHotKey(None, hk_id)
                except Exception:
                    pass
        self._registered_ids.clear()
        self._callbacks.clear()
