"""Frameless always-on-top novel reader window with drag, 8-edge resize, and inline chapter list."""

from __future__ import annotations

from pathlib import Path

from PySide6.QtCore import (
    QEvent,
    QPoint,
    QRect,
    QStringListModel,
    QThread,
    Qt,
    Signal,
)
from PySide6.QtGui import QColor, QDragEnterEvent, QDropEvent, QMouseEvent
from PySide6.QtWidgets import (
    QFrame,
    QHBoxLayout,
    QLabel,
    QListView,
    QMenu,
    QPushButton,
    QSizePolicy,
    QStackedLayout,
    QVBoxLayout,
    QWidget,
)

from novel_reader.models import AppSettings, BookDocument, ReaderMode, WindowRect
from novel_reader.screen_utils import MIN_HEIGHT, MIN_WIDTH
from novel_reader.text_loader import load_book
from novel_reader.ui.text_view import NovelTextView

RESIZE_MARGIN = 6


class BookLoadWorker(QThread):
    """Background worker thread for decoding large TXT novels and parsing chapters."""

    loaded = Signal(int, object, int)  # request_id, BookDocument, initial_offset
    failed = Signal(int, str, str)  # request_id, file_path, error_message

    def __init__(
        self,
        request_id: int,
        file_path: str,
        initial_offset: int = 0,
        encoding_override: str = "auto",
        parent=None,
    ) -> None:
        super().__init__(parent)
        self.request_id = request_id
        self._file_path = file_path
        self._initial_offset = initial_offset
        self._encoding_override = encoding_override

    def run(self) -> None:
        try:
            doc = load_book(self._file_path, preferred_encoding=self._encoding_override)
            if not self.isInterruptionRequested():
                self.loaded.emit(self.request_id, doc, self._initial_offset)
        except Exception as exc:
            if not self.isInterruptionRequested():
                self.failed.emit(self.request_id, self._file_path, str(exc))


