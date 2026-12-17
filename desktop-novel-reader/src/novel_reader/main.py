"""Application coordinator and entrypoint for Novel Reader v0.1.1."""

from __future__ import annotations

import argparse
import logging
import os
from pathlib import Path
import signal
import sys
import time

from PySide6.QtCore import QObject, QTimer, Qt
from PySide6.QtGui import QCursor, QGuiApplication
from PySide6.QtWidgets import QApplication, QFileDialog, QMessageBox

from novel_reader import __version__
from novel_reader.hover_controller import HoverController
from novel_reader.models import AppSettings, BookDocument, BookProgress, ReaderMode, WindowRect
from novel_reader.platform import create_hotkey_manager, create_window_adapter
from novel_reader.screen_utils import (
    default_window_rect,
    ensure_rect_on_screens,
    get_qt_screen_geometries,
)
from novel_reader.storage import StateStore, default_config_dir
from novel_reader.ui.reader_window import BookLoadWorker, ReaderWindow
from novel_reader.ui.settings_dialog import SettingsDialog
from novel_reader.ui.tray import ReaderTray

logger = logging.getLogger(__name__)


class NovelReaderApp(QObject):
    """Coordinates window, hover polling, tray, hotkeys, storage, and multi-screen recovery."""

    def __init__(
        self,
        app: QApplication,
        config_dir: Path | None = None,
        enable_hotkeys: bool = True,
        enable_tray: bool = True,
        initial_book: str | None = None,
    ) -> None:
        super().__init__()
        self.app = app
        self.app.setQuitOnLastWindowClosed(False)

        self.store = StateStore(config_dir=config_dir)
        self.settings = self.store.load()
        # Always open in PINNED mode by default so the reader window is visible on launch
        # (can be overridden by --mode CLI argument or switched immediately via bar/tray/hotkey).
        self.settings.mode = ReaderMode.PINNED

        self.window_adapter = create_window_adapter()
        self.window_adapter.configure_application()

        self.hotkey_manager = create_hotkey_manager()
        self.hotkey_results = []

        screens, primary = get_qt_screen_geometries()
        self._target_rect = ensure_rect_on_screens(self.settings.window_rect, screens, primary)
        self.settings.window_rect = self._target_rect

        self.window = ReaderWindow(self.settings)
        self.window.apply_window_rect(self._target_rect)
        self.window_adapter.configure_reader_window(self.window)
        self.window_adapter.set_transparent_style(self.window, self.settings.transparent_mode)

        self.hover = HoverController(
            get_cursor_pos=self._cursor_pos,
            show_window=self._show_reader,
            hide_window=self._hide_reader,
            is_window_visible=self.window.isVisible,
            target_rect=self._target_rect,
            mode=self.settings.mode,
        )

        self._poll_timer = QTimer(self)
        self._poll_timer.setInterval(self.settings.poll_interval_ms)
        self._poll_timer.timeout.connect(self._on_poll_tick)

        self._save_timer = QTimer(self)
        self._save_timer.setSingleShot(True)
        self._save_timer.setInterval(800)
        self._save_timer.timeout.connect(self._flush_state)

        self._peek_timer = QTimer(self)
        self._peek_timer.setSingleShot(True)
        self._peek_timer.timeout.connect(lambda: self.hover.release_lock("peek"))

        # Monotonic generation counter & worker registry prevent concurrent load races
        self._load_generation: int = 0
        self._active_workers: set[BookLoadWorker] = set()
        self._shutdown_done: bool = False
        self._settings_dialog: SettingsDialog | None = None
        self.tray: ReaderTray | None = None

        self._wire_window_signals()
        self._wire_screen_signals()

        if enable_hotkeys:
            self.hotkey_results = self.hotkey_manager.register_defaults(
                on_toggle_pause=self.toggle_pause_mode,
                on_toggle_pin=self.toggle_pin_mode,
                on_cycle_mode=self.cycle_mode,
                on_toggle_transparent=self.toggle_transparent_mode,
            )

        if enable_tray:
            self._setup_tray()

        self.hover.evaluate()
        self._poll_timer.start()

        book_to_open = initial_book or self.settings.last_book_path
        if book_to_open and Path(book_to_open).is_file():
            self.open_book(book_to_open)

        self.app.aboutToQuit.connect(self.shutdown)

    def _cursor_pos(self) -> tuple[int, int]:
        pos = QCursor.pos()
        return pos.x(), pos.y()

    def _on_poll_tick(self) -> None:
        self.hover.poll_once()
        self._update_transparent_top_bar()

    def _update_transparent_top_bar(self) -> None:
        if not self.settings.transparent_mode or not self.window.isVisible():
            self.window.set_transparent_bar_revealed(False)
            return
        if "drag" in self.hover.active_locks:
            self.window.set_transparent_bar_revealed(True)
            return
        px, py = self._cursor_pos()
        r = self._target_rect
        in_top_strip = (r.x <= px < r.right) and (r.y <= py < r.y + 34)
        self.window.set_transparent_bar_revealed(in_top_strip)

    def _show_reader(self) -> None:
        if self.window.current_window_rect() != self._target_rect:
            self.window.apply_window_rect(self._target_rect)
        self.window_adapter.show_without_activating(self.window)

    def _hide_reader(self) -> None:
        self.window_adapter.hide_window(self.window)

    def _wire_window_signals(self) -> None:
        self.window.importRequested.connect(self.prompt_import_book)
        self.window.settingsRequested.connect(self.open_settings)
        self.window.modeToggleRequested.connect(self.toggle_pin_mode)
        self.window.modeSelected.connect(self.set_mode)
        self.window.transparentToggleRequested.connect(self.toggle_transparent_mode)
        self.window.textOpacityAdjustRequested.connect(self.adjust_text_opacity)
        self.window.contextMenuOpening.connect(self.window_adapter.activate_for_dialog)
        self.window.fileDropped.connect(self.open_book)
        self.window.geometryUpdated.connect(self._on_window_geometry_updated)
        self.window.readingProgressChanged.connect(self._on_reading_progress_changed)
        self.window.interactionStarted.connect(self.hover.acquire_lock)
        self.window.interactionEnded.connect(self.hover.release_lock)

    def _wire_screen_signals(self) -> None:
        self.app.screenAdded.connect(lambda _s: self._recover_window_geometry())
        self.app.screenRemoved.connect(lambda _s: self._recover_window_geometry())
        for screen in QGuiApplication.screens():
            screen.availableGeometryChanged.connect(lambda _r: self._recover_window_geometry())

    def _setup_tray(self) -> None:
        self.tray = ReaderTray(self.settings.mode, parent=self)
        self.tray.set_hotkey_results(self.hotkey_results)
        self.tray.update_transparent_mode(self.settings.transparent_mode)
        self.tray.update_recent_books(self.settings.books, self.settings.last_book_path)
        self.tray.modeSelected.connect(self.set_mode)
        self.tray.transparentToggled.connect(self.set_transparent_mode)
        self.tray.importRequested.connect(self.prompt_import_book)
        self.tray.recentBookSelected.connect(self.open_book)
        self.tray.encodingSelected.connect(self.set_book_encoding)
        self.tray.peekRequested.connect(self.peek_window)
        self.tray.resetPositionRequested.connect(self.reset_window_position)
        self.tray.settingsRequested.connect(self.open_settings)
        self.tray.quitRequested.connect(self.quit)
        self.tray.menuAboutToShow.connect(lambda: self.hover.acquire_lock("tray_menu"))
        self.tray.menuAboutToHide.connect(lambda: self.hover.release_lock("tray_menu"))
        self.tray.show()

    def set_mode(self, mode: ReaderMode) -> None:
        self.settings.mode = mode
        self.window.set_mode_indicator(mode)
        if self.tray is not None:
            self.tray.update_mode(mode)
        self.hover.set_mode(mode)
        self._schedule_save()

    def toggle_pause_mode(self) -> None:
        self.set_mode(
            ReaderMode.HOVER if self.settings.mode == ReaderMode.PAUSED else ReaderMode.PAUSED
        )

    def toggle_pin_mode(self) -> None:
        self.set_mode(
            ReaderMode.HOVER if self.settings.mode == ReaderMode.PINNED else ReaderMode.PINNED
        )

    def set_transparent_mode(self, enabled: bool) -> None:
        self.settings.transparent_mode = bool(enabled)
        if not self.settings.transparent_mode:
            self.window.set_transparent_bar_revealed(False)
        self.window.apply_settings(self.settings)
        self.window_adapter.set_transparent_style(self.window, self.settings.transparent_mode)
        if self.tray is not None:
            self.tray.update_transparent_mode(self.settings.transparent_mode)
        self._schedule_save()

    def toggle_transparent_mode(self) -> None:
        self.set_transparent_mode(not self.settings.transparent_mode)

    def adjust_text_opacity(self, delta: float) -> None:
        self.settings.text_opacity = max(
            0.20, min(1.0, round(self.settings.text_opacity + delta, 2))
        )
        self.window.apply_settings(self.settings)
        self._schedule_save()

    def cycle_mode(self) -> None:
        order = (ReaderMode.HOVER, ReaderMode.PINNED, ReaderMode.PAUSED)
        self.set_mode(order[(order.index(self.settings.mode) + 1) % len(order)])

    def peek_window(self, duration_ms: int = 2000) -> None:
        if self.settings.mode == ReaderMode.PAUSED:
            self.set_mode(ReaderMode.HOVER)
        self.hover.acquire_lock("peek")
        self._peek_timer.start(duration_ms)

    def reset_window_position(self) -> None:
        _screens, primary = get_qt_screen_geometries()
        self._target_rect = default_window_rect(primary)
        self.settings.window_rect = self._target_rect
        self.hover.set_target_rect(self._target_rect)
        self.window.apply_window_rect(self._target_rect)
        self._schedule_save()
        self.peek_window(1800)

    def _recover_window_geometry(self) -> None:
        screens, primary = get_qt_screen_geometries()
        recovered = ensure_rect_on_screens(self._target_rect, screens, primary)
        if recovered != self._target_rect:
            self._target_rect = recovered
            self.settings.window_rect = recovered
            self.hover.set_target_rect(recovered)
            self.window.apply_window_rect(recovered)
            self._schedule_save()

    def _on_window_geometry_updated(self, rect: WindowRect) -> None:
        self._target_rect = rect
        self.settings.window_rect = rect
        self.hover.set_target_rect(rect)
        self._schedule_save()

    def prompt_import_book(self) -> None:
        self.hover.acquire_lock("file_dialog")
        try:
            self.window_adapter.activate_for_dialog()
            start_dir = ""
            if self.settings.last_book_path:
                parent = Path(self.settings.last_book_path).parent
                if parent.is_dir():
                    start_dir = str(parent)
            file_path, _ = QFileDialog.getOpenFileName(
                None,
                "选择本地 TXT 小说",
                start_dir,
                "文本文件 (*.txt);;所有文件 (*)",
            )
        finally:
            self.hover.release_lock("file_dialog")

        if file_path:
            self.open_book(file_path)

    def open_book(
        self,
        file_path: str,
        encoding_override: str | None = None,
        initial_offset: int | None = None,
    ) -> None:
        resolved = str(Path(file_path).expanduser().resolve())
        if not Path(resolved).is_file():
            logger.warning("Book file not found: %s", resolved)
            return

        saved = self.settings.books.get(resolved)
        offset = (
            initial_offset
            if initial_offset is not None
            else (saved.char_offset if saved is not None else 0)
        )
        enc_pref = (
            encoding_override
            if encoding_override is not None
            else (saved.encoding_override if saved is not None else "auto")
        )

        # Invalidate any older in-flight load workers without blocking the UI thread
        self._load_generation += 1
        request_id = self._load_generation
        for old_worker in list(self._active_workers):
            old_worker.requestInterruption()

        self.window.set_loading_state(Path(resolved).stem)

        worker = BookLoadWorker(
            request_id=request_id,
            file_path=resolved,
            initial_offset=offset,
            encoding_override=enc_pref or "auto",
            parent=self,
        )
        self._active_workers.add(worker)
        worker.loaded.connect(self._on_book_loaded)
        worker.failed.connect(self._on_book_load_failed)
        worker.finished.connect(lambda w=worker: self._cleanup_worker(w))
        worker.start()

    def set_book_encoding(self, encoding_override: str) -> None:
        """Reload the active book using a manual encoding (or 'auto') at current progress."""
        pref = (encoding_override or "auto").strip().lower()
        current_path = self.settings.last_book_path
        if not current_path or not Path(current_path).is_file():
            if self.tray is not None:
                self.tray.update_encoding(pref)
            return

        bp = self.settings.books.get(current_path)
        if bp is None:
            bp = BookProgress(file_path=current_path, title=Path(current_path).stem)
            self.settings.books[current_path] = bp
        bp.encoding_override = pref
        current_offset = self.window.text_view.current_char_offset()
        bp.char_offset = current_offset
        self._schedule_save()
        self.open_book(current_path, encoding_override=pref, initial_offset=current_offset)

    def _cleanup_worker(self, worker: BookLoadWorker) -> None:
        self._active_workers.discard(worker)
        worker.deleteLater()

    def _on_book_loaded(self, request_id: int, book: BookDocument, initial_offset: int) -> None:
        if request_id != self._load_generation:
            return

        self.settings.last_book_path = book.file_path
        bp = self.settings.books.get(book.file_path)
        if bp is None:
            bp = BookProgress(file_path=book.file_path, title=book.title)
        bp.title = book.title
        bp.total_chars = book.total_chars
        bp.encoding = book.encoding
        bp.char_offset = max(0, min(initial_offset, book.total_chars))
        bp.chapter_index = max(0, book.chapter_index_for_offset(bp.char_offset))
        bp.last_opened = time.time()
        self.settings.books[book.file_path] = bp

        self.window.set_book(book, initial_offset=bp.char_offset)
        if self.tray is not None:
            self.tray.update_recent_books(self.settings.books, self.settings.last_book_path)
            self.tray.update_encoding(bp.encoding_override, bp.encoding)
        self._flush_state()

    def _on_book_load_failed(self, request_id: int, file_path: str, error: str) -> None:
        if request_id != self._load_generation:
            return
        logger.error("Failed to open %s: %s", file_path, error)
        self.hover.acquire_lock("file_dialog")
        try:
            self.window_adapter.activate_for_dialog()
            QMessageBox.warning(None, "无法打开小说", f"读取文件失败：\n{file_path}\n\n{error}")
        finally:
            self.hover.release_lock("file_dialog")

    def _on_reading_progress_changed(
        self, file_path: str, offset: int, total_chars: int, chapter_idx: int
    ) -> None:
        bp = self.settings.books.get(file_path)
        if bp is None:
            bp = BookProgress(file_path=file_path, title=Path(file_path).stem)
            self.settings.books[file_path] = bp
        bp.char_offset = offset
        bp.total_chars = total_chars
        bp.chapter_index = chapter_idx
        self._schedule_save()

    def open_settings(self) -> None:
        if self._settings_dialog is not None and self._settings_dialog.isVisible():
            self.window_adapter.activate_for_dialog(self._settings_dialog)
            return

        bp = self.settings.books.get(self.settings.last_book_path)
        enc_override = bp.encoding_override if bp is not None else "auto"
        detected_enc = bp.encoding if bp is not None else ""

        self.hover.acquire_lock("settings")
        dlg = SettingsDialog(
            self.settings,
            self.hotkey_results,
            current_encoding_override=enc_override,
            detected_encoding=detected_enc,
        )
        dlg.settingsChanged.connect(self._on_settings_changed)
        dlg.encodingChanged.connect(self.set_book_encoding)
        dlg.finished.connect(self._on_settings_closed)
        self._settings_dialog = dlg
        dlg.show()
        self.window_adapter.activate_for_dialog(dlg)

    def _on_settings_changed(self, updated: AppSettings) -> None:
        self.settings.font_family = updated.font_family
        self.settings.font_size = updated.font_size
        self.settings.font_bold = bool(updated.font_bold)
        self.settings.line_spacing = updated.line_spacing
        self.settings.bg_color = updated.bg_color
        self.settings.text_color = updated.text_color
        self.settings.text_opacity = updated.text_opacity
        self.settings.opacity = updated.opacity
        self.settings.transparent_mode = bool(updated.transparent_mode)
        self.settings.poll_interval_ms = updated.poll_interval_ms
        self.settings.clamped()

        if not self.settings.transparent_mode:
            self.window.set_transparent_bar_revealed(False)
        self.window.apply_settings(self.settings)
        self.window_adapter.set_transparent_style(self.window, self.settings.transparent_mode)
        if self.tray is not None:
            self.tray.update_transparent_mode(self.settings.transparent_mode)
        self._poll_timer.setInterval(self.settings.poll_interval_ms)
        self._schedule_save()

    def _on_settings_closed(self, _result: int) -> None:
        self._settings_dialog = None
        self._flush_state()
        self.hover.release_lock("settings")

    def _schedule_save(self) -> None:
        self._save_timer.start()

    def _flush_state(self) -> None:
        try:
            self.store.save(self.settings)
        except Exception as exc:
            logger.warning("Failed to save state: %s", exc)

    def quit(self) -> None:
        self.shutdown()
        self.app.quit()

    def shutdown(self) -> None:
        if self._shutdown_done:
            return
        self._shutdown_done = True
        self._load_generation += 1  # Discard all pending worker completions

        self._poll_timer.stop()
        self._peek_timer.stop()
        self._save_timer.stop()

        for worker in list(self._active_workers):
            worker.requestInterruption()
            try:
                worker.loaded.disconnect()
                worker.failed.disconnect()
            except RuntimeError:
                pass
            if worker.isRunning():
                worker.wait(5000)
        self._active_workers.clear()

        self.hotkey_manager.unregister_all()
        if self.tray is not None:
            self.tray.hide()
        self._flush_state()


