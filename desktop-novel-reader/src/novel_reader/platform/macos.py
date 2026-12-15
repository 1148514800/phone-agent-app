"""macOS platform adapter using ctypes (ObjC runtime + Carbon RegisterEventHotKey).

No Accessibility or Input Monitoring permissions are required.
All objc_msgSend calls use explicit CFUNCTYPE prototypes for arm64 ABI safety.
"""

from __future__ import annotations

import ctypes
from ctypes import c_bool, c_int32, c_long, c_uint32, c_ulong, c_void_p
import logging
from typing import Callable

from PySide6.QtCore import QTimer, Qt

from novel_reader.platform.base import (
    GlobalHotkeyManager,
    HotkeyRegistrationResult,
    PlatformWindowAdapter,
)

logger = logging.getLogger(__name__)

# AppKit constants
_NS_APPLICATION_ACTIVATION_POLICY_ACCESSORY = 1
_NS_FLOATING_WINDOW_LEVEL = 3
_NS_WINDOW_COLLECTION_BEHAVIOR = (1 << 0) | (1 << 6) | (1 << 8)  # AllSpaces | IgnoresCycle | FullScreenAux

# Carbon HIToolbox constants
_K_EVENT_CLASS_KEYBOARD = 0x6B657962  # 'keyb'
_K_EVENT_HOTKEY_PRESSED = 5
_K_EVENT_PARAM_DIRECT_OBJECT = 0x2D2D2D2D  # '----'
_TYPE_EVENT_HOTKEY_ID = 0x686B6964  # 'hkid'
_SIGNATURE_NVLR = 0x4E564C52  # 'NVLR'

_MOD_CTRL_OPT = (1 << 12) | (1 << 11)
_KVK_ANSI_P = 0x23
_KVK_ANSI_F = 0x03
_KVK_ANSI_R = 0x0F
_KVK_ANSI_T = 0x11


class _ObjCRuntime:
    """Thin, arm64-safe wrapper over libobjc.A.dylib."""

    def __init__(self) -> None:
        self._lib = ctypes.cdll.LoadLibrary("/usr/lib/libobjc.A.dylib")
        self._lib.objc_getClass.argtypes = [ctypes.c_char_p]
        self._lib.objc_getClass.restype = c_void_p
        self._lib.sel_registerName.argtypes = [ctypes.c_char_p]
        self._lib.sel_registerName.restype = c_void_p

        msg_addr = ctypes.cast(self._lib.objc_msgSend, c_void_p).value
        assert msg_addr is not None
        self.msg_ptr = ctypes.CFUNCTYPE(c_void_p, c_void_p, c_void_p)(msg_addr)
        self.msg_void = ctypes.CFUNCTYPE(None, c_void_p, c_void_p)(msg_addr)
        self.msg_void_bool = ctypes.CFUNCTYPE(None, c_void_p, c_void_p, c_bool)(msg_addr)
        self.msg_bool_long = ctypes.CFUNCTYPE(c_bool, c_void_p, c_void_p, c_long)(msg_addr)
        self.msg_void_long = ctypes.CFUNCTYPE(None, c_void_p, c_void_p, c_long)(msg_addr)
        self.msg_void_ulong = ctypes.CFUNCTYPE(None, c_void_p, c_void_p, c_ulong)(msg_addr)

    def cls(self, name: bytes) -> int:
        return self._lib.objc_getClass(name)

    def sel(self, name: bytes) -> int:
        return self._lib.sel_registerName(name)

    def shared_ns_app(self) -> int | None:
        ns_app_cls = self.cls(b"NSApplication")
        if not ns_app_cls:
            return None
        return self.msg_ptr(ns_app_cls, self.sel(b"sharedApplication")) or None


_objc_instance: _ObjCRuntime | None = None


def _get_objc() -> _ObjCRuntime | None:
    global _objc_instance
    if _objc_instance is None:
        try:
            _objc_instance = _ObjCRuntime()
        except Exception as exc:
            logger.warning("Unable to load Objective-C runtime: %s", exc)
            return None
    return _objc_instance


def _ns_window_for_widget(widget) -> int | None:
    objc = _get_objc()
    if objc is None:
        return None
    try:
        win_id = int(widget.winId())
        if not win_id:
            return None
        return objc.msg_ptr(c_void_p(win_id), objc.sel(b"window")) or None
    except Exception as exc:
        logger.debug("Could not resolve NSWindow: %s", exc)
        return None


