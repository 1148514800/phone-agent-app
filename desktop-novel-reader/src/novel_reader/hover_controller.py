"""Hover detection state machine powered by lightweight global cursor polling."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Callable

from novel_reader.models import ReaderMode, WindowRect


@dataclass
class HoverMetrics:
    """Lightweight transition counters without unbounded memory growth."""

    poll_count: int = 0
    show_count: int = 0
    hide_count: int = 0


class HoverController:
    """Manages show/hide transitions via 30ms global cursor coordinate checks."""

    def __init__(
        self,
        get_cursor_pos: Callable[[], tuple[int, int]],
        show_window: Callable[[], None],
        hide_window: Callable[[], None],
        is_window_visible: Callable[[], bool],
        target_rect: WindowRect,
        mode: ReaderMode = ReaderMode.HOVER,
    ) -> None:
        self._get_cursor_pos = get_cursor_pos
        self._show_window = show_window
        self._hide_window = hide_window
        self._is_window_visible = is_window_visible

        self._target_rect = target_rect
        self._mode = mode
        self._locks: set[str] = set()
        self.metrics = HoverMetrics()

    @property
    def mode(self) -> ReaderMode:
        return self._mode

    @property
    def target_rect(self) -> WindowRect:
        return self._target_rect

    @property
    def active_locks(self) -> frozenset[str]:
        return frozenset(self._locks)

    def set_target_rect(self, rect: WindowRect) -> None:
        self._target_rect = rect

    def set_mode(self, mode: ReaderMode) -> None:
        self._mode = mode
        self.evaluate()

    def acquire_lock(self, reason: str) -> None:
        """Suppress auto-hide while an interaction (drag, resize, dialog, menu) is active."""
        self._locks.add(reason)
        if reason in ("peek", "settings") and self._mode == ReaderMode.HOVER:
            self._apply_visibility(True)

    def release_lock(self, reason: str) -> None:
        self._locks.discard(reason)
        self.evaluate()

    def desired_visibility(self, cursor_pos: tuple[int, int] | None = None) -> bool:
        if self._mode == ReaderMode.PINNED:
            return True
        if self._mode == ReaderMode.PAUSED:
            return False

        if "peek" in self._locks or "settings" in self._locks:
            return True
        if self._locks:
            return self._is_window_visible()

        px, py = cursor_pos if cursor_pos is not None else self._get_cursor_pos()
        return self._target_rect.contains_point(px, py)

    def poll_once(self) -> bool:
        """Single polling tick (invoked every ~30ms). Returns current visibility."""
        self.metrics.poll_count += 1
        return self.evaluate()

    def evaluate(self) -> bool:
        want_visible = self.desired_visibility()
        return self._apply_visibility(want_visible)

    def _apply_visibility(self, want_visible: bool) -> bool:
        currently_visible = self._is_window_visible()
        if want_visible == currently_visible:
            return currently_visible

        if want_visible:
            self._show_window()
            self.metrics.show_count += 1
        else:
            self._hide_window()
            self.metrics.hide_count += 1
        return want_visible
