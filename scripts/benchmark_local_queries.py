"""Compare PAOS Room queries on synthetic data, using only in-memory SQLite."""

import sqlite3
from statistics import median
from time import perf_counter_ns


def elapsed_ms(work):
    work()
    samples = []
    for _ in range(15):
        start = perf_counter_ns()
        work()
        samples.append((perf_counter_ns() - start) / 1e6)
    return median(samples)


def main():
    db = sqlite3.connect(":memory:")
    db.executescript("""
        CREATE TABLE notes(noteId TEXT PRIMARY KEY, title TEXT, content TEXT,
            createdAtEpochMs INTEGER, createdAtIso TEXT, updatedAtIso TEXT);
        CREATE TABLE calendar_events(eventId TEXT PRIMARY KEY, title TEXT, description TEXT,
            startEpochMs INTEGER, endEpochMs INTEGER, startAtIso TEXT, endAtIso TEXT,
            timeZone TEXT, createdAtEpochMs INTEGER, createdAtIso TEXT, updatedAtEpochMs INTEGER,
            updatedAtIso TEXT, revision INTEGER);
        CREATE INDEX event_start ON calendar_events(startEpochMs, endEpochMs, eventId);
        CREATE INDEX event_end ON calendar_events(endEpochMs);
    """)
    count = 10_000
    day = 86_400_000
    iso = "2026-01-01T00:00:00Z"
    db.executemany("INSERT INTO notes VALUES (?, ?, ?, ?, ?, ?)", (
        (f"note-{i:08}", f"Note {i}", "X" * 1024, i // 2, iso, iso) for i in range(count)
    ))
    db.executemany("INSERT INTO calendar_events VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", (
        (str(i), "Event", "X" * 100, i * day, (i+1) * day, iso, iso,
         "UTC", 0, iso, 0, iso, 1) for i in range(count)
    ))
    db.commit()

    def page():
        rows = db.execute("SELECT * FROM notes ORDER BY createdAtEpochMs DESC, noteId DESC LIMIT ? OFFSET ?", (20, 0)).fetchall()
        return rows, db.execute("SELECT COUNT(*) FROM notes").fetchone()

    expected = page()
    before = elapsed_ms(page)
    db.execute("CREATE INDEX index_notes_createdAtEpochMs_noteId ON notes(createdAtEpochMs, noteId)")
    assert page() == expected
    after = elapsed_ms(page)
    print(f"SQLite {sqlite3.sqlite_version}, {count} rows per table, median of 15 warm runs")
    print(f"Notes page + count: {before:.3f} -> {after:.3f} ms ({before/after:.1f}x)")

    def history():
        return db.execute("SELECT * FROM calendar_events ORDER BY startEpochMs, endEpochMs, eventId").fetchall()

    start = (count - 42) * day
    end = count * day

    def visible():
        total = db.execute("SELECT COUNT(*) FROM calendar_events").fetchone()[0]
        spans = db.execute("SELECT startEpochMs, endEpochMs FROM calendar_events WHERE startEpochMs >= ? AND startEpochMs < ? AND endEpochMs > ?", (start - 31 * day, end, start)).fetchall()
        selected = db.execute("SELECT * FROM calendar_events WHERE startEpochMs >= ? AND startEpochMs < ? AND endEpochMs > ? ORDER BY startEpochMs, endEpochMs, eventId", (end - 32 * day, end, end - day)).fetchall()
        return total, sorted(spans), selected

    rows = history()
    assert visible() == (len(rows), [row[3:5] for row in rows[-42:]], rows[-1:])
    before, after = elapsed_ms(history), elapsed_ms(visible)
    print(f"Calendar grid + day + count: {before:.3f} -> {after:.3f} ms ({before/after:.1f}x)")
    db.close()


if __name__ == "__main__":
    main()
