"""Cross-platform live GUI integration tests for Novel Reader v0.1.1 (macOS & Windows)."""

from __future__ import annotations

import ctypes
import os
from pathlib import Path
import sys
import time

import pytest
from PySide6.QtCore import QCoreApplication, QPoint, Qt
from PySide6.QtGui import QImage
from PySide6.QtWidgets import QApplication

from novel_reader.main import NovelReaderApp
from novel_reader.models import ReaderMode
from novel_reader.screen_utils import DEFAULT_HEIGHT, DEFAULT_WIDTH
import novel_reader.ui.reader_window as reader_window_mod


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


def _process_rss_mb() -> float:
    """Cross-platform current/peak RSS in MB (no Unix-only top-level resource import)."""
    if sys.platform == "win32":
        class _PMC(ctypes.Structure):
            _fields_ = [
                ("cb", ctypes.c_uint32),
                ("PageFaultCount", ctypes.c_uint32),
                ("PeakWorkingSetSize", ctypes.c_size_t),
                ("WorkingSetSize", ctypes.c_size_t),
                ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
                ("PagefileUsage", ctypes.c_size_t),
                ("PeakPagefileUsage", ctypes.c_size_t),
            ]

        kernel32 = ctypes.windll.kernel32
        psapi = ctypes.windll.psapi
        pmc = _PMC()
        pmc.cb = ctypes.sizeof(pmc)
        hproc = kernel32.GetCurrentProcess()
        if psapi.GetProcessMemoryInfo(hproc, ctypes.byref(pmc), pmc.cb):
            return pmc.WorkingSetSize / (1024 * 1024)
        return 0.0

    import resource

    divisor = (1024 * 1024) if sys.platform == "darwin" else 1024
    return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / divisor


def _foreground_pid() -> int | None:
    """Query OS foreground application PID on macOS or Windows."""
    if sys.platform == "darwin":
        try:
            objc = ctypes.cdll.LoadLibrary("/usr/lib/libobjc.A.dylib")
            ctypes.cdll.LoadLibrary("/System/Library/Frameworks/AppKit.framework/AppKit")
            objc.objc_getClass.argtypes = [ctypes.c_char_p]
            objc.objc_getClass.restype = ctypes.c_void_p
            objc.sel_registerName.argtypes = [ctypes.c_char_p]
            objc.sel_registerName.restype = ctypes.c_void_p
            msg_addr = ctypes.cast(objc.objc_msgSend, ctypes.c_void_p).value
            msg_ptr = ctypes.CFUNCTYPE(ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p)(msg_addr)
            msg_int = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)(msg_addr)

            ws = msg_ptr(objc.objc_getClass(b"NSWorkspace"), objc.sel_registerName(b"sharedWorkspace"))
            front = msg_ptr(ws, objc.sel_registerName(b"frontmostApplication"))
            return int(msg_int(front, objc.sel_registerName(b"processIdentifier"))) if front else None
        except Exception:
            return None

    if sys.platform == "win32":
        try:
            user32 = ctypes.windll.user32
            user32.GetForegroundWindow.restype = ctypes.c_void_p
            hwnd = user32.GetForegroundWindow()
            if not hwnd:
                return None
            pid = ctypes.c_uint32(0)
            user32.GetWindowThreadProcessId.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint32)]
            user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            return int(pid.value)
        except Exception:
            return None
    return None


