"""Unit tests for multi-monitor, negative coordinates, DPI, and disconnected display recovery."""

from __future__ import annotations

from novel_reader.models import WindowRect
from novel_reader.screen_utils import (
    DEFAULT_HEIGHT,
    DEFAULT_MARGIN,
    DEFAULT_WIDTH,
    default_window_rect,
    ensure_rect_on_screens,
)


def test_default_placement_bottom_right() -> None:
    primary = WindowRect(0, 25, 1440, 875)
    rect = default_window_rect(primary)
    assert rect.width == DEFAULT_WIDTH
    assert rect.height == DEFAULT_HEIGHT
    assert rect.right == primary.right - DEFAULT_MARGIN
    assert rect.bottom == primary.bottom - DEFAULT_MARGIN


def test_negative_coordinate_left_and_top_monitors_preserved() -> None:
    primary = WindowRect(0, 0, 1440, 900)
    left_monitor = WindowRect(-1920, 0, 1920, 1080)
    top_monitor = WindowRect(0, -1080, 1920, 1080)
    screens = [left_monitor, primary, top_monitor]

    saved_left = WindowRect(-600, 400, 480, 360)
    restored_left = ensure_rect_on_screens(saved_left, screens, primary)
    assert restored_left == saved_left

    saved_top = WindowRect(200, -500, 500, 380)
    restored_top = ensure_rect_on_screens(saved_top, screens, primary)
    assert restored_top == saved_top


def test_unplugged_external_monitor_recovers_to_primary() -> None:
    primary = WindowRect(0, 25, 1512, 920)
    # Previously placed on a 4K external display to the right that was disconnected
    saved_on_external = WindowRect(2400, 300, 520, 400)
    recovered = ensure_rect_on_screens(saved_on_external, [primary], primary)

    assert recovered.width == 520
    assert recovered.height == 400
    assert primary.intersection_area(recovered) == recovered.area
    assert recovered.right == primary.right - DEFAULT_MARGIN
    assert recovered.bottom == primary.bottom - DEFAULT_MARGIN


def test_partially_offscreen_window_clamped_onto_screen() -> None:
    primary = WindowRect(0, 0, 1280, 720)
    partially_off = WindowRect(1100, 600, 480, 360)
    clamped = ensure_rect_on_screens(partially_off, [primary], primary)

    assert clamped.right <= primary.right
    assert clamped.bottom <= primary.bottom
    assert clamped.x >= primary.x
    assert clamped.y >= primary.y


def test_oversized_window_shrunk_for_small_high_dpi_screen() -> None:
    small_hidpi = WindowRect(0, 0, 800, 500)
    huge = WindowRect(10, 10, 1200, 900)
    clamped = ensure_rect_on_screens(huge, [small_hidpi], small_hidpi)
    assert clamped.width == 800
    assert clamped.height == 500