class ReaderWindow(QWidget):
    """Minimal, clean Chinese floating novel reader window."""

    importRequested = Signal()
    settingsRequested = Signal()
    modeToggleRequested = Signal()
    modeSelected = Signal(object)  # ReaderMode
    transparentToggleRequested = Signal()
    textOpacityAdjustRequested = Signal(float)
    contextMenuOpening = Signal()
    fileDropped = Signal(str)
    geometryUpdated = Signal(object)  # WindowRect
    readingProgressChanged = Signal(str, int, int, int)  # file_path, offset, total, chapter_idx
    interactionStarted = Signal(str)  # lock reason
    interactionEnded = Signal(str)  # lock reason

    def __init__(self, settings: AppSettings, parent=None) -> None:
        super().__init__(parent)
        self._settings = settings
        self._mode = settings.mode
        self._book: BookDocument | None = None
        self._current_chapter_index: int = -1
        self._chapter_drawer_open: bool = False
        self._transparent_bar_revealed: bool = False

        # Drag / resize state
        self._dragging = False
        self._drag_offset = QPoint()
        self._resizing = False
        self._resize_edges = Qt.Edge(0)
        self._resize_origin_pos = QPoint()
        self._resize_origin_geom = QRect()

        self.setWindowFlags(
            Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.WindowStaysOnTopHint
            | Qt.WindowType.WindowDoesNotAcceptFocus
        )
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setMinimumSize(MIN_WIDTH, MIN_HEIGHT)
        self.setMouseTracking(True)
        self.setAcceptDrops(True)

        self._build_ui()
        self.apply_settings(settings)

    def _build_ui(self) -> None:
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)

        self._card = QFrame(self)
        self._card.setObjectName("readerCard")
        self._card.setMouseTracking(True)
        outer.addWidget(self._card)

        card_layout = QVBoxLayout(self._card)
        card_layout.setContentsMargins(6, 5, 6, 6)
        card_layout.setSpacing(2)

        # Compact Top Bar (draggable)
        self._top_bar = QWidget(self._card)
        self._top_bar.setObjectName("topBar")
        self._top_bar.setFixedHeight(28)
        self._top_bar.setMouseTracking(True)

        top_layout = QHBoxLayout(self._top_bar)
        top_layout.setContentsMargins(6, 0, 4, 0)
        top_layout.setSpacing(4)

        self._title_label = QLabel("Novel Reader", self._top_bar)
        self._title_label.setObjectName("titleLabel")
        self._title_label.setSizePolicy(
            QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Preferred
        )
        self._title_label.setMouseTracking(True)
        self._top_bar.installEventFilter(self)
        self._title_label.installEventFilter(self)
        top_layout.addWidget(self._title_label, 1)

        self._import_btn = self._make_bar_button("导入", "导入本地 TXT 小说")
        self._import_btn.clicked.connect(self.importRequested.emit)
        top_layout.addWidget(self._import_btn)

        self._chapters_btn = self._make_bar_button("目录", "查看章节目录")
        self._chapters_btn.setEnabled(False)
        self._chapters_btn.clicked.connect(self.toggle_chapter_drawer)
        top_layout.addWidget(self._chapters_btn)

        self._transparent_btn = self._make_bar_button("透明", "背景透明模式（仅显示小说文字）")
        self._transparent_btn.clicked.connect(self.transparentToggleRequested.emit)
        top_layout.addWidget(self._transparent_btn)

        self._mode_btn = self._make_bar_button(self._mode.short_label_zh, "切换悬浮 / 固定模式")
        self._mode_btn.clicked.connect(self.modeToggleRequested.emit)
        top_layout.addWidget(self._mode_btn)

        self._settings_btn = self._make_bar_button("设置", "打开阅读设置")
        self._settings_btn.clicked.connect(self.settingsRequested.emit)
        top_layout.addWidget(self._settings_btn)

        card_layout.addWidget(self._top_bar)

        # Middle Reading Area + Inline Chapter Drawer Stack
        self._body_container = QWidget(self._card)
        self._body_container.setMouseTracking(True)
        self._body_stack = QStackedLayout(self._body_container)
        self._body_stack.setContentsMargins(0, 0, 0, 0)

        self.text_view = NovelTextView(self._body_container)
        self.text_view.positionChanged.connect(self._on_text_position_changed)
        self.text_view.viewport().setMouseTracking(True)
        self.text_view.viewport().installEventFilter(self)
        self._body_stack.addWidget(self.text_view)

        self._chapter_panel = QWidget(self._body_container)
        ch_layout = QVBoxLayout(self._chapter_panel)
        ch_layout.setContentsMargins(4, 4, 4, 4)
        ch_layout.setSpacing(4)

        ch_header = QHBoxLayout()
        self._chapter_count_label = QLabel("目录", self._chapter_panel)
        ch_close_btn = self._make_bar_button("返回阅读", "关闭目录")
        ch_close_btn.clicked.connect(self.close_chapter_drawer)
        ch_header.addWidget(self._chapter_count_label)
        ch_header.addStretch(1)
        ch_header.addWidget(ch_close_btn)
        ch_layout.addLayout(ch_header)

        self._chapter_model = QStringListModel(self._chapter_panel)
        self._chapter_list = QListView(self._chapter_panel)
        self._chapter_list.setModel(self._chapter_model)
        self._chapter_list.setEditTriggers(QListView.EditTrigger.NoEditTriggers)
        self._chapter_list.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self._chapter_list.setUniformItemSizes(True)
        self._chapter_list.clicked.connect(self._on_chapter_clicked)
        ch_layout.addWidget(self._chapter_list, 1)

        self._body_stack.addWidget(self._chapter_panel)
        self._body_stack.setCurrentWidget(self.text_view)
        card_layout.addWidget(self._body_container, 1)

        # Compact Bottom Bar
        self._bottom_bar = QWidget(self._card)
        self._bottom_bar.setObjectName("bottomBar")
        self._bottom_bar.setFixedHeight(26)
        self._bottom_bar.setMouseTracking(True)

        bottom_layout = QHBoxLayout(self._bottom_bar)
        bottom_layout.setContentsMargins(4, 0, 6, 0)
        bottom_layout.setSpacing(4)

        self._prev_btn = self._make_bar_button("上一章", "跳转到上一章")
        self._prev_btn.setEnabled(False)
        self._prev_btn.clicked.connect(self.go_prev_chapter)
        bottom_layout.addWidget(self._prev_btn)

        self._next_btn = self._make_bar_button("下一章", "跳转到下一章")
        self._next_btn.setEnabled(False)
        self._next_btn.clicked.connect(self.go_next_chapter)
        bottom_layout.addWidget(self._next_btn)

        self._chapter_label = QLabel("", self._bottom_bar)
        self._chapter_label.setObjectName("chapterLabel")
        self._chapter_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self._chapter_label.setSizePolicy(
            QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Preferred
        )
        bottom_layout.addWidget(self._chapter_label, 1)

        self._progress_label = QLabel("0.0%", self._bottom_bar)
        self._progress_label.setObjectName("progressLabel")
        bottom_layout.addWidget(self._progress_label)

        card_layout.addWidget(self._bottom_bar)

    def _make_bar_button(self, text: str, tooltip: str) -> QPushButton:
        btn = QPushButton(text, self._card)
        btn.setFlat(True)
        btn.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        btn.setCursor(Qt.CursorShape.PointingHandCursor)
        btn.setToolTip(tooltip)
        btn.setFixedHeight(22)
        return btn

    def apply_settings(self, settings: AppSettings) -> None:
        self._settings = settings
        # In transparent mode, keep windowOpacity at 1.0 so text_opacity has full crisp range
        self.setWindowOpacity(1.0 if settings.transparent_mode else settings.opacity)
        self.text_view.apply_style(settings)

        bg = QColor(settings.bg_color)
        fg = QColor(settings.text_color)
        is_dark = bg.lightness() < 128
        pure_text_only = bool(settings.transparent_mode) and not self._chapter_drawer_open

        self._transparent_btn.setText("退出透明" if settings.transparent_mode else "透明")
        self._top_bar.setVisible((not pure_text_only) or self._transparent_bar_revealed)
        self._bottom_bar.setVisible(not pure_text_only)

        border = "rgba(255, 255, 255, 36)" if is_dark else "rgba(0, 0, 0, 32)"
        subtle_fg = "rgba(220, 220, 220, 170)" if is_dark else "rgba(44, 42, 41, 155)"
        hover_bg = "rgba(255, 255, 255, 22)" if is_dark else "rgba(0, 0, 0, 16)"
        disabled_fg = "rgba(160, 160, 160, 90)" if is_dark else "rgba(120, 115, 110, 100)"
        sel_bg = "rgba(255, 255, 255, 32)" if is_dark else "rgba(0, 0, 0, 20)"

        if pure_text_only:
            card_css = (
                "background-color: rgba(0, 0, 0, 0.005); border: none; border-radius: 0px;"
            )
            # When top bar is revealed on hover in transparent mode, render an opaque clickable pill
            pill_bg = "rgba(32, 33, 36, 0.90)" if fg.lightness() > 140 else "rgba(247, 243, 233, 0.94)"
            pill_fg = "#F0F0F0" if fg.lightness() > 140 else "#2C2A29"
            top_bar_css = (
                f"#topBar {{ background-color: {pill_bg}; border-radius: 6px; border: 1px solid {border}; }}"
                f"#topBar QLabel, #topBar QPushButton {{ color: {pill_fg}; }}"
            )
        else:
            card_css = (
                f"background-color: {bg.name()}; border: 1px solid {border}; border-radius: 6px;"
            )
            top_bar_css = "#topBar { background: transparent; border: none; }"

        self.setStyleSheet(
            f"""
            ReaderWindow {{
                background: transparent;
            }}
            #readerCard {{
                {card_css}
            }}
            {top_bar_css}
            #titleLabel {{
                color: {fg.name()};
                font-size: 12px;
                font-weight: 600;
            }}
            #chapterLabel, #progressLabel {{
                color: {subtle_fg};
                font-size: 11px;
            }}
            QPushButton {{
                color: {subtle_fg};
                background: transparent;
                border: none;
                border-radius: 4px;
                padding: 1px 6px;
                font-size: 11px;
            }}
            QPushButton:hover {{
                background-color: {hover_bg};
                color: {fg.name()};
            }}
            QPushButton:disabled {{
                color: {disabled_fg};
            }}
            QListView {{
                background-color: {bg.name()};
                color: {fg.name()};
                border: none;
                font-size: 13px;
                outline: none;
            }}
            QListView::item {{
                padding: 5px 8px;
                border-radius: 4px;
            }}
            QListView::item:selected {{
                background-color: {sel_bg};
                color: {fg.name()};
            }}
            QListView::item:hover {{
                background-color: {hover_bg};
            }}
            """
        )

    def set_transparent_bar_revealed(self, revealed: bool) -> None:
        """Show/hide compact top control pill when hovering the top edge in transparent mode."""
        flag = bool(revealed) and bool(self._settings.transparent_mode)
        if flag == self._transparent_bar_revealed:
            return
        self._transparent_bar_revealed = flag
        if self._settings.transparent_mode and not self._chapter_drawer_open:
            self._top_bar.setVisible(flag)

    def set_mode_indicator(self, mode: ReaderMode) -> None:
        self._mode = mode
        self._mode_btn.setText(mode.short_label_zh)
        self._mode_btn.setToolTip(f"当前：{mode.label_zh}（点击切换悬浮 / 固定）")

    def set_loading_state(self, title: str) -> None:
        self._title_label.setText(f"正在加载：{title}...")

    def set_book(self, book: BookDocument, initial_offset: int = 0) -> None:
        self._book = book
        self.close_chapter_drawer()
        self._title_label.setText(book.title)
        self._title_label.setToolTip(f"{book.title}（{book.encoding}）")

        has_chapters = book.has_chapters
        self._chapters_btn.setEnabled(has_chapters)
        if has_chapters:
            self._chapter_model.setStringList([ch.title for ch in book.chapters])
            self._chapter_count_label.setText(f"目录（共 {len(book.chapters)} 章）")
        else:
            self._chapter_model.setStringList([])
            self._chapter_count_label.setText("目录")

        self.text_view.set_book(book, initial_offset=initial_offset)
        self._refresh_footer(self.text_view.current_char_offset())

    def current_window_rect(self) -> WindowRect:
        g = self.geometry()
        return WindowRect(g.x(), g.y(), g.width(), g.height())

    def apply_window_rect(self, rect: WindowRect) -> None:
        self.setGeometry(rect.x, rect.y, rect.width, rect.height)

    def toggle_chapter_drawer(self) -> None:
        if self._book is None or not self._book.has_chapters:
            return
        if self._chapter_drawer_open:
            self.close_chapter_drawer()
        else:
            self._chapter_drawer_open = True
            self.interactionStarted.emit("chapter_popup")
            self._body_stack.setCurrentWidget(self._chapter_panel)
            if self._settings.transparent_mode:
                self.apply_settings(self._settings)
            if 0 <= self._current_chapter_index < len(self._book.chapters):
                idx = self._chapter_model.index(self._current_chapter_index)
                self._chapter_list.setCurrentIndex(idx)
                self._chapter_list.scrollTo(idx, QListView.ScrollHint.PositionAtCenter)

    def close_chapter_drawer(self) -> None:
        if self._chapter_drawer_open:
            self._chapter_drawer_open = False
            self._body_stack.setCurrentWidget(self.text_view)
            if self._settings.transparent_mode:
                self.apply_settings(self._settings)
            self.interactionEnded.emit("chapter_popup")

    def go_prev_chapter(self) -> None:
        if self._book is None or not self._book.has_chapters:
            return
        target = max(0, self._current_chapter_index - 1)
        self.jump_to_chapter(target)

    def go_next_chapter(self) -> None:
        if self._book is None or not self._book.has_chapters:
            return
        target = min(len(self._book.chapters) - 1, self._current_chapter_index + 1)
        self.jump_to_chapter(target)

    def jump_to_chapter(self, chapter_index: int) -> None:
        if self._book is None or not (0 <= chapter_index < len(self._book.chapters)):
            return
        chapter = self._book.chapters[chapter_index]
        self.close_chapter_drawer()
        self.text_view.scroll_to_offset(chapter.start_offset)

    def _on_chapter_clicked(self, model_index) -> None:
        self.jump_to_chapter(model_index.row())

    def _on_text_position_changed(self, offset: int) -> None:
        self._refresh_footer(offset)
        if self._book is not None:
            self.readingProgressChanged.emit(
                self._book.file_path,
                offset,
                self._book.total_chars,
                max(0, self._current_chapter_index),
            )

    def _refresh_footer(self, offset: int) -> None:
        if self._book is None or self._book.total_chars == 0:
            self._chapter_label.setText("")
            self._progress_label.setText("0.0%")
            self._prev_btn.setEnabled(False)
            self._next_btn.setEnabled(False)
            return

        pct = (offset / self._book.total_chars) * 100.0
        self._progress_label.setText(f"{pct:.1f}%")

        if self._book.has_chapters:
            idx = self._book.chapter_index_for_offset(offset)
            self._current_chapter_index = idx
            ch = self._book.chapters[idx]
            title = ch.title if len(ch.title) <= 22 else ch.title[:21] + "…"
            self._chapter_label.setText(title)
            self._chapter_label.setToolTip(ch.title)
            self._prev_btn.setEnabled(idx > 0)
            self._next_btn.setEnabled(idx < len(self._book.chapters) - 1)
        else:
            self._current_chapter_index = -1
            self._chapter_label.setText("全文阅读")
            self._prev_btn.setEnabled(False)
            self._next_btn.setEnabled(False)

    # --- Custom Drag & 8-Edge Resize ---

    def _edges_at(self, pos: QPoint) -> Qt.Edge:
        edges = Qt.Edge(0)
        if pos.x() <= RESIZE_MARGIN:
            edges |= Qt.Edge.LeftEdge
        elif pos.x() >= self.width() - RESIZE_MARGIN:
            edges |= Qt.Edge.RightEdge
        if pos.y() <= RESIZE_MARGIN:
            edges |= Qt.Edge.TopEdge
        elif pos.y() >= self.height() - RESIZE_MARGIN:
            edges |= Qt.Edge.BottomEdge
        return edges

    def _update_resize_cursor(self, edges: Qt.Edge) -> None:
        left = bool(edges & Qt.Edge.LeftEdge)
        right = bool(edges & Qt.Edge.RightEdge)
        top = bool(edges & Qt.Edge.TopEdge)
        bottom = bool(edges & Qt.Edge.BottomEdge)

        if (left and top) or (right and bottom):
            self.setCursor(Qt.CursorShape.SizeFDiagCursor)
        elif (right and top) or (left and bottom):
            self.setCursor(Qt.CursorShape.SizeBDiagCursor)
        elif left or right:
            self.setCursor(Qt.CursorShape.SizeHorCursor)
        elif top or bottom:
            self.setCursor(Qt.CursorShape.SizeVerCursor)
        else:
            self.unsetCursor()

    def _handle_pointer_event(self, event: QMouseEvent, allow_drag: bool) -> bool:
        etype = event.type()
        global_pos = event.globalPosition().toPoint()
        local_pos = self.mapFromGlobal(global_pos)

        if etype == QEvent.Type.MouseButtonPress and event.button() == Qt.MouseButton.LeftButton:
            edges = self._edges_at(local_pos)
            if edges:
                self._start_resize(edges, global_pos)
                return True
            if allow_drag:
                self._start_drag(global_pos)
                return True
        elif etype == QEvent.Type.MouseMove:
            if self._resizing:
                self._perform_resize(global_pos)
                return True
            if self._dragging:
                self._perform_drag(global_pos)
                return True
            self._update_resize_cursor(self._edges_at(local_pos))
        elif etype == QEvent.Type.MouseButtonRelease and event.button() == Qt.MouseButton.LeftButton:
            if self._dragging or self._resizing:
                self._finish_drag_or_resize()
                return True
        return False

    def _show_context_menu(self, global_pos: QPoint) -> None:
        menu = QMenu(self)
        toggle_label = (
            "退出背景透明模式" if self._settings.transparent_mode else "开启背景透明模式（仅显示文字）"
        )
        act_trans = menu.addAction(toggle_label)
        act_trans.triggered.connect(self.transparentToggleRequested.emit)

        act_darker = menu.addAction("文字加深（+15%）")
        act_darker.setEnabled(self._settings.text_opacity < 0.99)
        act_darker.triggered.connect(lambda: self.textOpacityAdjustRequested.emit(0.15))
        act_lighter = menu.addAction("文字变淡（-15%）")
        act_lighter.setEnabled(self._settings.text_opacity > 0.21)
        act_lighter.triggered.connect(lambda: self.textOpacityAdjustRequested.emit(-0.15))
        menu.addSeparator()

        for mode in (ReaderMode.PINNED, ReaderMode.HOVER, ReaderMode.PAUSED):
            act = menu.addAction(mode.label_zh)
            act.setCheckable(True)
            act.setChecked(self._mode == mode)
            act.triggered.connect(lambda _c=False, m=mode: self.modeSelected.emit(m))

        if self._book is not None and self._book.has_chapters:
            menu.addSeparator()
            act_prev = menu.addAction("上一章")
            act_prev.setEnabled(self._current_chapter_index > 0)
            act_prev.triggered.connect(self.go_prev_chapter)
            act_next = menu.addAction("下一章")
            act_next.setEnabled(self._current_chapter_index < len(self._book.chapters) - 1)
            act_next.triggered.connect(self.go_next_chapter)
            act_ch = menu.addAction("章节目录")
            act_ch.triggered.connect(self.toggle_chapter_drawer)

        menu.addSeparator()
        menu.addAction("导入本地 TXT 小说...").triggered.connect(self.importRequested.emit)
        menu.addAction("阅读设置...").triggered.connect(self.settingsRequested.emit)

        self.interactionStarted.emit("context_menu")
        self.contextMenuOpening.emit()
        try:
            menu.exec(global_pos)
        finally:
            self.interactionEnded.emit("context_menu")

    def eventFilter(self, watched, event: QEvent) -> bool:
        if watched is not None and watched in (
            getattr(self, "_top_bar", None),
            getattr(self, "_title_label", None),
        ):
            if isinstance(event, QMouseEvent) and self._handle_pointer_event(event, allow_drag=True):
                return True

        text_view = getattr(self, "text_view", None)
        if text_view is not None and watched is text_view.viewport() and isinstance(event, QMouseEvent):
            etype = event.type()
            global_pos = event.globalPosition().toPoint()
            local_pos = self.mapFromGlobal(global_pos)
            if etype == QEvent.Type.MouseButtonPress and event.button() == Qt.MouseButton.RightButton:
                self._show_context_menu(global_pos)
                return True
            if self._settings.transparent_mode:
                # In text-only transparent mode, drag via top 20px strip or Alt/Option+drag anywhere
                allow_drag = (
                    local_pos.y() <= 20
                    or bool(event.modifiers() & Qt.KeyboardModifier.AltModifier)
                )
                if self._handle_pointer_event(event, allow_drag=allow_drag):
                    return True
        return super().eventFilter(watched, event)

    def mousePressEvent(self, event: QMouseEvent) -> None:
        if self._handle_pointer_event(event, allow_drag=False):
            event.accept()
            return
        super().mousePressEvent(event)

    def mouseMoveEvent(self, event: QMouseEvent) -> None:
        if self._handle_pointer_event(event, allow_drag=False):
            event.accept()
            return
        super().mouseMoveEvent(event)

    def mouseReleaseEvent(self, event: QMouseEvent) -> None:
        if self._handle_pointer_event(event, allow_drag=False):
            event.accept()
            return
        super().mouseReleaseEvent(event)

    def _start_drag(self, global_pos: QPoint) -> None:
        self._dragging = True
        self._drag_offset = global_pos - self.frameGeometry().topLeft()
        self.interactionStarted.emit("drag")

    def _perform_drag(self, global_pos: QPoint) -> None:
        new_top_left = global_pos - self._drag_offset
        self.move(new_top_left)
        self.geometryUpdated.emit(self.current_window_rect())

    def _start_resize(self, edges: Qt.Edge, global_pos: QPoint) -> None:
        self._resizing = True
        self._resize_edges = edges
        self._resize_origin_pos = global_pos
        self._resize_origin_geom = self.geometry()
        self.interactionStarted.emit("resize")

    def _perform_resize(self, global_pos: QPoint) -> None:
        delta = global_pos - self._resize_origin_pos
        geom = QRect(self._resize_origin_geom)

        if self._resize_edges & Qt.Edge.LeftEdge:
            new_left = min(geom.right() - MIN_WIDTH + 1, geom.left() + delta.x())
            geom.setLeft(new_left)
        if self._resize_edges & Qt.Edge.RightEdge:
            new_width = max(MIN_WIDTH, geom.width() + delta.x())
            geom.setWidth(new_width)
        if self._resize_edges & Qt.Edge.TopEdge:
            new_top = min(geom.bottom() - MIN_HEIGHT + 1, geom.top() + delta.y())
            geom.setTop(new_top)
        if self._resize_edges & Qt.Edge.BottomEdge:
            new_height = max(MIN_HEIGHT, geom.height() + delta.y())
            geom.setHeight(new_height)

        self.setGeometry(geom)
        self.geometryUpdated.emit(self.current_window_rect())

    def _finish_drag_or_resize(self) -> None:
        was_drag = self._dragging
        was_resize = self._resizing
        self._dragging = False
        self._resizing = False
        self.unsetCursor()
        self.geometryUpdated.emit(self.current_window_rect())
        if was_drag:
            self.interactionEnded.emit("drag")
        if was_resize:
            self.interactionEnded.emit("resize")

    # --- Drag-and-Drop TXT Support ---

    def dragEnterEvent(self, event: QDragEnterEvent) -> None:
        if event.mimeData().hasUrls():
            for url in event.mimeData().urls():
                if url.isLocalFile() and url.toLocalFile().lower().endswith(".txt"):
                    event.acceptProposedAction()
                    return
        event.ignore()

    def dropEvent(self, event: QDropEvent) -> None:
        for url in event.mimeData().urls():
            if url.isLocalFile():
                path = url.toLocalFile()
                if Path(path).is_file():
                    self.fileDropped.emit(path)
                    event.acceptProposedAction()
                    return
