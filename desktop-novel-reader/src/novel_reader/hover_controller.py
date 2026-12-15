"""Hover detection state machine powered by lightweight global cursor polling."""

from __future__ import annotations

from dataclasses import dataclass, field
import time
from typing import Callable

from novel_reader.models import ReaderMode, WindowRect


@dataclass
class HoverMetrics:
    """Runtime telemetry for verifying response latency and polling behavior."""

    poll_count: int = 0
    show_count: int = 0
    hide_count: int = 0
    last_transition_ms: float = 0.0
    max_transition_ms: float = 0.0
    transition_samples_ms: list[float] = field(default_factory=list)

    def record_transition(self, elapsed_ms: float, shown: bool) -> None:
        if shown:
            self.show_count += 1
        else:
            self.hide_count += 1
        self.last_transition_ms = elapsed_ms
        if elapsed_ms > self.max_transition_ms:
            self.max_transition_ms = elapsed_ms
        if len(self.transition_samples_ms) < 500:
            self.transition_samples_ms.append(elapsed_ms)


class HoverController:
    """Manages show/hide state transitions using 30ms global cursor coordinate checks.

    Decoupled from concrete Qt widgets so all state transitions, interaction locks,
    and mode changes can be unit-tested deterministically.
    """

    def __init__(
        self,
        get_cursor_pos: Callable[[], tuple[int, int]],
        show_window: Callable[[], None],
        hide_window: Callable[[], None],
        is_window_visible: Callable[[], bool],
        target_rect: WindowRect,
        mode: ReaderMode = ReaderMode.HOVER,
        on_visibility_changed: Callable[[bool], None] | None = None,
    ) -> None:
        self._get_cursor_pos = get_cursor_pos
        self._show_window = show_window
        self._hide_window = hide_window
        self._is_window_visible = is_window_visible
        self._on_visibility_changed = on_visibility_changed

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

    @property
    def is_locked(self) -> bool:
        return bool(self._locks)

    def set_target_rect(self, rect: WindowRect) -> None:
        self._target_rect = rect

    def set_mode(self, mode: ReaderMode) -> None:
        self._mode = mode
        self.evaluate()

    def acquire_lock(self, reason: str) -> None:
        """Suppress auto-hide while an interaction (drag, resize, dialog, menu) is active."""
        self._locks.add(reason)
        if reason == "peek" and self._mode == ReaderMode.HOVER:
            self._apply_visibility(True)

    def release_lock(self, reason: str) -> None:
        self._locks.discard(reason)
        self.evaluate()

    def desired_visibility(self, cursor_pos: tuple[int, int] | None = None) -> bool:
        if self._mode == ReaderMode.PINNED:
            return True
        if self._mode == ReaderMode.PAUSED:
            return False

        # ReaderMode.HOVER
        if "peek" in self._locks or "settings" in self._locks:
            return True
        if self._locks:
            # Keep current visibility stable during drag/resize/file_dialog/menu;
            # never hide while the user is interacting with the reader.
            if self._is_window_visible():
                return True
            return False

        px, py = cursor_pos if cursor_pos is not None else self._get_cursor_pos()
        return self._target_rect.contains_point(px, py)

    def poll_once(self) -> bool:
        """Single polling tick (invoked every ~30ms). Returns current visibility."""
        self.metrics.poll_count += 1
        return self.evaluate()

    def evaluate(self) -> bool:
        """Synchronize window visibility with current mode, locks, and cursor position."""
        want_visible = self.desired_visibility()
        return self._apply_visibility(want_visible)

    def _apply_visibility(self, want_visible: bool) -> bool:
        currently_visible = self._is_window_visible()
        if want_visible == currently_visible:
            return currently_visible

        t0 = time.perf_counter()
        if want_visible:
            self._show_window()
        else:
            self._hide_window()
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        self.metrics.record_transition(elapsed_ms, shown=want_visible)

        if self._on_visibility_changed is not None:
            self._on_visibility_changed(want_visible)
        return want_visible