def _macos_onscreen_window_count_for_pid(pid: int) -> int | None:
    if sys.platform != "darwin":
        return None
    try:
        cg = ctypes.cdll.LoadLibrary("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics")
        cf = ctypes.cdll.LoadLibrary("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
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
        for i in range(cf.CFArrayGetCount(arr)):
            d = cf.CFArrayGetValueAtIndex(arr, i)
            pid_num = cf.CFDictionaryGetValue(d, k_pid)
            layer_num = cf.CFDictionaryGetValue(d, k_layer)
            val_pid = ctypes.c_int(0)
            val_layer = ctypes.c_int(0)
            if pid_num and cf.CFNumberGetValue(pid_num, 3, ctypes.byref(val_pid)):
                if val_pid.value == pid:
                    if layer_num:
                        cf.CFNumberGetValue(layer_num, 3, ctypes.byref(val_layer))
                    if val_layer.value < 20:
                        count += 1
        cf.CFRelease(arr)
        cf.CFRelease(k_pid)
        cf.CFRelease(k_layer)
        return count
    except Exception:
        return None


def _make_sample_book(path: Path, chapters: int = 80, encoding: str = "utf-8") -> Path:
    para = "秋风拂过青石巷，茶馆里传来悠扬的评书声，行人纷纷驻足聆听这段江湖往事。\n" * 18
    content = "".join(f"第{i}章 烟雨江南第{i}回\n{para}\n" for i in range(1, chapters + 1))
    path.write_bytes(content.encode(encoding))
    return path


def test_hover_cycles_non_focus_stealing_and_scroll_preservation(qapp, tmp_path: Path) -> None:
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
        # Default launch mode is PINNED (immediately visible on launch)
        assert ctrl.settings.mode == ReaderMode.PINNED
        assert ctrl.window.isVisible() is True
        assert ctrl._target_rect.width == DEFAULT_WIDTH
        assert ctrl._target_rect.height == DEFAULT_HEIGHT
        assert ctrl.settings.bg_color == "#F7F3E9"

        # Switch to HOVER mode to verify hover enter/leave cycles
        ctrl.set_mode(ReaderMode.HOVER)

        rect = ctrl._target_rect
        inside = (rect.x + rect.width // 2, rect.y + rect.height // 2)
        outside = (max(0, rect.x - 50), max(0, rect.y - 50))
        fake_pos = [inside]
        ctrl.hover._get_cursor_pos = lambda: fake_pos[0]

        # Show, jump to chapter 15, record exact reading position
        ctrl.hover.poll_once()
        _process_events(40)
        ctrl.window.jump_to_chapter(15)
        _process_events(40)
        baseline_offset = ctrl.window.text_view.current_char_offset()
        baseline_scroll = ctrl.window.text_view.verticalScrollBar().value()
        assert baseline_offset > 0

        # Hide & confirm zero on-screen windows on macOS
        fake_pos[0] = outside
        ctrl.hover.poll_once()
        _process_events(40)
        assert ctrl.window.isVisible() is False
        if sys.platform == "darwin":
            assert _macos_onscreen_window_count_for_pid(os.getpid()) == 0

        front_before = _foreground_pid()

        # 15 consecutive enter/leave cycles: verify focus invariance & exact reading position
        for i in range(15):
            fake_pos[0] = inside
            ctrl.hover.poll_once()
            _process_events(40 if i == 0 else 20)
            assert ctrl.window.isVisible() is True
            assert ctrl.window.text_view.current_char_offset() == baseline_offset
            assert ctrl.window.text_view.verticalScrollBar().value() == baseline_scroll

            if sys.platform == "darwin" and i == 0:
                assert _macos_onscreen_window_count_for_pid(os.getpid()) == 1
            if front_before is not None and front_before != os.getpid():
                assert _foreground_pid() != os.getpid(), "Hover auto-show must NOT steal focus!"

            fake_pos[0] = outside
            ctrl.hover.poll_once()
            _process_events(20)
            assert ctrl.window.isVisible() is False

        # Pause & resume
        fake_pos[0] = inside
        ctrl.set_mode(ReaderMode.PAUSED)
        ctrl.hover.poll_once()
        _process_events(20)
        assert ctrl.window.isVisible() is False

        ctrl.set_mode(ReaderMode.HOVER)
        ctrl.hover.poll_once()
        _process_events(20)
        assert ctrl.window.isVisible() is True
        assert ctrl.window.text_view.current_char_offset() == baseline_offset
        assert len(ctrl.hotkey_results) == 4
    finally:
        ctrl.shutdown()


def test_concurrent_book_import_race_and_safe_shutdown(qapp, tmp_path: Path, monkeypatch) -> None:
    """Slow Book A must NEVER overwrite fast Book B when imported back-to-back."""
    book_a = _make_sample_book(tmp_path / "slow_book_a.txt", chapters=10)
    book_b = _make_sample_book(tmp_path / "fast_book_b.txt", chapters=12)
    book_c = _make_sample_book(tmp_path / "latest_book_c.txt", chapters=8)

    real_load_book = reader_window_mod.load_book

    def _delayed_load(file_path, preferred_encoding="auto"):
        if Path(file_path).name == "slow_book_a.txt":
            time.sleep(0.25)
        return real_load_book(file_path, preferred_encoding=preferred_encoding)

    monkeypatch.setattr(reader_window_mod, "load_book", _delayed_load)

    ctrl = NovelReaderApp(
        qapp,
        config_dir=tmp_path / "cfg_race",
        enable_hotkeys=False,
        enable_tray=False,
    )
    try:
        ctrl.open_book(str(book_a))
        time.sleep(0.02)
        ctrl.open_book(str(book_b))
        # Wait past Book A's 250ms delay so both workers complete
        _process_events(450)

        assert ctrl.window._book is not None
        assert Path(ctrl.window._book.file_path).name == "fast_book_b.txt"
        assert Path(ctrl.settings.last_book_path).name == "fast_book_b.txt"

        # Rapid switch followed by immediate shutdown while worker is still running
        ctrl.open_book(str(book_a))
        ctrl.open_book(str(book_c))
        ctrl.shutdown()
        assert len(ctrl._active_workers) == 0
    finally:
        ctrl.shutdown()


def test_surrogate_pair_chapter_jump_and_progress_accuracy(qapp, tmp_path: Path) -> None:
    """Verify emojis & CJK Ext B surrogate pairs do not drift chapter jumps or saved progress."""
    # Put 150 non-BMP characters before Chapter 10 (each causes +1 UTF-16 offset shift in Qt)
    astral_line = "🔥✨😀\U00020000" * 5 + "一段包含生僻字与表情的网文正文内容。\n"
    parts = [f"第{i}章 测试章{i}\n{astral_line * 4}\n" for i in range(1, 25)]
    book_file = tmp_path / "astral_novel.txt"
    book_file.write_text("".join(parts), encoding="utf-8")

    ctrl = NovelReaderApp(
        qapp,
        config_dir=tmp_path / "cfg_astral",
        enable_hotkeys=False,
        enable_tray=False,
        initial_book=str(book_file),
    )
    try:
        ctrl.set_mode(ReaderMode.PINNED)
        _process_events(250)
        assert ctrl.window._book is not None
        assert ctrl.window.text_view._index_mapper.has_surrogates is True

        target_ch = 18
        ctrl.window.jump_to_chapter(target_ch)
        _process_events(60)
        expected_start = ctrl.window._book.chapters[target_ch].start_offset
        actual_offset = ctrl.window.text_view.current_char_offset()

        # Without UTF-16 mapping, drift would be >350 chars (wrong chapter entirely!)
        assert abs(actual_offset - expected_start) < 40, (
            f"Surrogate offset drift detected: expected ~{expected_start}, got {actual_offset}"
        )
        assert ctrl.window._current_chapter_index == target_ch
    finally:
        ctrl.shutdown()


def test_manual_encoding_override_and_persistence(qapp, tmp_path: Path) -> None:
    cfg_dir = tmp_path / "cfg_enc"
    book_file = tmp_path / "big5_book.txt"
    content = "".join(
        f"第{i}章 江湖風雲\n這是一個關於劍與遠方的繁體故事，雨聲落滿青石板路。\n\n"
        for i in range(1, 15)
    )
    book_file.write_bytes(content.encode("big5"))

    app1 = NovelReaderApp(
        qapp,
        config_dir=cfg_dir,
        enable_hotkeys=False,
        enable_tray=True,
        initial_book=str(book_file),
    )
    try:
        _process_events(250)
        assert app1.window._book is not None
        assert app1.window._book.encoding == "big5"
        assert "江湖風雲" in app1.window._book.text

        # Switch manual encoding override explicitly to big5 and verify persistence
        app1.set_book_encoding("big5")
        _process_events(250)
        assert app1.settings.books[str(book_file.resolve())].encoding_override == "big5"
        app1._flush_state()
    finally:
        app1.shutdown()

    app2 = NovelReaderApp(qapp, config_dir=cfg_dir, enable_hotkeys=False, enable_tray=False)
    try:
        _process_events(250)
        assert app2.settings.books[str(book_file.resolve())].encoding_override == "big5"
        assert app2.window._book is not None
        assert app2.window._book.encoding == "big5"
    finally:
        app2.shutdown()


def test_drag_resize_and_persistence_across_restart(qapp, tmp_path: Path) -> None:
    cfg_dir = tmp_path / "cfg_persist"
    book_file = _make_sample_book(tmp_path / "persist_book.txt", chapters=120)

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

        app1.window.jump_to_chapter(50)
        _process_events(80)
        saved_offset = app1.window.text_view.current_char_offset()
        assert saved_offset >= app1.window._book.chapters[50].start_offset - 50

        orig_rect = app1.window.current_window_rect()
        app1.window._start_drag(QPoint(orig_rect.x + 80, orig_rect.y + 12))
        assert "drag" in app1.hover.active_locks
        app1.window._perform_drag(QPoint(orig_rect.x + 40, orig_rect.y - 20))
        app1.window._finish_drag_or_resize()
        assert "drag" not in app1.hover.active_locks

        cur = app1.window.current_window_rect()
        app1.window._start_resize(
            Qt.Edge.RightEdge | Qt.Edge.BottomEdge,
            QPoint(cur.right, cur.bottom),
        )
        assert "resize" in app1.hover.active_locks
        app1.window._perform_resize(QPoint(cur.right + 60, cur.bottom + 40))
        app1.window._finish_drag_or_resize()
        assert "resize" not in app1.hover.active_locks
        _process_events(30)

        new_rect = app1.window.current_window_rect()
        assert new_rect.width == orig_rect.width + 60
        assert new_rect.height == orig_rect.height + 40

        app1.settings.font_size = 19
        app1.settings.opacity = 0.85
        app1.window.apply_settings(app1.settings)
        app1._flush_state()
    finally:
        app1.shutdown()

    app2 = NovelReaderApp(qapp, config_dir=cfg_dir, enable_hotkeys=False, enable_tray=False)
    try:
        _process_events(300)
        assert app2.settings.mode == ReaderMode.PINNED
        assert app2.settings.font_size == 19
        assert app2.settings.opacity == 0.85
        assert app2._target_rect.width == new_rect.width
        assert app2._target_rect.height == new_rect.height
        assert app2.window._book is not None
        assert abs(app2.window.text_view.current_char_offset() - saved_offset) < 200
        assert app2.window._current_chapter_index == 50
    finally:
        app2.shutdown()


def test_large_book_sliding_window_and_locks_and_resources(qapp, tmp_path: Path) -> None:
    big_book = _make_sample_book(tmp_path / "big_sliding.txt", chapters=300)
    ctrl = NovelReaderApp(
        qapp,
        config_dir=tmp_path / "cfg_sliding",
        enable_hotkeys=False,
        enable_tray=False,
        initial_book=str(big_book),
    )
    try:
        ctrl.set_mode(ReaderMode.HOVER)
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
        assert start0 == 0 and end0 < ctrl.window._book.total_chars

        ctrl.window.jump_to_chapter(200)
        _process_events(80)
        start1, end1 = ctrl.window.text_view.window_range
        assert start1 > 0 and end1 - start1 <= 54_000
        assert ctrl.window._current_chapter_index == 200

        # Chapter drawer lock
        ctrl.window.toggle_chapter_drawer()
        assert "chapter_popup" in ctrl.hover.active_locks
        fake_pos[0] = outside
        ctrl.hover.poll_once()
        assert ctrl.window.isVisible() is True
        ctrl.window.close_chapter_drawer()
        assert ctrl.window.isVisible() is False

        # Settings dialog lock
        ctrl.open_settings()
        _process_events(50)
        assert "settings" in ctrl.hover.active_locks
        assert ctrl.hover.desired_visibility() is True
        assert ctrl._settings_dialog is not None
        ctrl._settings_dialog.accept()
        _process_events(50)
        assert "settings" not in ctrl.hover.active_locks
        assert ctrl.window.isVisible() is False

        # 2s idle polling footprint
        cpu0, wall0, p0 = time.process_time(), time.perf_counter(), ctrl.hover.metrics.poll_count
        _process_events(2000)
        cpu_pct = ((time.process_time() - cpu0) / max(0.001, time.perf_counter() - wall0)) * 100.0
        assert ctrl.hover.metrics.poll_count - p0 >= 40
        assert cpu_pct < 15.0
        assert _process_rss_mb() < 400.0
    finally:
        ctrl.shutdown()


def test_default_pinned_and_transparent_text_only_mode(qapp, tmp_path: Path) -> None:
    """Verify launch defaults to PINNED and transparent mode shows only novel text & persists."""
    cfg_dir = tmp_path / "cfg_transparent"
    book_file = _make_sample_book(tmp_path / "transparent_book.txt", chapters=20)

    app1 = NovelReaderApp(
        qapp,
        config_dir=cfg_dir,
        enable_hotkeys=False,
        enable_tray=True,
        initial_book=str(book_file),
    )
    try:
        _process_events(250)
        # Launches in PINNED mode and normal opaque card initially
        assert app1.settings.mode == ReaderMode.PINNED
        assert app1.window.isVisible() is True
        assert app1.window.testAttribute(Qt.WidgetAttribute.WA_TranslucentBackground) is True
        assert app1.window._top_bar.isVisible() is True
        assert app1.window._bottom_bar.isVisible() is True

        # Enable transparent text-only mode -> hides top/bottom bars & vertical scrollbar
        app1.set_transparent_mode(True)
        _process_events(40)
        assert app1.settings.transparent_mode is True
        assert app1.window.windowOpacity() == 1.0
        assert app1.window._top_bar.isVisible() is False
        assert app1.window._bottom_bar.isVisible() is False
        assert (
            app1.window.text_view.verticalScrollBarPolicy()
            == Qt.ScrollBarPolicy.ScrollBarAlwaysOff
        )

        # Verify rendered background pixels are genuinely transparent (alpha <= 3)
        img = QImage(app1.window.size(), QImage.Format.Format_ARGB32_Premultiplied)
        img.fill(Qt.GlobalColor.transparent)
        app1.window.render(img)
        bg_px = img.pixelColor(img.width() - 24, img.height() - 24)
        assert bg_px.alpha() <= 3, f"Expected transparent background, got alpha={bg_px.alpha()}"

        # Top-edge hover reveals clickable 退出透明 pill bar, and hides when cursor moves down
        app1.window.set_transparent_bar_revealed(True)
        assert app1.window._top_bar.isVisible() is True
        assert app1.window._transparent_btn.text() == "退出透明"
        app1.window.set_transparent_bar_revealed(False)
        assert app1.window._top_bar.isVisible() is False

        # Tray menu toggle MUST cleanly exit transparent mode (regression guard for Qt signal overload)
        assert app1.tray is not None
        assert app1.tray._transparent_action.isChecked() is True
        app1.tray._transparent_action.trigger()
        _process_events(40)
        assert app1.settings.transparent_mode is False
        assert app1.window._top_bar.isVisible() is True
        assert app1.window._bottom_bar.isVisible() is True

        # Re-enter transparent mode, adjust text depth & bold, verify persistence across restart
        app1.tray._transparent_action.trigger()
        _process_events(40)
        assert app1.settings.transparent_mode is True
        app1.adjust_text_opacity(-0.30)
        assert app1.settings.text_opacity == 0.70
        app1.settings.font_bold = True
        app1.window.apply_settings(app1.settings)
        assert app1.window.text_view.font().bold() is True

        # Opening chapter drawer temporarily restores readable backdrop, then reverts on close
        app1.window.toggle_chapter_drawer()
        assert app1.window._top_bar.isVisible() is True
        app1.window.close_chapter_drawer()
        assert app1.window._top_bar.isVisible() is False

        # Switch to HOVER before quitting -> next launch still opens in PINNED by default!
        app1.set_mode(ReaderMode.HOVER)
        app1._flush_state()
    finally:
        app1.shutdown()

    app2 = NovelReaderApp(qapp, config_dir=cfg_dir, enable_hotkeys=False, enable_tray=False)
    try:
        _process_events(250)
        assert app2.settings.mode == ReaderMode.PINNED
        assert app2.window.isVisible() is True
        assert app2.settings.transparent_mode is True
        assert app2.settings.text_opacity == 0.70
        assert app2.settings.font_bold is True
        assert app2.window._top_bar.isVisible() is False
        assert app2.window._bottom_bar.isVisible() is False
    finally:
        app2.shutdown()