class MacOSWindowAdapter(PlatformWindowAdapter):
    """macOS NSWindow adapter for non-activating, always-on-top hover display."""

    def __init__(self) -> None:
        self._configured_ns_window: int | None = None
        self._transparent_mode: bool = False

    def configure_application(self) -> None:
        objc = _get_objc()
        if objc is None:
            return
        try:
            ns_app = objc.shared_ns_app()
            if ns_app:
                objc.msg_bool_long(
                    ns_app,
                    objc.sel(b"setActivationPolicy:"),
                    _NS_APPLICATION_ACTIVATION_POLICY_ACCESSORY,
                )
        except Exception as exc:
            logger.warning("Failed to set macOS accessory activation policy: %s", exc)

    def configure_reader_window(self, widget) -> None:
        super().configure_reader_window(widget)
        objc = _get_objc()
        ns_win = _ns_window_for_widget(widget)
        if objc is None or not ns_win or ns_win == self._configured_ns_window:
            return
        try:
            objc.msg_void_bool(ns_win, objc.sel(b"setHidesOnDeactivate:"), False)
            objc.msg_void_long(ns_win, objc.sel(b"setLevel:"), _NS_FLOATING_WINDOW_LEVEL)
            objc.msg_void_ulong(
                ns_win, objc.sel(b"setCollectionBehavior:"), _NS_WINDOW_COLLECTION_BEHAVIOR
            )
            objc.msg_void_bool(ns_win, objc.sel(b"setHasShadow:"), not self._transparent_mode)
            self._configured_ns_window = ns_win
        except Exception as exc:
            logger.warning("Failed to configure NSWindow attributes: %s", exc)

    def set_transparent_style(self, widget, transparent: bool) -> None:
        self._transparent_mode = bool(transparent)
        objc = _get_objc()
        ns_win = _ns_window_for_widget(widget)
        if objc is None or not ns_win:
            return
        try:
            objc.msg_void_bool(ns_win, objc.sel(b"setHasShadow:"), not self._transparent_mode)
            objc.msg_void(ns_win, objc.sel(b"invalidateShadow"))
        except Exception as exc:
            logger.debug("Failed to update NSWindow shadow for transparent mode: %s", exc)

    def show_without_activating(self, widget) -> None:
        widget.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        widget.show()
        self.configure_reader_window(widget)
        objc = _get_objc()
        ns_win = _ns_window_for_widget(widget)
        if objc is not None and ns_win:
            try:
                objc.msg_void(ns_win, objc.sel(b"orderFrontRegardless"))
            except Exception as exc:
                logger.debug("orderFrontRegardless failed: %s", exc)

    def hide_window(self, widget) -> None:
        objc = _get_objc()
        ns_win = _ns_window_for_widget(widget)
        if objc is not None and ns_win:
            try:
                objc.msg_void_ulong(ns_win, objc.sel(b"orderOut:"), 0)
            except Exception:
                pass
        widget.hide()

    def activate_for_dialog(self, dialog=None) -> None:
        objc = _get_objc()
        if objc is not None:
            try:
                ns_app = objc.shared_ns_app()
                if ns_app:
                    objc.msg_void_bool(ns_app, objc.sel(b"activateIgnoringOtherApps:"), True)
            except Exception as exc:
                logger.debug("activateIgnoringOtherApps failed: %s", exc)
        super().activate_for_dialog(dialog)


class _EventTypeSpec(ctypes.Structure):
    _fields_ = [("eventClass", c_uint32), ("eventKind", c_uint32)]


class _EventHotKeyID(ctypes.Structure):
    _fields_ = [("signature", c_uint32), ("id", c_uint32)]


_EVENT_HANDLER_FUNC = ctypes.CFUNCTYPE(c_int32, c_void_p, c_void_p, c_void_p)


