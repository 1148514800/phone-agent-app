"""Unit tests for HoverController state machine, modes, and interaction locks."""

from __future__ import annotations

from novel_reader.hover_controller import HoverController
from novel_reader.models import ReaderMode, WindowRect


class _FakeWindowState:
    def __init__(self) -> None:
        self.visible = False
        self.cursor = (0, 0)
        self.events: list[str] = []

    def show(self) -> None:
        self.visible = True
        self.events.append("show")

    def hide(self) -> None:
        self.visible = False
        self.events.append("hide")


def test_hover_enter_leave_cycles() -> None:
    state = _FakeWindowState()
    rect = WindowRect(900, 500, 480, 360)
    ctrl = HoverController(
        get_cursor_pos=lambda: state.cursor,
        show_window=state.show,
        hide_window=state.hide,
        is_window_visible=lambda: state.visible,
        target_rect=rect,
        mode=ReaderMode.HOVER,
    )

    # Outside -> stays hidden
    state.cursor = (100, 100)
    assert ctrl.poll_once() is False
    assert state.visible is False

    # Repeated enter/leave 20 times
    for _ in range(20):
        state.cursor = (1000, 600)
        assert ctrl.poll_once() is True
        assert state.visible is True

        state.cursor = (899, 600)  # Just outside left edge
        assert ctrl.poll_once() is False
        assert state.visible is False

    assert ctrl.metrics.show_count == 20
    assert ctrl.metrics.hide_count == 20


def test_pinned_and_paused_modes() -> None:
    state = _FakeWindowState()
    rect = WindowRect(100, 100, 480, 360)
    ctrl = HoverController(
        get_cursor_pos=lambda: state.cursor,
        show_window=state.show,
        hide_window=state.hide,
        is_window_visible=lambda: state.visible,
        target_rect=rect,
        mode=ReaderMode.HOVER,
    )

    # Pinned stays visible even with cursor far away
    state.cursor = (0, 0)
    ctrl.set_mode(ReaderMode.PINNED)
    assert state.visible is True
    assert ctrl.poll_once() is True

    # Paused stays hidden even with cursor directly inside rect
    state.cursor = (250, 250)
    ctrl.set_mode(ReaderMode.PAUSED)
    assert state.visible is False
    assert ctrl.poll_once() is False

    # Returning to HOVER while cursor is inside immediately wakes up
    ctrl.set_mode(ReaderMode.HOVER)
    assert state.visible is True


def test_interaction_locks_prevent_auto_hide() -> None:
    state = _FakeWindowState()
    rect = WindowRect(500, 400, 480, 360)
    ctrl = HoverController(
        get_cursor_pos=lambda: state.cursor,
        show_window=state.show,
        hide_window=state.hide,
        is_window_visible=lambda: state.visible,
        target_rect=rect,
        mode=ReaderMode.HOVER,
    )

    # Enter reader
    state.cursor = (600, 500)
    ctrl.poll_once()
    assert state.visible is True

    # Dragging or opening file dialog/settings keeps reader visible even if cursor leaves rect
    for lock_name in ("drag", "resize", "file_dialog", "settings", "chapter_popup", "tray_menu"):
        ctrl.acquire_lock(lock_name)
        state.cursor = (10, 10)
        assert ctrl.poll_once() is True
        assert state.visible is True
        ctrl.release_lock(lock_name)
        assert state.visible is False
        # Re-enter for next iteration
        state.cursor = (600, 500)
        ctrl.poll_once()
        assert state.visible is True


def test_paused_mode_never_shown_even_with_settings_or_peek_lock() -> None:
    state = _FakeWindowState()
    rect = WindowRect(500, 400, 480, 360)
    ctrl = HoverController(
        get_cursor_pos=lambda: state.cursor,
        show_window=state.show,
        hide_window=state.hide,
        is_window_visible=lambda: state.visible,
        target_rect=rect,
        mode=ReaderMode.PAUSED,
    )
    state.cursor = (600, 500)
    ctrl.acquire_lock("settings")
    assert ctrl.poll_once() is False
    assert state.visible is False