def _parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=f"Novel Reader v{__version__} — 跨平台悬浮小说阅读器")
    parser.add_argument("book", nargs="?", help="启动时打开的本地 TXT 小说路径")
    parser.add_argument("--config-dir", help="自定义配置与进度存储目录")
    parser.add_argument(
        "--mode",
        choices=[m.value for m in ReaderMode],
        help="启动时覆盖运行模式 (hover / pinned / paused)",
    )
    parser.add_argument("--no-hotkeys", action="store_true", help="禁用全局快捷键注册")
    parser.add_argument("--verbose", action="store_true", help="输出调试日志")
    return parser.parse_args(argv)


def _setup_crash_logging(config_dir: Path, verbose: bool) -> None:
    """Log to <config>/novel-reader.log so double-click launches never fail silently."""
    import faulthandler

    from PySide6.QtCore import QtMsgType, qInstallMessageHandler

    handlers: list[logging.Handler] = []
    if sys.stderr is not None:
        handlers.append(logging.StreamHandler())
    try:
        config_dir.mkdir(parents=True, exist_ok=True)
        log_path = config_dir / "novel-reader.log"
        if log_path.exists() and log_path.stat().st_size > 1_000_000:
            log_path.unlink()
        handlers.append(logging.FileHandler(log_path, encoding="utf-8"))
        faulthandler.enable(file=open(log_path, "a", encoding="utf-8"))  # noqa: SIM115
    except OSError:
        pass
    logging.basicConfig(
        level=logging.DEBUG if verbose else logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        handlers=handlers,
    )
    logging.info("Novel Reader %s starting (%s, Python %s)", __version__, sys.platform, sys.version.split()[0])

    qt_logger = logging.getLogger("qt")
    levels = {
        QtMsgType.QtDebugMsg: logging.DEBUG,
        QtMsgType.QtInfoMsg: logging.INFO,
        QtMsgType.QtWarningMsg: logging.WARNING,
        QtMsgType.QtCriticalMsg: logging.ERROR,
        QtMsgType.QtFatalMsg: logging.CRITICAL,
    }
    qInstallMessageHandler(lambda mode, _ctx, msg: qt_logger.log(levels.get(mode, logging.INFO), msg))

    def _excepthook(exc_type, exc, tb) -> None:
        logging.critical("Unhandled exception", exc_info=(exc_type, exc, tb))
        if QApplication.instance() is not None:
            QMessageBox.critical(None, "Novel Reader 出错", f"{exc_type.__name__}: {exc}\n\n日志：{config_dir / 'novel-reader.log'}")

    sys.excepthook = _excepthook


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(sys.argv[1:] if argv is None else argv)
    config_dir = Path(args.config_dir).expanduser() if args.config_dir else default_config_dir()
    _setup_crash_logging(config_dir, args.verbose)

    if sys.platform == "darwin":
        os.environ.setdefault("QT_MAC_DISABLE_FOREGROUND_APPLICATION_TRANSFORM", "1")
    elif sys.platform.startswith("linux"):
        # Global cursor polling needs X11 (XWayland works); fall back to Wayland if absent.
        os.environ.setdefault("QT_QPA_PLATFORM", "xcb;wayland")

    QApplication.setHighDpiScaleFactorRoundingPolicy(
        Qt.HighDpiScaleFactorRoundingPolicy.PassThrough
    )
    qt_app = QApplication(sys.argv)
    qt_app.setApplicationName("Novel Reader")
    qt_app.setApplicationVersion(__version__)

    signal.signal(signal.SIGINT, lambda *_: qt_app.quit())
    sig_timer = QTimer()
    sig_timer.start(250)
    sig_timer.timeout.connect(lambda: None)

    controller = NovelReaderApp(
        qt_app,
        config_dir=config_dir,
        enable_hotkeys=not args.no_hotkeys,
        initial_book=args.book,
    )
    if args.mode:
        controller.set_mode(ReaderMode(args.mode))

    return qt_app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
