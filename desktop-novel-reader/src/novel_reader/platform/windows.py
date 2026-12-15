"""Windows platform adapter using 64-bit-safe Win32 ctypes (WS_EX_NOACTIVATE + RegisterHotKey).

Does not use low-level keyboard hooks or require administrator privileges.
"""

from __future__ import annotations

import ctypes
from ctypes import c_int, c_ssize_t, c_uint, c_void_p
import logging
from typing import Callable

from PySide6.QtCore import QAbstractNativeEventFilter, QCoreApplication, QTimer, Qt

from novel_reader.platform.base import (
    GlobalHotkeyManager,
    HotkeyRegistrationResult,
    PlatformWindowAdapter,
)

logger = logging.getLogger(__name__)

# Pointer-sized Win32 types (64-bit safe on x64 and 32-bit safe on x86)
HWND = c_void_p
LONG_PTR = c_ssize_t
BOOL = c_int
UINT = c_uint

# Win32 window style & positioning constants
_GWL_EXSTYLE = -20
_WS_EX_TOOLWINDOW = 0x00000080
_WS_EX_NOACTIVATE = 0x08000000

_SW_HIDE = 0
_SW_SHOWNOACTIVATE = 4

_HWND_TOPMOST = c_void_p(-1)
_SWP_NOSIZE = 0x0001
_SWP_NOMOVE = 0x0002
_SWP_NOZORDER = 0x0004
_SWP_NOACTIVATE = 0x0010
_SWP_FRAMECHANGED = 0x0020
_SWP_SHOWWINDOW = 0x0040

# Win32 hotkey constants
_WM_HOTKEY = 0x0312
_MOD_ALT = 0x0001
_MOD_CONTROL = 0x0002
_MOD_NOREPEAT = 0x4000

_VK_P = 0x50
_VK_F = 0x46
_VK_R = 0x52
_VK_T = 0x54


class _WIN32_POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


class _WIN32_MSG(ctypes.Structure):
    """64-bit-accurate Win32 MSG structure (WPARAM=c_size_t, LPARAM=c_ssize_t)."""

    _fields_ = [
        ("hwnd", HWND),
        ("message", UINT),
        ("wParam", ctypes.c_size_t),
        ("lParam", ctypes.c_ssize_t),
        ("time", ctypes.c_uint32),
        ("pt", _WIN32_POINT),
    ]


def configure_user32_signatures(user32) -> tuple:
    """Attach explicit 64-bit-safe argtypes/restype to Win32 user32 calls.

    Returns (get_window_long_ptr, set_window_long_ptr) function handles.
    """
    is_64bit = ctypes.sizeof(c_void_p) == 8
    get_long = (
        getattr(user32, "GetWindowLongPtrW", None)
        if is_64bit
        else getattr(user32, "GetWindowLongW", None)
    ) or getattr(user32, "GetWindowLongW")
    set_long = (
        getattr(user32, "SetWindowLongPtrW", None)
        if is_64bit
        else getattr(user32, "SetWindowLongW", None)
    ) or getattr(user32, "SetWindowLongW")

    get_long.argtypes = [HWND, c_int]
    get_long.restype = LONG_PTR

    set_long.argtypes = [HWND, c_int, LONG_PTR]
    set_long.restype = LONG_PTR

    user32.ShowWindow.argtypes = [HWND, c_int]
    user32.ShowWindow.restype = BOOL

    user32.SetWindowPos.argtypes = [HWND, HWND, c_int, c_int, c_int, c_int, UINT]
    user32.SetWindowPos.restype = BOOL

    user32.RegisterHotKey.argtypes = [HWND, c_int, UINT, UINT]
    user32.RegisterHotKey.restype = BOOL

    user32.UnregisterHotKey.argtypes = [HWND, c_int]
    user32.UnregisterHotKey.restype = BOOL

    return get_long, set_long


def _load_user32():
    windll = getattr(ctypes, "windll", None)
    if windll is None:
        return None
    return windll.user32