class MacOSHotkeyManager(GlobalHotkeyManager):
    """Global hotkey manager using Carbon RegisterEventHotKey (no Accessibility required)."""

    def __init__(self) -> None:
        self._carbon = None
        self._handler_ref = c_void_p()
        self._handler_cb = None
        self._hotkey_refs: list[c_void_p] = []
        self._callbacks: dict[int, Callable[[], None]] = {}

    def _load_carbon(self) -> bool:
        if self._carbon is not None:
            return True
        try:
            lib = ctypes.cdll.LoadLibrary(
                "/System/Library/Frameworks/Carbon.framework/Versions/A/Frameworks/HIToolbox.framework/HIToolbox"
            )
            lib.GetApplicationEventTarget.argtypes = []
            lib.GetApplicationEventTarget.restype = c_void_p
            lib.InstallEventHandler.argtypes = [
                c_void_p,
                _EVENT_HANDLER_FUNC,
                c_uint32,
                ctypes.POINTER(_EventTypeSpec),
                c_void_p,
                ctypes.POINTER(c_void_p),
            ]
            lib.InstallEventHandler.restype = c_int32
            lib.RegisterEventHotKey.argtypes = [
                c_uint32,
                c_uint32,
                _EventHotKeyID,
                c_void_p,
                c_uint32,
                ctypes.POINTER(c_void_p),
            ]
            lib.RegisterEventHotKey.restype = c_int32
            lib.GetEventParameter.argtypes = [
                c_void_p,
                c_uint32,
                c_uint32,
                ctypes.POINTER(c_uint32),
                c_uint32,
                ctypes.POINTER(c_uint32),
                c_void_p,
            ]
            lib.GetEventParameter.restype = c_int32
            lib.UnregisterEventHotKey.argtypes = [c_void_p]
            lib.UnregisterEventHotKey.restype = c_int32
            lib.RemoveEventHandler.argtypes = [c_void_p]
            lib.RemoveEventHandler.restype = c_int32
            self._carbon = lib
            return True
        except Exception as exc:
            logger.warning("Carbon HIToolbox unavailable: %s", exc)
            return False

    def register_defaults(
        self,
        on_toggle_pause: Callable[[], None],
        on_toggle_pin: Callable[[], None],
        on_cycle_mode: Callable[[], None],
        on_toggle_transparent: Callable[[], None] | None = None,
    ) -> list[HotkeyRegistrationResult]:
        self.unregister_all()
        specs = [
            (1, "toggle_pause", "Ctrl+Option+P", _KVK_ANSI_P, on_toggle_pause),
            (2, "toggle_pin", "Ctrl+Option+F", _KVK_ANSI_F, on_toggle_pin),
            (3, "cycle_mode", "Ctrl+Option+R", _KVK_ANSI_R, on_cycle_mode),
        ]
        if on_toggle_transparent is not None:
            specs.append((4, "toggle_transparent", "Ctrl+Option+T", _KVK_ANSI_T, on_toggle_transparent))

        if not self._load_carbon():
            return [
                HotkeyRegistrationResult(action, label, False, "Carbon HIToolbox 不可用")
                for _, action, label, _, _ in specs
            ]

        assert self._carbon is not None
        target = self._carbon.GetApplicationEventTarget()
        if not target:
            return [
                HotkeyRegistrationResult(action, label, False, "无法获取 macOS 事件目标")
                for _, action, label, _, _ in specs
            ]

        def _on_carbon_event(_next_handler, event_ref, _user_data) -> int:
            hk_id = _EventHotKeyID()
            status = self._carbon.GetEventParameter(
                event_ref,
                _K_EVENT_PARAM_DIRECT_OBJECT,
                _TYPE_EVENT_HOTKEY_ID,
                None,
                ctypes.sizeof(hk_id),
                None,
                ctypes.byref(hk_id),
            )
            if status == 0:
                cb = self._callbacks.get(hk_id.id)
                if cb is not None:
                    QTimer.singleShot(0, cb)
            return 0

        self._handler_cb = _EVENT_HANDLER_FUNC(_on_carbon_event)
        event_spec = _EventTypeSpec(_K_EVENT_CLASS_KEYBOARD, _K_EVENT_HOTKEY_PRESSED)
        status = self._carbon.InstallEventHandler(
            target,
            self._handler_cb,
            1,
            ctypes.byref(event_spec),
            None,
            ctypes.byref(self._handler_ref),
        )
        if status != 0:
            return [
                HotkeyRegistrationResult(action, label, False, f"InstallEventHandler 失败 ({status})")
                for _, action, label, _, _ in specs
            ]

        results: list[HotkeyRegistrationResult] = []
        for hk_num, action, label, vk, cb in specs:
            hk_ref = c_void_p()
            err = self._carbon.RegisterEventHotKey(
                vk,
                _MOD_CTRL_OPT,
                _EventHotKeyID(_SIGNATURE_NVLR, hk_num),
                target,
                0,
                ctypes.byref(hk_ref),
            )
            if err == 0 and hk_ref.value:
                self._hotkey_refs.append(hk_ref)
                self._callbacks[hk_num] = cb
                results.append(HotkeyRegistrationResult(action, label, True))
            else:
                results.append(
                    HotkeyRegistrationResult(action, label, False, f"快捷键冲突或注册失败 ({err})")
                )
        return results

    def unregister_all(self) -> None:
        if self._carbon is not None:
            for ref in self._hotkey_refs:
                try:
                    self._carbon.UnregisterEventHotKey(ref)
                except Exception:
                    pass
            if self._handler_ref.value:
                try:
                    self._carbon.RemoveEventHandler(self._handler_ref)
                except Exception:
                    pass
        self._hotkey_refs.clear()
        self._callbacks.clear()
        self._handler_ref = c_void_p()
        self._handler_cb = None
