"""System tray / macOS menu bar icon and controls."""

from __future__ import annotations

import sys

from PySide6.QtCore import QRectF, Qt, Signal
from PySide6.QtGui import QAction, QActionGroup, QColor, QIcon, QPainter, QPen, QPixmap
from PySide6.QtWidgets import QMenu, QSystemTrayIcon

from novel_reader.models import BookProgress, ENCODING_OPTIONS, ReaderMode
from novel_reader.platform.base import HotkeyRegistrationResult


def create_tray_icon(mode: ReaderMode) -> QIcon:
    """Render a crisp vector book icon programmatically (zero external assets)."""
    size = 64
    pixmap = QPixmap(size, size)
    pixmap.fill(Qt.GlobalColor.transparent)

    painter = QPainter(pixmap)
    painter.setRenderHint(QPainter.RenderHint.Antialiasing, True)

    is_mac = sys.platform == "darwin"
    if is_mac:
        stroke = QColor(0, 0, 0, 235 if mode != ReaderMode.PAUSED else 120)
        fill = QColor(0, 0, 0, 30 if mode == ReaderMode.PINNED else 0)
    else:
        if mode == ReaderMode.PAUSED:
            stroke = QColor("#888888")
            fill = QColor("#E5E5E5")
        elif mode == ReaderMode.PINNED:
            stroke = QColor("#2C2A29")
            fill = QColor("#E8DEC5")
        else:
            stroke = QColor("#2C2A29")
            fill = QColor("#F7F3E9")

    pen = QPen(stroke, 4.5, Qt.PenStyle.SolidLine, Qt.PenCapStyle.RoundCap, Qt.PenJoinStyle.RoundJoin)
    painter.setPen(pen)
    painter.setBrush(fill)

    # Open book outline
    left_page = QRectF(8, 13, 24, 38)
    right_page = QRectF(32, 13, 24, 38)
    painter.drawRoundedRect(left_page, 4, 4)
    painter.drawRoundedRect(right_page, 4, 4)

    # Subtle text lines inside pages
    line_pen = QPen(stroke, 3.2, Qt.PenStyle.SolidLine, Qt.PenCapStyle.RoundCap)
    painter.setPen(line_pen)
    for y in (24, 33, 42):
        painter.drawLine(14, y, 26, y)
        painter.drawLine(38, y, 50, y)

    # Paused diagonal slash or pinned dot indicator
    if mode == ReaderMode.PAUSED:
        slash_pen = QPen(stroke, 5.0, Qt.PenStyle.SolidLine, Qt.PenCapStyle.RoundCap)
        painter.setPen(slash_pen)
        painter.drawLine(10, 54, 54, 10)
    elif mode == ReaderMode.PINNED:
        painter.setBrush(stroke)
        painter.setPen(Qt.PenStyle.NoPen)
        painter.drawEllipse(QRectF(27, 4, 10, 10))

    painter.end()

    icon = QIcon(pixmap)
    if is_mac:
        icon.setIsMask(True)
    return icon