class WindowsWindowAdapter(PlatformWindowAdapter):
    """Win32 adapter for focusless always-on-top display and clean hiding."""

    def __init__(self, user32=None) -> None:
        self._user32 = user32 if user32 is not None else _load_user32()
        self._get_long = None
        self._set_long = None
        if self._user32 is not None:
            self._get_long, self._set_long = configure_user32_signatures(self._user32)

    def configure_reader_window(self, widget) -> None:
        super().configure_reader_window(widget)
        if self._user32 is None or self._get_long is None or self._set_long is None:
            return
        try:
            hwnd_val = int(widget.winId())
            if not hwnd_val:
                return
            hwnd = HWND(hwnd_val)
            ex_style = int(self._get_long(hwnd, _GWL_EXSTYLE))
            desired = ex_style | _WS_EX_NOACTIVATE | _WS_EX_TOOLWINDOW
            if desired != ex_style:
                self._set_long(hwnd, _GWL_EXSTYLE, desired)
                self._user32.SetWindowPos(
                    hwnd,
                    None,
                    0,
                    0,
                    0,
                    0,
                    _SWP_NOMOVE | _SWP_NOSIZE | _SWP_NOZORDER | _SWP_NOACTIVATE | _SWP_FRAMECHANGED,
                )
        except Exception as exc:
            logger.warning("Failed to apply Win32 WS_EX_NOACTIVATE: %s", exc)

    def show_without_activating(self, widget) -> None:
        widget.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        self.configure_reader_window(widget)
        widget.show()
        if self._user32 is None:
            return
        try:
            hwnd_val = int(widget.winId())
            if hwnd_val:
                hwnd = HWND(hwnd_val)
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

    def hide_window(self, widget) -> None:
        if self._user32 is not None:
            try:
                hwnd_val = int(widget.winId())
                if hwnd_val:
                    self._user32.ShowWindow(HWND(hwnd_val), _SW_HIDE)
            except Exception as exc:
                logger.debug("Win32 SW_HIDE failed: %s", exc)
        widget.hide()


class _Win32HotkeyEventFilter(QAbstractNativeEventFilter):
    def __init__(self, callbacks: dict[int, Callable[[], None]]) -> None:
        super().__init__()
        self._callbacks = callbacks

    def nativeEventFilter(self, event_type, message):
        if event_type in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
            try:
                msg = ctypes.cast(int(message), ctypes.POINTER(_WIN32_MSG)).contents
                if msg.message == _WM_HOTKEY:
                    cb = self._callbacks.get(int(msg.wParam))
                    if cb is not None:
                        QTimer.singleShot(0, cb)
                        return True, 0
            except Exception as exc:
                logger.debug("Win32 WM_HOTKEY parse error: %s", exc)
        return False, 0


class WindowsHotkeyManager(GlobalHotkeyManager):
    """Global hotkey manager using 64-bit-safe Win32 RegisterHotKey."""

    def __init__(self, user32=None) -> None:
        self._user32 = user32 if user32 is not None else _load_user32()
        if self._user32 is not None:
            configure_user32_signatures(self._user32)
        self._registered_ids: list[int] = []
        self._callbacks: dict[int, Callable[[], None]] = {}
        self._filter: _Win32HotkeyEventFilter | None = None

    def register_defaults(
        self,
        on_toggle_pause: Callable[[], None],
        on_toggle_pin: Callable[[], None],
        on_cycle_mode: Callable[[], None],
        on_toggle_transparent: Callable[[], None] | None = None,
    ) -> list[HotkeyRegistrationResult]:
        self.unregister_all()
        specs = [
            (101, "toggle_pause", "Ctrl+Alt+P", _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, _VK_P, on_toggle_pause),
            (102, "toggle_pin", "Ctrl+Alt+F", _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, _VK_F, on_toggle_pin),
            (103, "cycle_mode", "Ctrl+Alt+R", _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, _VK_R, on_cycle_mode),
        ]
        if on_toggle_transparent is not None:
            specs.append(
                (104, "toggle_transparent", "Ctrl+Alt+T", _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, _VK_T, on_toggle_transparent)
            )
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
