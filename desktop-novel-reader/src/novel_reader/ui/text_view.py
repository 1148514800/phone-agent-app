"""Smooth continuous-scroll text view supporting arbitrarily large TXT novels.

Uses a newline-aligned sliding text window inside QTextEdit with exact
Python code-point <-> Qt UTF-16 code-unit index mapping so emojis and rare
non-BMP CJK characters never cause chapter jump or reading progress drift.
"""

from __future__ import annotations

from bisect import bisect_left, bisect_right

from PySide6.QtCore import QPoint, QTimer, Qt, Signal
from PySide6.QtGui import QColor, QFont, QPalette, QTextBlockFormat, QTextCursor
from PySide6.QtWidgets import QFrame, QTextEdit

from novel_reader.models import AppSettings, BookDocument

SINGLE_PASS_LIMIT = 64_000
WINDOW_CHARS = 48_000
SHIFT_STEP_CHARS = 20_000
JUMP_BACK_CONTEXT = 6_000


class Utf16IndexMapper:
    """Exact O(log K) bijection between Python str indices and Qt UTF-16 positions.

    Fast-paths to O(1) identity whenever the window contains only BMP characters.
    """

    def __init__(self, text: str = "") -> None:
        self._py_len = len(text)
        utf16_len = len(text.encode("utf-16-le")) >> 1
        self._qt_len = utf16_len
        if utf16_len == self._py_len:
            self._astral_py: list[int] = []
            self._astral_qt_ends: list[int] = []
        else:
            self._astral_py = [i for i, ch in enumerate(text) if ord(ch) > 0xFFFF]
            self._astral_qt_ends = [p + idx + 1 for idx, p in enumerate(self._astral_py)]

    @property
    def has_surrogates(self) -> bool:
        return bool(self._astral_py)

    def py_to_qt(self, py_idx: int) -> int:
        clamped = max(0, min(py_idx, self._py_len))
        if not self._astral_py:
            return clamped
        return clamped + bisect_left(self._astral_py, clamped)

    def qt_to_py(self, qt_idx: int) -> int:
        clamped = max(0, min(qt_idx, self._qt_len))
        if not self._astral_qt_ends:
            return clamped
        return clamped - bisect_right(self._astral_qt_ends, clamped)


