"""Unit tests verifying 64-bit-safe Win32 ctypes signatures and adapter logic (runs on all OSes)."""

from __future__ import annotations

import ctypes
from types import SimpleNamespace

from novel_reader.platform.windows import (
    BOOL,
    HWND,
    LONG_PTR,
    UINT,
    WindowsHotkeyManager,
    WindowsWindowAdapter,
    _GWL_EXSTYLE,
    _SW_HIDE,
    _SW_SHOWNOACTIVATE,
    _SWP_FRAMECHANGED,
    _SWP_NOACTIVATE,
    _SWP_SHOWWINDOW,
    _WS_EX_NOACTIVATE,
    _WS_EX_TOOLWINDOW,
    configure_user32_signatures,
)


class _SpyFunc:
    def __init__(self, return_value=1) -> None:
        self.argtypes = None
        self.restype = None
        self.calls: list[tuple] = []
        self.return_value = return_value

    def __call__(self, *args):
        self.calls.append(args)
        return self.return_value


class _FakeUser32:
    def __init__(self, initial_ex_style: int = 0) -> None:
        self.GetWindowLongPtrW = _SpyFunc(return_value=initial_ex_style)
        self.SetWindowLongPtrW = _SpyFunc(return_value=initial_ex_style)
        self.GetWindowLongW = _SpyFunc(return_value=initial_ex_style)
        self.SetWindowLongW = _SpyFunc(return_value=initial_ex_style)
        self.ShowWindow = _SpyFunc(return_value=1)
        self.SetWindowPos = _SpyFunc(return_value=1)
        self.RegisterHotKey = _SpyFunc(return_value=1)
        self.UnregisterHotKey = _SpyFunc(return_value=1)


class _FakeWidget:
    def __init__(self, hwnd: int) -> None:
        self._hwnd = hwnd
        self.attrs: list[tuple] = []
        self.shown = False

    def winId(self) -> int:
        return self._hwnd

    def setAttribute(self, attr, val) -> None:
        self.attrs.append((attr, val))

    def show(self) -> None:
        self.shown = True

    def hide(self) -> None:
        self.shown = False


def test_user32_64bit_signatures_and_high_hwnd() -> None:
    fake = _FakeUser32(initial_ex_style=0x00000100)
    get_long, set_long = configure_user32_signatures(fake)

    assert get_long.argtypes == [HWND, ctypes.c_int]
    assert get_long.restype is LONG_PTR
    assert set_long.argtypes == [HWND, ctypes.c_int, LONG_PTR]
    assert set_long.restype is LONG_PTR
    assert fake.ShowWindow.argtypes == [HWND, ctypes.c_int]
    assert fake.ShowWindow.restype is BOOL
    assert fake.SetWindowPos.argtypes == [
        HWND,
        HWND,
        ctypes.c_int,
        ctypes.c_int,
        ctypes.c_int,
        ctypes.c_int,
        UINT,
    ]
    assert fake.RegisterHotKey.argtypes == [HWND, ctypes.c_int, UINT, UINT]

    # 64-bit HWND strictly above 2**32 must not overflow or truncate
    high_hwnd = 0x00007FF812345678
    widget = _FakeWidget(high_hwnd)
    adapter = WindowsWindowAdapter(user32=fake)

    adapter.show_without_activating(widget)
    assert widget.shown is True

    # Extended styles updated with WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW and SWP_FRAMECHANGED
    assert len(set_long.calls) == 1
    hwnd_arg, idx_arg, style_arg = set_long.calls[0]
    assert hwnd_arg.value == high_hwnd
    assert idx_arg == _GWL_EXSTYLE
    assert (style_arg & _WS_EX_NOACTIVATE) == _WS_EX_NOACTIVATE
    assert (style_arg & _WS_EX_TOOLWINDOW) == _WS_EX_TOOLWINDOW

    # ShowWindow(SW_SHOWNOACTIVATE) + SetWindowPos(HWND_TOPMOST, SWP_NOACTIVATE | SWP_SHOWWINDOW)
    assert fake.ShowWindow.calls[0][0].value == high_hwnd
    assert fake.ShowWindow.calls[0][1] == _SW_SHOWNOACTIVATE
    assert any(call[6] & _SWP_FRAMECHANGED for call in fake.SetWindowPos.calls)
    assert any(
        call[0].value == high_hwnd
        and (call[6] & (_SWP_NOACTIVATE | _SWP_SHOWWINDOW)) == (_SWP_NOACTIVATE | _SWP_SHOWWINDOW)
        for call in fake.SetWindowPos.calls
    )

    # Hide sends SW_HIDE and hides Qt widget
    adapter.hide_window(widget)
    assert widget.shown is False
    assert fake.ShowWindow.calls[-1][0].value == high_hwnd
    assert fake.ShowWindow.calls[-1][1] == _SW_HIDE


def test_windows_hotkey_manager_register_and_fallback() -> None:
    fake = _FakeUser32()
    mgr = WindowsHotkeyManager(user32=fake)
    results = mgr.register_defaults(lambda: None, lambda: None, lambda: None, lambda: None)
    assert len(results) == 4
    assert all(r.registered for r in results)
    assert len(fake.RegisterHotKey.calls) == 4

    mgr.unregister_all()
    assert len(fake.UnregisterHotKey.calls) == 4

    # Simulate hotkey conflict (RegisterHotKey returns 0)
    fake.RegisterHotKey.return_value = 0
    conflict_results = mgr.register_defaults(lambda: None, lambda: None, lambda: None, lambda: None)
    assert len(conflict_results) == 4
    assert all(not r.registered for r in conflict_results)
