"""Live GUI integration tests for Novel Reader (verified on macOS native cocoa QPA)."""

from __future__ import annotations

import ctypes
import os
from pathlib import Path
import resource
import sys
import time

import pytest
from PySide6.QtCore import QCoreApplication, QEvent, QPoint, QPointF, Qt
from PySide6.QtGui import QMouseEvent
from PySide6.QtWidgets import QApplication

from novel_reader.main import NovelReaderApp
from novel_reader.models import ReaderMode, WindowRect
from novel_reader.screen_utils import DEFAULT_HEIGHT, DEFAULT_WIDTH


@pytest.fixture(scope="module")
def qapp():
    if sys.platform == "darwin":
        os.environ.setdefault("QT_MAC_DISABLE_FOREGROUND_APPLICATION_TRANSFORM", "1")
    app = QApplication.instance()
    if app is None:
        app = QApplication([])
    yield app


def _process_events(duration_ms: int = 40) -> None:
    deadline = time.perf_counter() + duration_ms / 1000.0
    while time.perf_counter() < deadline:
        QCoreApplication.processEvents()
        time.sleep(0.005)


def _macos_frontmost_pid() -> int | None:
    """Query NSWorkspace.sharedWorkspace.frontmostApplication.processIdentifier."""
    if sys.platform != "darwin":
        return None
    try:
        objc = ctypes.cdll.LoadLibrary("/usr/lib/libobjc.A.dylib")
        # Ensure AppKit is loaded
        ctypes.cdll.LoadLibrary("/System/Library/Frameworks/AppKit.framework/AppKit")
        objc.objc_getClass.argtypes = [ctypes.c_char_p]
        objc.objc_getClass.restype = ctypes.c_void_p
        objc.sel_registerName.argtypes = [ctypes.c_char_p]
        objc.sel_registerName.restype = ctypes.c_void_p
        msg_addr = ctypes.cast(objc.objc_msgSend, ctypes.c_void_p).value
        msg_ptr = ctypes.CFUNCTYPE(ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p)(msg_addr)
        msg_int = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)(msg_addr)

        ws_cls = objc.objc_getClass(b"NSWorkspace")
        ws = msg_ptr(ws_cls, objc.sel_registerName(b"sharedWorkspace"))
        front_app = msg_ptr(ws, objc.sel_registerName(b"frontmostApplication"))
        if not front_app:
            return None
        return int(msg_int(front_app, objc.sel_registerName(b"processIdentifier")))
    except Exception:
        return None


def _macos_onscreen_window_count_for_pid(pid: int) -> int | None:
    """Count on-screen layer-0/floating windows owned by pid using CoreGraphics."""
    if sys.platform != "darwin":
        return None
    try:
        cg = ctypes.cdll.LoadLibrary(
            "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics"
        )
        cf = ctypes.cdll.LoadLibrary(
            "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation"
        )
        # kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements
        options = (1 << 0) | (1 << 4)
        cg.CGWindowListCopyWindowInfo.argtypes = [ctypes.c_uint32, ctypes.c_uint32]
        cg.CGWindowListCopyWindowInfo.restype = ctypes.c_void_p
        cf.CFArrayGetCount.argtypes = [ctypes.c_void_p]
        cf.CFArrayGetCount.restype = ctypes.c_long
        cf.CFArrayGetValueAtIndex.argtypes = [ctypes.c_void_p, ctypes.c_long]
        cf.CFArrayGetValueAtIndex.restype = ctypes.c_void_p
        cf.CFDictionaryGetValue.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
        cf.CFDictionaryGetValue.restype = ctypes.c_void_p
        cf.CFNumberGetValue.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
        cf.CFNumberGetValue.restype = ctypes.c_bool
        cf.CFStringCreateWithCString.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_uint32]
        cf.CFStringCreateWithCString.restype = ctypes.c_void_p
        cf.CFRelease.argtypes = [ctypes.c_void_p]

        k_pid = cf.CFStringCreateWithCString(None, b"kCGWindowOwnerPID", 0x08000100)
        k_layer = cf.CFStringCreateWithCString(None, b"kCGWindowLayer", 0x08000100)
        arr = cg.CGWindowListCopyWindowInfo(options, 0)
        if not arr:
            return 0

        count = 0
        n = cf.CFArrayGetCount(arr)
        for i in range(n):
            d = cf.CFArrayGetValueAtIndex(arr, i)
            pid_num = cf.CFDictionaryGetValue(d, k_pid)
            layer_num = cf.CFDictionaryGetValue(d, k_layer)
            val_pid = ctypes.c_int(0)
            val_layer = ctypes.c_int(0)
            if pid_num and cf.CFNumberGetValue(pid_num, 3, ctypes.byref(val_pid)):
                if val_pid.value == pid:
                    if layer_num:
                        cf.CFNumberGetValue(layer_num, 3, ctypes.byref(val_layer))
                    # Exclude menu bar status item (layer 25) to count normal/floating windows
                    if val_layer.value < 20:
                        count += 1
        cf.CFRelease(arr)
        cf.CFRelease(k_pid)
        cf.CFRelease(k_layer)
        return count
    except Exception:
        return None