class NovelTextView(QTextEdit):
    """Read-only continuous scrolling text area with sliding-window large-file support."""

    positionChanged = Signal(int)  # Global Python character offset at viewport top

    def __init__(self, parent=None) -> None:
        super().__init__(parent)
        self.setReadOnly(True)
        self.setFrameShape(QFrame.Shape.NoFrame)
        self.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAsNeeded)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.setAcceptDrops(False)
        self.setContextMenuPolicy(Qt.ContextMenuPolicy.NoContextMenu)
        self.setAutoFillBackground(False)
        self.viewport().setAutoFillBackground(False)
        self.document().setDocumentMargin(12)

        self._book: BookDocument | None = None
        self._window_start: int = 0
        self._window_end: int = 0
        self._index_mapper = Utf16IndexMapper()
        self._suppress_scroll: bool = False
        self._line_spacing: float = 1.65
        self._font_size: int = 15

        self._shift_pending = False
        self._shift_timer = QTimer(self)
        self._shift_timer.setSingleShot(True)
        self._shift_timer.setInterval(16)
        self._shift_timer.timeout.connect(self._check_window_shift)

        self.verticalScrollBar().valueChanged.connect(self._on_scroll_value_changed)
        self._show_empty_state()

    @property
    def book(self) -> BookDocument | None:
        return self._book

    @property
    def window_range(self) -> tuple[int, int]:
        return self._window_start, self._window_end

    def apply_style(self, settings: AppSettings) -> None:
        """Apply font, line spacing, and theme colors without losing reading position."""
        anchor = self.current_char_offset() if self._book is not None else 0
        self._line_spacing = settings.line_spacing
        self._font_size = settings.font_size

        font = QFont(settings.font_family, settings.font_size)
        font.setBold(bool(settings.font_bold))
        font.setStyleStrategy(QFont.StyleStrategy.PreferAntialias)
        self.setFont(font)

        bg = QColor(settings.bg_color)
        fg = QColor(settings.text_color)
        text_alpha = max(0.20, min(1.0, float(settings.text_opacity)))
        fg_css = f"rgba({fg.red()}, {fg.green()}, {fg.blue()}, {text_alpha:.2f})"
        fg_qcolor = QColor(fg.red(), fg.green(), fg.blue(), int(round(text_alpha * 255)))
        is_dark = bg.lightness() < 128
        thumb = "rgba(255, 255, 255, 55)" if is_dark else "rgba(0, 0, 0, 48)"
        thumb_hover = "rgba(255, 255, 255, 95)" if is_dark else "rgba(0, 0, 0, 85)"

        if settings.transparent_mode:
            bg_css = "transparent"
            self.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        else:
            bg_css = bg.name()
            self.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAsNeeded)

        self.setStyleSheet(
            f"""
            QTextEdit {{
                background-color: {bg_css};
                color: {fg_css};
                border: none;
                padding: 2px 6px;
                selection-background-color: {"rgba(255, 255, 255, 40)" if is_dark else "rgba(0, 0, 0, 28)"};
                selection-color: {fg_css};
            }}
            QScrollBar:vertical {{
                background: transparent;
                width: 6px;
                margin: 2px 1px 2px 0px;
            }}
            QScrollBar::handle:vertical {{
                background: {thumb};
                border-radius: 3px;
                min-height: 24px;
            }}
            QScrollBar::handle:vertical:hover {{
                background: {thumb_hover};
            }}
            QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical,
            QScrollBar::add-page:vertical, QScrollBar::sub-page:vertical {{
                background: none;
                height: 0px;
            }}
            """
        )

        pal = self.palette()
        pal.setColor(QPalette.ColorRole.Base, QColor(0, 0, 0, 0) if settings.transparent_mode else bg)
        pal.setColor(QPalette.ColorRole.Text, fg_qcolor)
        self.setPalette(pal)

        self._apply_block_formatting()
        if self._book is not None:
            self._scroll_local_py_offset(anchor - self._window_start)

    def set_book(self, book: BookDocument, initial_offset: int = 0) -> None:
        self._book = book
        clamped = max(0, min(initial_offset, book.total_chars))
        self._load_window_around(clamped, exact_scroll_offset=clamped)

    def scroll_to_offset(self, global_offset: int) -> None:
        if self._book is None:
            return
        target = max(0, min(global_offset, self._book.total_chars))
        margin = 1024
        in_window = (
            (self._window_start == 0 or target >= self._window_start + margin)
            and (
                self._window_end >= self._book.total_chars
                or target <= self._window_end - margin
            )
        )
        if in_window and self._window_end > self._window_start:
            self._scroll_local_py_offset(target - self._window_start)
            self.positionChanged.emit(target)
        else:
            self._load_window_around(target, exact_scroll_offset=target)

    def current_char_offset(self) -> int:
        if self._book is None or self._book.total_chars == 0:
            return 0
        sb = self.verticalScrollBar()
        if sb.maximum() > 0 and sb.value() >= sb.maximum() and self._window_end >= self._book.total_chars:
            return self._book.total_chars
        qt_pos = self.cursorForPosition(QPoint(6, 6)).position()
        local_py = self._index_mapper.qt_to_py(qt_pos)
        return max(0, min(self._book.total_chars, self._window_start + local_py))

    def _show_empty_state(self) -> None:
        self._suppress_scroll = True
        try:
            self._index_mapper = Utf16IndexMapper()
            self.setPlainText(
                "\n\n尚未导入小说\n\n"
                "点击右上角「导入」或菜单栏图标打开本地 TXT 文件。\n"
                "支持 UTF-8 / GBK / GB18030 / Big5 编码，自动识别章节并保存进度。"
            )
            self._apply_block_formatting()
        finally:
            self._suppress_scroll = False

    def _snap_start_to_newline(self, text: str, pos: int) -> int:
        if pos <= 0:
            return 0
        nl = text.rfind("\n", max(0, pos - 2048), pos)
        return nl + 1 if nl != -1 else pos

    def _snap_end_to_newline(self, text: str, pos: int) -> int:
        total = len(text)
        if pos >= total:
            return total
        nl = text.find("\n", pos, min(total, pos + 2048))
        return nl + 1 if nl != -1 else pos

    def _set_window_slice(self, start: int, end: int, local_py: int, sub_pixel_delta: int = 0) -> None:
        assert self._book is not None
        slice_text = self._book.text[start:end]
        self._window_start = start
        self._window_end = end
        self._index_mapper = Utf16IndexMapper(slice_text)

        self._suppress_scroll = True
        self.setUpdatesEnabled(False)
        try:
            self.setPlainText(slice_text)
            self._apply_block_formatting()
            self._scroll_local_py_offset(local_py, sub_pixel_delta=sub_pixel_delta)
        finally:
            self.setUpdatesEnabled(True)
            self._suppress_scroll = False

    def _load_window_around(
        self,
        center_offset: int,
        exact_scroll_offset: int,
        sub_pixel_delta: int = 0,
    ) -> None:
        if self._book is None:
            return
        text = self._book.text
        total = len(text)

        if total <= SINGLE_PASS_LIMIT:
            start, end = 0, total
        else:
            raw_start = max(0, center_offset - JUMP_BACK_CONTEXT)
            raw_end = min(total, raw_start + WINDOW_CHARS)
            if raw_end == total:
                raw_start = max(0, total - WINDOW_CHARS)
            start = self._snap_start_to_newline(text, raw_start)
            end = self._snap_end_to_newline(text, raw_end)

        local_py = max(0, min(exact_scroll_offset - start, end - start))
        self._set_window_slice(start, end, local_py, sub_pixel_delta=sub_pixel_delta)
        self.positionChanged.emit(self.current_char_offset())

    def _apply_block_formatting(self) -> None:
        cursor = QTextCursor(self.document())
        cursor.select(QTextCursor.SelectionType.Document)
        fmt = QTextBlockFormat()
        fmt.setLineHeight(
            int(round(self._line_spacing * 100)),
            QTextBlockFormat.LineHeightTypes.ProportionalHeight.value,
        )
        fmt.setBottomMargin(max(2.0, self._font_size * 0.35))
        cursor.mergeBlockFormat(fmt)

    def _scroll_local_py_offset(self, local_py: int, sub_pixel_delta: int = 0) -> None:
        qt_pos = self._index_mapper.py_to_qt(local_py)
        doc_len = max(0, self.document().characterCount() - 1)
        clamped_qt = max(0, min(qt_pos, doc_len))
        cursor = QTextCursor(self.document())
        cursor.setPosition(clamped_qt)
        rect = self.cursorRect(cursor)
        sb = self.verticalScrollBar()
        target_val = sb.value() + rect.top() - sub_pixel_delta
        sb.setValue(max(sb.minimum(), min(sb.maximum(), target_val)))

    def _on_scroll_value_changed(self, _value: int) -> None:
        if self._suppress_scroll or self._book is None:
            return
        self.positionChanged.emit(self.current_char_offset())
        if self._book.total_chars > SINGLE_PASS_LIMIT and not self._shift_pending:
            self._shift_pending = True
            self._shift_timer.start()

    def _check_window_shift(self) -> None:
        self._shift_pending = False
        if self._suppress_scroll or self._book is None:
            return
        total = self._book.total_chars
        if total <= SINGLE_PASS_LIMIT:
            return

        sb = self.verticalScrollBar()
        max_val = sb.maximum()
        if max_val <= 0:
            return

        threshold = max(120, self.viewport().height()) * 2
        val = sb.value()

        need_forward = val >= max_val - threshold and self._window_end < total
        need_backward = val <= threshold and self._window_start > 0
        if not (need_forward or need_backward):
            return

        anchor_cursor = self.cursorForPosition(QPoint(6, 6))
        anchor_rect = self.cursorRect(anchor_cursor)
        anchor_global = self._window_start + self._index_mapper.qt_to_py(anchor_cursor.position())
        sub_pixel_delta = anchor_rect.top()

        text = self._book.text
        if need_forward:
            new_start = self._snap_start_to_newline(
                text, max(0, min(anchor_global - 4096, self._window_start + SHIFT_STEP_CHARS))
            )
        else:
            new_start = self._snap_start_to_newline(
                text, max(0, self._window_start - SHIFT_STEP_CHARS)
            )
        new_end = self._snap_end_to_newline(text, min(total, new_start + WINDOW_CHARS))

        if new_start == self._window_start and new_end == self._window_end:
            return

        local_anchor = max(0, min(anchor_global - new_start, new_end - new_start))
        self._set_window_slice(new_start, new_end, local_anchor, sub_pixel_delta=sub_pixel_delta)
