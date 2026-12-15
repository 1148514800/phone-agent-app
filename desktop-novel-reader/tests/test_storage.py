"""Unit tests for atomic JSON state persistence."""

from __future__ import annotations

from pathlib import Path

from novel_reader.models import AppSettings, BookProgress, ReaderMode, WindowRect
from novel_reader.storage import StateStore


def test_save_and_reload_full_state(tmp_path: Path) -> None:
    store = StateStore(config_dir=tmp_path)
    settings = AppSettings(
        mode=ReaderMode.PINNED,
        transparent_mode=True,
        font_family="PingFang SC",
        font_size=18,
        font_bold=True,
        line_spacing=1.8,
        bg_color="#1E1F22",
        text_color="#D4D4D4",
        text_opacity=0.65,
        opacity=0.88,
        poll_interval_ms=25,
        window_rect=WindowRect(-800, 120, 520, 410),
        last_book_path="/books/demo.txt",
        books={
            "/books/demo.txt": BookProgress(
                file_path="/books/demo.txt",
                title="demo",
                char_offset=12345,
                total_chars=50000,
                chapter_index=7,
                encoding="gb18030",
                last_opened=1700000000.5,
            )
        },
    )
    store.save(settings)

    reloaded = store.load()
    assert reloaded.mode == ReaderMode.PINNED
    assert reloaded.transparent_mode is True
    assert reloaded.font_size == 18
    assert reloaded.font_bold is True
    assert reloaded.line_spacing == 1.8
    assert reloaded.bg_color == "#1E1F22"
    assert reloaded.text_opacity == 0.65
    assert reloaded.opacity == 0.88
    assert reloaded.poll_interval_ms == 25
    assert reloaded.window_rect == WindowRect(-800, 120, 520, 410)
    assert reloaded.last_book_path == "/books/demo.txt"
    bp = reloaded.books["/books/demo.txt"]
    assert bp.char_offset == 12345
    assert bp.chapter_index == 7
    assert bp.encoding == "gb18030"


def test_corrupted_state_falls_back_gracefully(tmp_path: Path) -> None:
    store = StateStore(config_dir=tmp_path)
    store.state_path.write_text("{corrupt json!!!", encoding="utf-8")

    loaded = store.load()
    assert loaded.mode == ReaderMode.PINNED
    assert loaded.transparent_mode is False
    assert loaded.bg_color == "#F7F3E9"
    assert loaded.text_color == "#2C2A29"
    assert loaded.window_rect is None


def test_clamping_out_of_range_values(tmp_path: Path) -> None:
    store = StateStore(config_dir=tmp_path)
    settings = AppSettings(font_size=999, line_spacing=0.1, opacity=0.05, poll_interval_ms=2)
    store.save(settings)

    reloaded = store.load()
    assert reloaded.font_size == 36
    assert reloaded.line_spacing == 1.1
    assert reloaded.opacity == 0.35
    assert reloaded.poll_interval_ms == 15
