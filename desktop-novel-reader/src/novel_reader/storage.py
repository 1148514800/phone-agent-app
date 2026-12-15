"""Persistent JSON state storage with atomic writes."""

from __future__ import annotations

import json
import logging
import os
from pathlib import Path
import sys
import tempfile

from novel_reader.models import AppSettings, BookProgress, ReaderMode, WindowRect

logger = logging.getLogger(__name__)

STATE_FILENAME = "state.json"


def default_config_dir() -> Path:
    """Resolve platform-appropriate user config directory."""
    env_override = os.environ.get("NOVEL_READER_CONFIG_DIR", "").strip()
    if env_override:
        return Path(env_override).expanduser()

    if sys.platform == "darwin":
        return Path.home() / "Library" / "Application Support" / "NovelReader"
    if sys.platform == "win32":
        appdata = os.environ.get("APPDATA", "").strip()
        if appdata:
            return Path(appdata) / "NovelReader"
        return Path.home() / "AppData" / "Roaming" / "NovelReader"
    xdg = os.environ.get("XDG_CONFIG_HOME", "").strip()
    if xdg:
        return Path(xdg) / "novel-reader"
    return Path.home() / ".config" / "novel-reader"


class StateStore:
    """Loads and atomically saves AppSettings and per-book reading progress."""

    def __init__(self, config_dir: Path | None = None) -> None:
        self.config_dir = Path(config_dir) if config_dir is not None else default_config_dir()
        self.state_path = self.config_dir / STATE_FILENAME

    def load(self) -> AppSettings:
        if not self.state_path.exists():
            return AppSettings().clamped()
        try:
            raw = json.loads(self.state_path.read_text(encoding="utf-8"))
            if not isinstance(raw, dict):
                raise ValueError("State JSON root must be an object")
        except Exception as exc:
            logger.warning("Failed to load state from %s: %s", self.state_path, exc)
            return AppSettings().clamped()

        mode_raw = str(raw.get("mode", ReaderMode.PINNED.value))
        try:
            mode = ReaderMode(mode_raw)
        except ValueError:
            mode = ReaderMode.PINNED

        rect = None
        if isinstance(raw.get("window_rect"), dict):
            rect = WindowRect.from_dict(raw["window_rect"])

        books: dict[str, BookProgress] = {}
        raw_books = raw.get("books", {})
        if isinstance(raw_books, dict):
            for key, item in raw_books.items():
                if not isinstance(item, dict):
                    continue
                item_copy = dict(item)
                item_copy.setdefault("file_path", key)
                bp = BookProgress.from_dict(item_copy)
                if bp is not None:
                    books[bp.file_path] = bp

        settings = AppSettings(
            mode=mode,
            transparent_mode=bool(raw.get("transparent_mode", False)),
            font_family=str(raw.get("font_family", "") or ""),
            font_size=int(raw.get("font_size", 15) or 15),
            font_bold=bool(raw.get("font_bold", False)),
            line_spacing=float(raw.get("line_spacing", 1.65) or 1.65),
            bg_color=str(raw.get("bg_color", "#F7F3E9") or "#F7F3E9"),
            text_color=str(raw.get("text_color", "#2C2A29") or "#2C2A29"),
            text_opacity=float(raw.get("text_opacity", 1.0) or 1.0),
            opacity=float(raw.get("opacity", 0.96) or 0.96),
            poll_interval_ms=int(raw.get("poll_interval_ms", 30) or 30),
            window_rect=rect,
            last_book_path=str(raw.get("last_book_path", "") or ""),
            books=books,
        )
        return settings.clamped()

    def save(self, settings: AppSettings) -> None:
        settings.clamped()
        self.config_dir.mkdir(parents=True, exist_ok=True)
        payload = {
            "version": 1,
            "mode": settings.mode.value,
            "transparent_mode": bool(settings.transparent_mode),
            "font_family": settings.font_family,
            "font_size": settings.font_size,
            "font_bold": bool(settings.font_bold),
            "line_spacing": settings.line_spacing,
            "bg_color": settings.bg_color,
            "text_color": settings.text_color,
            "text_opacity": settings.text_opacity,
            "opacity": settings.opacity,
            "poll_interval_ms": settings.poll_interval_ms,
            "window_rect": settings.window_rect.to_dict() if settings.window_rect else None,
            "last_book_path": settings.last_book_path,
            "books": {path: bp.to_dict() for path, bp in settings.books.items()},
        }
        serialized = json.dumps(payload, ensure_ascii=False, indent=2)

        fd, tmp_path = tempfile.mkstemp(
            prefix=".state_", suffix=".tmp", dir=str(self.config_dir)
        )
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                handle.write(serialized)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(tmp_path, self.state_path)
        except Exception:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass
            raise
