"""Multi-monitor, DPI-safe window geometry placement and recovery."""

from __future__ import annotations

from typing import Sequence

from novel_reader.models import WindowRect

DEFAULT_WIDTH = 480
DEFAULT_HEIGHT = 360
DEFAULT_MARGIN = 24
MIN_WIDTH = 280
MIN_HEIGHT = 200


def clamp_rect_to_bounds(rect: WindowRect, bounds: WindowRect) -> WindowRect:
    """Ensure rect fits inside bounds while preserving its size whenever possible."""
    max_w = max(1, bounds.width)
    max_h = max(1, bounds.height)
    min_w = min(MIN_WIDTH, max_w)
    min_h = min(MIN_HEIGHT, max_h)

    width = max(min_w, min(rect.width, max_w))
    height = max(min_h, min(rect.height, max_h))

    x = max(bounds.x, min(rect.x, bounds.right - width))
    y = max(bounds.y, min(rect.y, bounds.bottom - height))
    return WindowRect(x=x, y=y, width=width, height=height)


def default_window_rect(
    primary_available: WindowRect,
    width: int = DEFAULT_WIDTH,
    height: int = DEFAULT_HEIGHT,
    margin: int = DEFAULT_MARGIN,
) -> WindowRect:
    """Place the default 480x360 window in the bottom-right of the primary screen."""
    w = min(max(MIN_WIDTH, width), max(1, primary_available.width))
    h = min(max(MIN_HEIGHT, height), max(1, primary_available.height))
    x = primary_available.right - w - margin
    y = primary_available.bottom - h - margin
    return clamp_rect_to_bounds(
        WindowRect(x=x, y=y, width=w, height=h),
        primary_available,
    )


def ensure_rect_on_screens(
    rect: WindowRect | None,
    available_screens: Sequence[WindowRect],
    primary_available: WindowRect,
) -> WindowRect:
    """Validate and recover a saved window rect against currently connected screens.

    Handles:
    - First-run default placement (rect is None)
    - Multi-monitor layouts including negative coordinates (left/top displays)
    - Different DPI logical resolutions
    - Unplugged external monitors (recovers to primary bottom-right with saved size)
    """
    screens = list(available_screens) if available_screens else [primary_available]
    if rect is None:
        return default_window_rect(primary_available)

    target_w = max(MIN_WIDTH, rect.width)
    target_h = max(MIN_HEIGHT, rect.height)
    normalized = WindowRect(rect.x, rect.y, target_w, target_h)

    best_screen: WindowRect | None = None
    best_overlap = 0
    for screen in screens:
        overlap = normalized.intersection_area(screen)
        if overlap > best_overlap:
            best_overlap = overlap
            best_screen = screen

    min_visible_area = min(80 * 60, int(normalized.area * 0.25))
    if best_screen is not None and best_overlap >= max(1, min_visible_area):
        return clamp_rect_to_bounds(normalized, best_screen)

    # Disconnected monitor or far off-screen: recover to primary bottom-right
    # while preserving user's preferred window dimensions.
    return default_window_rect(
        primary_available,
        width=target_w,
        height=target_h,
    )


def get_qt_screen_geometries() -> tuple[list[WindowRect], WindowRect]:
    """Query Qt for all connected screens' available geometries in logical pixels."""
    from PySide6.QtGui import QGuiApplication

    screens = QGuiApplication.screens()
    primary = QGuiApplication.primaryScreen()

    def _to_rect(screen) -> WindowRect:
        g = screen.availableGeometry()
        return WindowRect(g.x(), g.y(), g.width(), g.height())

    if not screens:
        fallback = WindowRect(0, 0, 1440, 900)
        return [fallback], fallback

    screen_rects = [_to_rect(s) for s in screens]
    primary_rect = _to_rect(primary) if primary is not None else screen_rects[0]
    return screen_rects, primary_rect