def _make_sample_book(path: Path, chapters: int = 80) -> Path:
    para = "秋风拂过青石巷，茶馆里传来悠扬的评书声，行人纷纷驻足聆听这段江湖往事。\n" * 18
    content = "".join(f"第{i}章 烟雨江南第{i}回\n{para}\n" for i in range(1, chapters + 1))
    path.write_text(content, encoding="utf-8")
    return path


def test_hover_cycles_latency_and_non_focus_stealing(qapp, tmp_path: Path) -> None:
    book_file = _make_sample_book(tmp_path / "demo.txt", chapters=40)
    ctrl = NovelReaderApp(
        qapp,
        config_dir=tmp_path / "cfg",
        enable_hotkeys=True,
        enable_tray=True,
        initial_book=str(book_file),
    )
    try:
        _process_events(250)
        # Default size is 480x360
        assert ctrl._target_rect.width == DEFAULT_WIDTH
        assert ctrl._target_rect.height == DEFAULT_HEIGHT
        assert ctrl.settings.bg_color == "#F7F3E9"

        # Inject deterministic cursor provider so we test real Qt/macOS show & hide
        rect = ctrl._target_rect
        inside = (rect.x + rect.width // 2, rect.y + rect.height // 2)
        outside = (max(0, rect.x - 50), max(0, rect.y - 50))
        fake_pos = [outside]
        ctrl.hover._get_cursor_pos = lambda: fake_pos[0]

        # Force initial hidden
        ctrl.hover.poll_once()
        _process_events(40)
        assert ctrl.window.isVisible() is False

        if sys.platform == "darwin":
            # Verify hidden window is NOT on-screen (cannot intercept mouse events)
            onscreen_hidden = _macos_onscreen_window_count_for_pid(os.getpid())
            assert onscreen_hidden == 0, f"Expected 0 on-screen reader windows when hidden, got {onscreen_hidden}"

        front_before = _macos_frontmost_pid()

        # Run 15 consecutive mouse enter / leave cycles
        for i in range(15):
            fake_pos[0] = inside
            ctrl.hover.poll_once()
            _process_events(40 if i == 0 else 20)
            assert ctrl.window.isVisible() is True

            if sys.platform == "darwin":
                if i == 0:
                    onscreen_vis = _macos_onscreen_window_count_for_pid(os.getpid())
                    assert onscreen_vis == 1, f"Expected 1 on-screen reader window when shown, got {onscreen_vis}"
                if front_before is not None and front_before != os.getpid():
                    front_after = _macos_frontmost_pid()
                    assert front_after != os.getpid(), "Hover auto-show must NOT steal foreground focus!"

            fake_pos[0] = outside
            ctrl.hover.poll_once()
            _process_events(20)
            assert ctrl.window.isVisible() is False

        assert ctrl.hover.metrics.show_count >= 15
        assert ctrl.hover.metrics.hide_count >= 15
        assert ctrl.hover.metrics.max_transition_ms < 100.0, (
            f"Transition exceeded 100ms target: {ctrl.hover.metrics.max_transition_ms:.2f}ms"
        )

        # Pause & resume verification
        fake_pos[0] = inside
        ctrl.set_mode(ReaderMode.PAUSED)
        ctrl.hover.poll_once()
        _process_events(20)
        assert ctrl.window.isVisible() is False

        ctrl.set_mode(ReaderMode.HOVER)
        ctrl.hover.poll_once()
        _process_events(20)
        assert ctrl.window.isVisible() is True

        # Check hotkey registration produced explicit results for all 3 shortcuts
        assert len(ctrl.hotkey_results) == 3
    finally:
        ctrl.shutdown()


def test_drag_resize_and_persistence_across_restart(qapp, tmp_path: Path) -> None:
    cfg_dir = tmp_path / "cfg_persist"
    book_file = _make_sample_book(tmp_path / "persist_book.txt", chapters=120)

    # Session 1: open book, jump to chapter 50, drag & resize, update settings, quit
    app1 = NovelReaderApp(
        qapp,
        config_dir=cfg_dir,
        enable_hotkeys=False,
        enable_tray=False,
        initial_book=str(book_file),
    )
    try:
        app1.set_mode(ReaderMode.PINNED)
        _process_events(300)
        assert app1.window._book is not None
        assert len(app1.window._book.chapters) == 120

        # Jump to chapter 50
        app1.window.jump_to_chapter(50)
        _process_events(80)
        saved_offset = app1.window.text_view.current_char_offset()
        assert saved_offset >= app1.window._book.chapters[50].start_offset - 50

        # Simulate drag on top bar (ensuring interaction lock works)
        orig_rect = app1.window.current_window_rect()
        app1.window._start_drag(QPoint(orig_rect.x + 80, orig_rect.y + 12))
        assert "drag" in app1.hover.active_locks
        app1.window._perform_drag(QPoint(orig_rect.x + 40, orig_rect.y - 20))
        app1.window._finish_drag_or_resize()
        assert "drag" not in app1.hover.active_locks

        # Simulate resize from bottom-right edge
        cur = app1.window.current_window_rect()
        app1.window._start_resize(
            Qt.Edge.RightEdge | Qt.Edge.BottomEdge,
            QPoint(cur.right, cur.bottom),
        )
        assert "resize" in app1.hover.active_locks
        app1.window._perform_resize(QPoint(cur.right + 60, cur.bottom + 40))
        app1.window._finish_drag_or_resize()
        assert "resize" not in app1.hover.active_locks

        new_rect = app1.window.current_window_rect()
        assert new_rect.width == orig_rect.width + 60
        assert new_rect.height == orig_rect.height + 40

        # Update visual preference
        app1.settings.font_size = 19
        app1.settings.opacity = 0.85
        app1.window.apply_settings(app1.settings)
        app1._flush_state()
    finally:
        app1.shutdown()

    # Session 2: restart and verify full restoration
    app2 = NovelReaderApp(
        qapp,
        config_dir=cfg_dir,
        enable_hotkeys=False,
        enable_tray=False,
    )
    try:
        _process_events(300)
        assert app2.settings.mode == ReaderMode.PINNED
        assert app2.settings.font_size == 19
        assert app2.settings.opacity == 0.85
        assert app2._target_rect.width == new_rect.width
        assert app2._target_rect.height == new_rect.height
        assert app2.window._book is not None
        restored_offset = app2.window.text_view.current_char_offset()
        assert abs(restored_offset - saved_offset) < 200
        assert app2.window._current_chapter_index == 50
    finally:
        app2.shutdown()


def test_sustained_polling_resource_footprint(qapp, tmp_path: Path) -> None:
    """Measure CPU and RSS memory over sustained 30ms polling (~2 seconds)."""
    ctrl = NovelReaderApp(
        qapp,
        config_dir=tmp_path / "cfg_perf",
        enable_hotkeys=False,
        enable_tray=False,
    )
    try:
        # Ensure hidden idle polling
        ctrl.hover._get_cursor_pos = lambda: (-99999, -99999)
        ctrl.set_mode(ReaderMode.HOVER)
        _process_events(100)

        cpu_before = time.process_time()
        wall_before = time.perf_counter()
        polls_before = ctrl.hover.metrics.poll_count

        _process_events(2000)

        wall_elapsed = time.perf_counter() - wall_before
        cpu_elapsed = time.process_time() - cpu_before
        polls_delta = ctrl.hover.metrics.poll_count - polls_before
        cpu_pct = (cpu_elapsed / max(0.001, wall_elapsed)) * 100.0
        rss_mb = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / (
            (1024 * 1024) if sys.platform == "darwin" else 1024
        )

        assert polls_delta >= 40, f"Expected >=40 polls in 2s at 30ms interval, got {polls_delta}"
        assert cpu_pct < 15.0, f"Idle polling CPU too high: {cpu_pct:.2f}%"
        assert rss_mb < 400.0, f"Memory footprint too high: {rss_mb:.1f} MB"
    finally:
        ctrl.shutdown()


def test_large_book_sliding_window_and_settings_chapter_locks(qapp, tmp_path: Path) -> None:
    """Verify sliding-window scroll on >200KB novel plus settings & chapter drawer locks."""
    big_book = _make_sample_book(tmp_path / "big_sliding.txt", chapters=300)
    ctrl = NovelReaderApp(
        qapp,
        config_dir=tmp_path / "cfg_sliding",
        enable_hotkeys=False,
        enable_tray=False,
        initial_book=str(big_book),
    )
    try:
        rect = ctrl._target_rect
        outside = (max(0, rect.x - 100), max(0, rect.y - 100))
        inside = (rect.x + 100, rect.y + 100)
        fake_pos = [inside]
        ctrl.hover._get_cursor_pos = lambda: fake_pos[0]
        ctrl.hover.poll_once()
        _process_events(350)

        assert ctrl.window._book is not None
        assert ctrl.window._book.total_chars > 150_000
        start0, end0 = ctrl.window.text_view.window_range
        assert start0 == 0
        assert end0 < ctrl.window._book.total_chars

        # Jump deep into chapter 200 -> sliding window must relocate without loading whole book
        ctrl.window.jump_to_chapter(200)
        _process_events(80)
        start1, end1 = ctrl.window.text_view.window_range
        assert start1 > 0
        assert end1 - start1 <= 54_000
        assert ctrl.window._current_chapter_index == 200

        # Open chapter drawer -> lock suppresses auto-hide even when cursor leaves rect
        ctrl.window.toggle_chapter_drawer()
        assert "chapter_popup" in ctrl.hover.active_locks
        fake_pos[0] = outside
        ctrl.hover.poll_once()
        assert ctrl.window.isVisible() is True
        ctrl.window.close_chapter_drawer()
        assert "chapter_popup" not in ctrl.hover.active_locks
        assert ctrl.window.isVisible() is False

        # Open settings dialog -> lock keeps reader visible for live preview in HOVER mode
        ctrl.open_settings()
        _process_events(50)
        assert "settings" in ctrl.hover.active_locks
        assert ctrl.hover.desired_visibility() is True
        assert ctrl._settings_dialog is not None
        ctrl._settings_dialog.accept()
        _process_events(50)
        assert "settings" not in ctrl.hover.active_locks
        assert ctrl.window.isVisible() is False
    finally:
        ctrl.shutdown()