class ReaderTray(QSystemTrayIcon):
    """Persistent tray / menu bar controller that remains usable even when hidden."""

    modeSelected = Signal(object)  # ReaderMode
    transparentToggled = Signal(bool)
    importRequested = Signal()
    recentBookSelected = Signal(str)
    encodingSelected = Signal(str)
    peekRequested = Signal()
    resetPositionRequested = Signal()
    settingsRequested = Signal()
    quitRequested = Signal()
    menuAboutToShow = Signal()
    menuAboutToHide = Signal()

    def __init__(self, initial_mode: ReaderMode, parent=None) -> None:
        super().__init__(create_tray_icon(initial_mode), parent)
        self._mode = initial_mode
        self._hotkey_hints: dict[str, str] = {}

        self._menu = QMenu()
        self._menu.aboutToShow.connect(self.menuAboutToShow.emit)
        self._menu.aboutToHide.connect(self.menuAboutToHide.emit)

        self._status_action = QAction(f"Novel Reader · {initial_mode.label_zh}", self._menu)
        self._status_action.setEnabled(False)
        self._menu.addAction(self._status_action)
        self._menu.addSeparator()

        mode_group = QActionGroup(self._menu)
        mode_group.setExclusive(True)

        self._hover_action = QAction("悬浮模式（移入显示 / 移出隐藏）", self._menu, checkable=True)
        self._pinned_action = QAction("固定模式（持续显示）", self._menu, checkable=True)
        self._paused_action = QAction("暂停模式（持续隐藏）", self._menu, checkable=True)

        self._mode_actions = {
            ReaderMode.HOVER: self._hover_action,
            ReaderMode.PINNED: self._pinned_action,
            ReaderMode.PAUSED: self._paused_action,
        }
        for mode, action in self._mode_actions.items():
            mode_group.addAction(action)
            self._menu.addAction(action)
            action.triggered.connect(lambda _checked=False, m=mode: self.modeSelected.emit(m))

        self._menu.addSeparator()

        self._transparent_action = QAction("背景透明模式（仅显示文字）", self._menu, checkable=True)
        self._transparent_action.triggered.connect(
            lambda _checked=False: self.transparentToggled.emit(
                bool(self._transparent_action.isChecked())
            )
        )
        self._menu.addAction(self._transparent_action)

        self._menu.addSeparator()

        self._import_action = QAction("导入本地 TXT 小说...", self._menu)
        self._import_action.triggered.connect(self.importRequested.emit)
        self._menu.addAction(self._import_action)

        self._recent_menu = QMenu("最近阅读", self._menu)
        self._menu.addMenu(self._recent_menu)

        self._encoding_menu = QMenu("文本编码", self._menu)
        enc_group = QActionGroup(self._encoding_menu)
        enc_group.setExclusive(True)
        self._encoding_actions: dict[str, QAction] = {}
        for code, label in ENCODING_OPTIONS:
            act = QAction(label, self._encoding_menu, checkable=True)
            act.setChecked(code == "auto")
            act.triggered.connect(lambda _checked=False, c=code: self.encodingSelected.emit(c))
            enc_group.addAction(act)
            self._encoding_menu.addAction(act)
            self._encoding_actions[code] = act
        self._menu.addMenu(self._encoding_menu)

        self._menu.addSeparator()

        self._peek_action = QAction("预览窗口位置（2秒）", self._menu)
        self._peek_action.triggered.connect(self.peekRequested.emit)
        self._menu.addAction(self._peek_action)

        self._reset_pos_action = QAction("重置窗口到默认位置", self._menu)
        self._reset_pos_action.triggered.connect(self.resetPositionRequested.emit)
        self._menu.addAction(self._reset_pos_action)

        self._settings_action = QAction("阅读设置...", self._menu)
        self._settings_action.triggered.connect(self.settingsRequested.emit)
        self._menu.addAction(self._settings_action)

        self._menu.addSeparator()

        self._quit_action = QAction("退出 Novel Reader", self._menu)
        self._quit_action.triggered.connect(self.quitRequested.emit)
        self._menu.addAction(self._quit_action)

        self.setContextMenu(self._menu)
        self.activated.connect(self._on_activated)
        self.update_mode(initial_mode)

    def set_hotkey_results(self, results: list[HotkeyRegistrationResult]) -> None:
        self._hotkey_hints.clear()
        for res in results:
            if res.registered:
                self._hotkey_hints[res.action] = res.shortcut_label
        pin_hint = f" [{self._hotkey_hints['toggle_pin']}]" if "toggle_pin" in self._hotkey_hints else ""
        pause_hint = f" [{self._hotkey_hints['toggle_pause']}]" if "toggle_pause" in self._hotkey_hints else ""
        cycle_hint = f" [{self._hotkey_hints['cycle_mode']}]" if "cycle_mode" in self._hotkey_hints else ""
        trans_hint = (
            f" [{self._hotkey_hints['toggle_transparent']}]"
            if "toggle_transparent" in self._hotkey_hints
            else ""
        )

        self._hover_action.setText(f"悬浮模式（移入显示 / 移出隐藏）{cycle_hint}")
        self._pinned_action.setText(f"固定模式（持续显示）{pin_hint}")
        self._paused_action.setText(f"暂停模式（持续隐藏）{pause_hint}")
        self._transparent_action.setText(f"背景透明模式（仅显示文字）{trans_hint}")
        self.update_mode(self._mode)

    def update_mode(self, mode: ReaderMode) -> None:
        self._mode = mode
        self.setIcon(create_tray_icon(mode))
        self._status_action.setText(f"当前状态：{mode.label_zh}")
        for m, act in self._mode_actions.items():
            act.setChecked(m == mode)
        tooltip = f"Novel Reader — {mode.label_zh}"
        if "toggle_pause" in self._hotkey_hints:
            tooltip += f"\n暂停/恢复：{self._hotkey_hints['toggle_pause']}"
        self.setToolTip(tooltip)

    def update_transparent_mode(self, enabled: bool) -> None:
        self._transparent_action.setChecked(bool(enabled))

    def update_recent_books(self, books: dict[str, BookProgress], current_path: str = "") -> None:
        self._recent_menu.clear()
        sorted_books = sorted(
            books.values(),
            key=lambda b: b.last_opened,
            reverse=True,
        )[:10]
        if not sorted_books:
            empty = QAction("暂无阅读记录", self._recent_menu)
            empty.setEnabled(False)
            self._recent_menu.addAction(empty)
            return

        for bp in sorted_books:
            pct = bp.progress_ratio * 100.0
            prefix = "✓ " if bp.file_path == current_path else ""
            label = f"{prefix}{bp.title} ({pct:.1f}%)"
            act = QAction(label, self._recent_menu)
            act.triggered.connect(
                lambda _checked=False, p=bp.file_path: self.recentBookSelected.emit(p)
            )
            self._recent_menu.addAction(act)

    def update_encoding(self, encoding_override: str, detected: str = "") -> None:
        target = encoding_override if encoding_override in self._encoding_actions else "auto"
        for code, act in self._encoding_actions.items():
            act.setChecked(code == target)
        auto_act = self._encoding_actions.get("auto")
        if auto_act is not None:
            auto_act.setText(f"自动识别（当前：{detected}）" if detected else "自动识别")

    def _on_activated(self, reason: QSystemTrayIcon.ActivationReason) -> None:
        if sys.platform != "darwin" and reason == QSystemTrayIcon.ActivationReason.Trigger:
            # Left click on Windows tray icon peeks window or wakes from paused
            self.peekRequested.emit()
