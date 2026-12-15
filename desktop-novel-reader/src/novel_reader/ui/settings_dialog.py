"""Minimal Chinese settings dialog with live preview."""

from __future__ import annotations

from copy import deepcopy

from PySide6.QtCore import Qt, Signal
from PySide6.QtGui import QColor, QFont
from PySide6.QtWidgets import (
    QCheckBox,
    QColorDialog,
    QComboBox,
    QDialog,
    QDoubleSpinBox,
    QFontComboBox,
    QFormLayout,
    QGroupBox,
    QHBoxLayout,
    QLabel,
    QPushButton,
    QSlider,
    QSpinBox,
    QVBoxLayout,
)

from novel_reader.models import (
    AppSettings,
    ENCODING_OPTIONS,
    TEXT_COLOR_PRESETS,
    THEME_PRESETS,
    default_font_family,
)
from novel_reader.platform.base import HotkeyRegistrationResult


class SettingsDialog(QDialog):
    """Settings dialog for typography, colors, opacity, encoding, and hotkey status."""

    settingsChanged = Signal(object)  # AppSettings
    encodingChanged = Signal(str)  # encoding_override ("auto", "utf-8", "gb18030", ...)

    def __init__(
        self,
        settings: AppSettings,
        hotkey_results: list[HotkeyRegistrationResult],
        current_encoding_override: str = "auto",
        detected_encoding: str = "",
        parent=None,
    ) -> None:
        super().__init__(parent)
        self.setWindowTitle("阅读设置 — Novel Reader")
        self.setWindowFlags(
            self.windowFlags() | Qt.WindowType.WindowStaysOnTopHint
        )
        self.setMinimumWidth(380)

        self._settings = deepcopy(settings)
        self._hotkey_results = hotkey_results
        self._encoding_override = current_encoding_override or "auto"
        self._detected_encoding = detected_encoding
        self._updating_ui = False

        self._build_ui()
        self._sync_ui_from_settings()

    def _build_ui(self) -> None:
        root = QVBoxLayout(self)
        root.setSpacing(12)
        root.setContentsMargins(16, 16, 16, 16)

        # Typography & Layout
        typo_group = QGroupBox("排版与显示")
        form = QFormLayout(typo_group)
        form.setSpacing(8)

        self._font_combo = QFontComboBox()
        self._font_combo.currentFontChanged.connect(self._on_font_changed)
        form.addRow("字体：", self._font_combo)

        self._size_spin = QSpinBox()
        self._size_spin.setRange(10, 36)
        self._size_spin.setSuffix(" pt")
        self._size_spin.valueChanged.connect(self._on_size_changed)
        size_row = QHBoxLayout()
        size_row.addWidget(self._size_spin)
        self._bold_check = QCheckBox("加粗（透明模式下更清晰）")
        self._bold_check.toggled.connect(self._on_bold_toggled)
        size_row.addWidget(self._bold_check)
        form.addRow("字号：", size_row)

        self._spacing_spin = QDoubleSpinBox()
        self._spacing_spin.setRange(1.10, 2.80)
        self._spacing_spin.setSingleStep(0.05)
        self._spacing_spin.setDecimals(2)
        self._spacing_spin.setSuffix(" 倍")
        self._spacing_spin.valueChanged.connect(self._on_spacing_changed)
        form.addRow("行间距：", self._spacing_spin)

        self._theme_combo = QComboBox()
        for label, bg, fg in THEME_PRESETS:
            self._theme_combo.addItem(label, (bg, fg))
        self._theme_combo.addItem("自定义配色", None)
        self._theme_combo.currentIndexChanged.connect(self._on_theme_changed)
        form.addRow("配色主题：", self._theme_combo)

        color_row = QHBoxLayout()
        self._bg_btn = QPushButton("背景色")
        self._bg_btn.clicked.connect(self._pick_bg_color)
        self._fg_btn = QPushButton("文字色")
        self._fg_btn.clicked.connect(self._pick_fg_color)
        color_row.addWidget(self._bg_btn)
        color_row.addWidget(self._fg_btn)
        form.addRow("自定义颜色：", color_row)

        text_preset_row = QHBoxLayout()
        text_preset_row.setSpacing(4)
        for label, hex_color in TEXT_COLOR_PRESETS:
            btn = QPushButton(label)
            btn.setFixedHeight(22)
            btn.clicked.connect(lambda _c=False, hc=hex_color: self._apply_text_color_preset(hc))
            text_preset_row.addWidget(btn)
        form.addRow("文字快选：", text_preset_row)

        text_opacity_row = QHBoxLayout()
        self._text_opacity_slider = QSlider(Qt.Orientation.Horizontal)
        self._text_opacity_slider.setRange(20, 100)
        self._text_opacity_slider.valueChanged.connect(self._on_text_opacity_changed)
        self._text_opacity_label = QLabel("100%")
        self._text_opacity_label.setMinimumWidth(40)
        text_opacity_row.addWidget(self._text_opacity_slider)
        text_opacity_row.addWidget(self._text_opacity_label)
        form.addRow("文字深浅：", text_opacity_row)

        opacity_row = QHBoxLayout()
        self._opacity_slider = QSlider(Qt.Orientation.Horizontal)
        self._opacity_slider.setRange(35, 100)
        self._opacity_slider.valueChanged.connect(self._on_opacity_changed)
        self._opacity_label = QLabel("96%")
        self._opacity_label.setMinimumWidth(40)
        opacity_row.addWidget(self._opacity_slider)
        opacity_row.addWidget(self._opacity_label)
        form.addRow("窗口透明度：", opacity_row)

        self._transparent_check = QCheckBox("仅显示小说文字（隐藏背景、边框与工具栏）")
        self._transparent_check.toggled.connect(self._on_transparent_toggled)
        form.addRow("背景透明模式：", self._transparent_check)

        self._poll_spin = QSpinBox()
        self._poll_spin.setRange(15, 100)
        self._poll_spin.setSingleStep(5)
        self._poll_spin.setSuffix(" ms")
        self._poll_spin.valueChanged.connect(self._on_poll_changed)
        form.addRow("悬浮检测间隔：", self._poll_spin)

        self._encoding_combo = QComboBox()
        for code, label in ENCODING_OPTIONS:
            display = (
                f"{label}（当前：{self._detected_encoding}）"
                if code == "auto" and self._detected_encoding
                else label
            )
            self._encoding_combo.addItem(display, code)
        self._encoding_combo.currentIndexChanged.connect(self._on_encoding_changed)
        form.addRow("文本编码：", self._encoding_combo)

        root.addWidget(typo_group)

        # Hotkey status overview
        hk_group = QGroupBox("全局快捷键状态")
        hk_layout = QVBoxLayout(hk_group)
        hk_layout.setSpacing(4)
        action_names = {
            "toggle_pause": "暂停 / 恢复阅读",
            "toggle_pin": "固定 / 悬浮切换",
            "cycle_mode": "循环切换模式",
            "toggle_transparent": "开启 / 退出背景透明模式",
        }
        for res in self._hotkey_results:
            name = action_names.get(res.action, res.action)
            if res.registered:
                text = f"• {name}：{res.shortcut_label}（已启用）"
            else:
                reason = res.error or "注册失败"
                text = f"• {name}：{res.shortcut_label}（不可用：{reason}，请使用托盘菜单）"
            lbl = QLabel(text)
            lbl.setWordWrap(True)
            hk_layout.addWidget(lbl)
        root.addWidget(hk_group)

        # Action buttons
        btn_row = QHBoxLayout()
        reset_btn = QPushButton("恢复默认样式")
        reset_btn.clicked.connect(self._reset_defaults)
        close_btn = QPushButton("完成")
        close_btn.setDefault(True)
        close_btn.clicked.connect(self.accept)
        btn_row.addWidget(reset_btn)
        btn_row.addStretch(1)
        btn_row.addWidget(close_btn)
        root.addLayout(btn_row)

    def _sync_ui_from_settings(self) -> None:
        self._updating_ui = True
        try:
            self._font_combo.setCurrentFont(QFont(self._settings.font_family))
            self._size_spin.setValue(self._settings.font_size)
            self._bold_check.setChecked(bool(self._settings.font_bold))
            self._spacing_spin.setValue(self._settings.line_spacing)
            t_pct = int(round(self._settings.text_opacity * 100))
            self._text_opacity_slider.setValue(t_pct)
            self._text_opacity_label.setText(f"{t_pct}%")
            self._opacity_slider.setValue(int(round(self._settings.opacity * 100)))
            self._opacity_label.setText(f"{int(round(self._settings.opacity * 100))}%")
            self._transparent_check.setChecked(bool(self._settings.transparent_mode))
            self._poll_spin.setValue(self._settings.poll_interval_ms)
            enc_idx = self._encoding_combo.findData(self._encoding_override)
            self._encoding_combo.setCurrentIndex(enc_idx if enc_idx >= 0 else 0)

            matched_idx = self._theme_combo.count() - 1
            for i, (_label, bg, fg) in enumerate(THEME_PRESETS):
                if (
                    bg.lower() == self._settings.bg_color.lower()
                    and fg.lower() == self._settings.text_color.lower()
                ):
                    matched_idx = i
                    break
            self._theme_combo.setCurrentIndex(matched_idx)
            self._update_color_buttons()
        finally:
            self._updating_ui = False

    def _update_color_buttons(self) -> None:
        bg = QColor(self._settings.bg_color)
        fg = QColor(self._settings.text_color)
        bg_text = "#FFFFFF" if bg.lightness() < 128 else "#111111"
        fg_text = "#FFFFFF" if fg.lightness() < 128 else "#111111"
        self._bg_btn.setStyleSheet(
            f"background-color: {bg.name()}; color: {bg_text}; padding: 4px 10px; border-radius: 4px; border: 1px solid #999;"
        )
        self._bg_btn.setText(f"背景 {bg.name().upper()}")
        self._fg_btn.setStyleSheet(
            f"background-color: {fg.name()}; color: {fg_text}; padding: 4px 10px; border-radius: 4px; border: 1px solid #999;"
        )
        self._fg_btn.setText(f"文字 {fg.name().upper()}")

    def _emit_change(self) -> None:
        if not self._updating_ui:
            self.settingsChanged.emit(deepcopy(self._settings))

    def _on_font_changed(self, font: QFont) -> None:
        if self._updating_ui:
            return
        self._settings.font_family = font.family()
        self._emit_change()

    def _on_size_changed(self, value: int) -> None:
        if self._updating_ui:
            return
        self._settings.font_size = value
        self._emit_change()

    def _on_bold_toggled(self, checked: bool) -> None:
        if self._updating_ui:
            return
        self._settings.font_bold = bool(checked)
        self._emit_change()

    def _apply_text_color_preset(self, hex_color: str) -> None:
        self._settings.text_color = hex_color
        self._sync_ui_from_settings()
        self._emit_change()

    def _on_text_opacity_changed(self, value: int) -> None:
        self._text_opacity_label.setText(f"{value}%")
        if self._updating_ui:
            return
        self._settings.text_opacity = round(value / 100.0, 2)
        self._emit_change()

    def _on_spacing_changed(self, value: float) -> None:
        if self._updating_ui:
            return
        self._settings.line_spacing = round(value, 2)
        self._emit_change()

    def _on_theme_changed(self, index: int) -> None:
        if self._updating_ui:
            return
        data = self._theme_combo.itemData(index)
        if data is None:
            return
        bg, fg = data
        self._settings.bg_color = bg
        self._settings.text_color = fg
        self._update_color_buttons()
        self._emit_change()

    def _pick_bg_color(self) -> None:
        chosen = QColorDialog.getColor(QColor(self._settings.bg_color), self, "选择背景颜色")
        if chosen.isValid():
            self._settings.bg_color = chosen.name().upper()
            self._sync_ui_from_settings()
            self._emit_change()

    def _pick_fg_color(self) -> None:
        chosen = QColorDialog.getColor(QColor(self._settings.text_color), self, "选择文字颜色")
        if chosen.isValid():
            self._settings.text_color = chosen.name().upper()
            self._sync_ui_from_settings()
            self._emit_change()

    def _on_opacity_changed(self, value: int) -> None:
        self._opacity_label.setText(f"{value}%")
        if self._updating_ui:
            return
        self._settings.opacity = round(value / 100.0, 2)
        self._emit_change()

    def _on_transparent_toggled(self, checked: bool) -> None:
        if self._updating_ui:
            return
        self._settings.transparent_mode = bool(checked)
        self._emit_change()

    def _on_poll_changed(self, value: int) -> None:
        if self._updating_ui:
            return
        self._settings.poll_interval_ms = value
        self._emit_change()

    def _on_encoding_changed(self, index: int) -> None:
        if self._updating_ui:
            return
        code = self._encoding_combo.itemData(index)
        if code:
            self._encoding_override = str(code)
            self.encodingChanged.emit(self._encoding_override)

    def _reset_defaults(self) -> None:
        self._settings.font_family = default_font_family()
        self._settings.font_size = 15
        self._settings.font_bold = False
        self._settings.line_spacing = 1.65
        self._settings.bg_color = "#F7F3E9"
        self._settings.text_color = "#2C2A29"
        self._settings.text_opacity = 1.0
        self._settings.opacity = 0.96
        self._settings.transparent_mode = False
        self._settings.poll_interval_ms = 30
        self._sync_ui_from_settings()
        self._emit_change()
