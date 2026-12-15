"""Core data models for Novel Reader v0.1."""

from __future__ import annotations

from bisect import bisect_right
from dataclasses import dataclass, field
from enum import Enum
import sys


class ReaderMode(str, Enum):
    """Operating mode of the floating novel reader."""

    HOVER = "hover"
    PINNED = "pinned"
    PAUSED = "paused"

    @property
    def label_zh(self) -> str:
        return {
            ReaderMode.HOVER: "悬浮模式",
            ReaderMode.PINNED: "固定模式",
            ReaderMode.PAUSED: "暂停模式",
        }[self]

    @property
    def short_label_zh(self) -> str:
        return {
            ReaderMode.HOVER: "悬浮",
            ReaderMode.PINNED: "固定",
            ReaderMode.PAUSED: "暂停",
        }[self]


@dataclass(frozen=True)
class WindowRect:
    """Platform-independent integer rectangle in logical screen coordinates."""

    x: int
    y: int
    width: int
    height: int

    @property
    def right(self) -> int:
        return self.x + self.width

    @property
    def bottom(self) -> int:
        return self.y + self.height

    @property
    def area(self) -> int:
        return max(0, self.width) * max(0, self.height)

    def contains_point(self, px: int, py: int) -> bool:
        return self.x <= px < self.right and self.y <= py < self.bottom

    def intersection_area(self, other: WindowRect) -> int:
        ix1 = max(self.x, other.x)
        iy1 = max(self.y, other.y)
        ix2 = min(self.right, other.right)
        iy2 = min(self.bottom, other.bottom)
        if ix2 <= ix1 or iy2 <= iy1:
            return 0
        return (ix2 - ix1) * (iy2 - iy1)

    def to_dict(self) -> dict[str, int]:
        return {
            "x": int(self.x),
            "y": int(self.y),
            "width": int(self.width),
            "height": int(self.height),
        }

    @classmethod
    def from_dict(cls, data: dict) -> WindowRect | None:
        try:
            x = int(data["x"])
            y = int(data["y"])
            width = int(data["width"])
            height = int(data["height"])
        except (KeyError, TypeError, ValueError):
            return None
        if width <= 0 or height <= 0:
            return None
        return cls(x=x, y=y, width=width, height=height)


@dataclass
class BookProgress:
    """Persisted reading state for a single TXT novel."""

    file_path: str
    title: str
    char_offset: int = 0
    total_chars: int = 0
    chapter_index: int = 0
    encoding: str = "utf-8"
    encoding_override: str = "auto"
    last_opened: float = 0.0

    @property
    def progress_ratio(self) -> float:
        if self.total_chars <= 0:
            return 0.0
        return max(0.0, min(1.0, self.char_offset / self.total_chars))

    def to_dict(self) -> dict:
        return {
            "file_path": self.file_path,
            "title": self.title,
            "char_offset": int(max(0, self.char_offset)),
            "total_chars": int(max(0, self.total_chars)),
            "chapter_index": int(max(0, self.chapter_index)),
            "encoding": self.encoding,
            "encoding_override": self.encoding_override or "auto",
            "last_opened": float(self.last_opened),
        }

    @classmethod
    def from_dict(cls, data: dict) -> BookProgress | None:
        file_path = str(data.get("file_path", "")).strip()
        if not file_path:
            return None
        return cls(
            file_path=file_path,
            title=str(data.get("title", "")).strip() or "未命名小说",
            char_offset=max(0, int(data.get("char_offset", 0) or 0)),
            total_chars=max(0, int(data.get("total_chars", 0) or 0)),
            chapter_index=max(0, int(data.get("chapter_index", 0) or 0)),
            encoding=str(data.get("encoding", "utf-8") or "utf-8"),
            encoding_override=str(data.get("encoding_override", "auto") or "auto"),
            last_opened=float(data.get("last_opened", 0.0) or 0.0),
        )


def default_font_family() -> str:
    if sys.platform == "darwin":
        return "PingFang SC"
    if sys.platform == "win32":
        return "Microsoft YaHei UI"
    return "Noto Sans CJK SC"


@dataclass
class AppSettings:
    """Persisted application preferences and reading library state."""

    mode: ReaderMode = ReaderMode.PINNED
    transparent_mode: bool = False
    font_family: str = field(default_factory=default_font_family)
    font_size: int = 15
    font_bold: bool = False
    line_spacing: float = 1.65
    bg_color: str = "#F7F3E9"
    text_color: str = "#2C2A29"
    text_opacity: float = 1.0
    opacity: float = 0.96
    poll_interval_ms: int = 30
    window_rect: WindowRect | None = None
    last_book_path: str = ""
    books: dict[str, BookProgress] = field(default_factory=dict)

    def clamped(self) -> AppSettings:
        """Return a copy with numeric preferences bounded to safe ranges."""
        self.font_size = max(10, min(36, int(self.font_size)))
        self.line_spacing = max(1.1, min(3.0, round(float(self.line_spacing), 2)))
        self.text_opacity = max(0.20, min(1.0, round(float(self.text_opacity), 2)))
        self.opacity = max(0.35, min(1.0, round(float(self.opacity), 2)))
        self.poll_interval_ms = max(15, min(100, int(self.poll_interval_ms)))
        if not self.font_family:
            self.font_family = default_font_family()
        return self


@dataclass(frozen=True)
class Chapter:
    """A detected chapter span inside a loaded book."""

    index: int
    title: str
    start_offset: int
    end_offset: int


@dataclass
class BookDocument:
    """In-memory representation of a loaded TXT novel."""

    file_path: str
    title: str
    encoding: str
    text: str
    chapters: list[Chapter]
    _chapter_starts: list[int] = field(init=False, repr=False)

    def __post_init__(self) -> None:
        self._chapter_starts = [ch.start_offset for ch in self.chapters]

    @property
    def total_chars(self) -> int:
        return len(self.text)

    @property
    def has_chapters(self) -> bool:
        return len(self.chapters) > 0

    def chapter_index_for_offset(self, offset: int) -> int:
        if not self._chapter_starts:
            return -1
        idx = bisect_right(self._chapter_starts, max(0, offset)) - 1
        return max(0, min(idx, len(self.chapters) - 1))

    def chapter_for_offset(self, offset: int) -> Chapter | None:
        idx = self.chapter_index_for_offset(offset)
        if idx < 0:
            return None
        return self.chapters[idx]


THEME_PRESETS: list[tuple[str, str, str]] = [
    ("米白护眼（默认）", "#F7F3E9", "#2C2A29"),
    ("羊皮暖黄", "#F3E9D2", "#3B3124"),
    ("青瓷浅绿", "#E6F0E6", "#233326"),
    ("纯净素白", "#FAFAFA", "#222222"),
    ("暗夜深灰", "#1E1F22", "#D4D4D4"),
]

TEXT_COLOR_PRESETS: list[tuple[str, str]] = [
    ("浓黑", "#000000"),
    ("深墨", "#2C2A29"),
    ("中灰", "#666666"),
    ("浅灰", "#BDBDBD"),
    ("纯白", "#FFFFFF"),
]

ENCODING_OPTIONS: list[tuple[str, str]] = [
    ("auto", "自动识别"),
    ("utf-8", "UTF-8"),
    ("utf-8-sig", "UTF-8 (BOM)"),
    ("gb18030", "GB18030 / GBK"),
    ("big5", "Big5（繁体）"),
    ("utf-16", "UTF-16"),
]
