#!/usr/bin/env python3
"""Aggregate PAOS_TRACE lines only. No raw workload or model payload in the archive."""
import argparse
import csv
import gzip
import math
import re
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median


def samples(path):
    raw = path.read_bytes()
    if raw.startswith(b"\x1f\x8b"):
        raw = gzip.decompress(raw)
    seen = set()
    encoding = "utf-16" if raw.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
    for line in raw.decode(encoding).splitlines():
        if not line.startswith("PAOS_TRACE "):
            continue
        tag, name, warm, index, passed, *rows = line.split()
        if (name not in {"chat", "translate", "summarize", "write", "todo", "calendar", "alarm", "wide", "three"}
                or warm not in {"true", "false"} or passed not in {"true", "false"}
                or not index.isdigit() or (name, warm, index) in seen):
            raise ValueError("unexpected or duplicate sample")
        seen.add((name, warm, index))
        stages = defaultdict(list)
        for entry in rows:
            if not re.fullmatch(r"[A-Z_]+,\d+,\d+,[A-Z_]+,\d+,\d+", entry):
                raise ValueError("invalid timing record")
            key, offset, ns, status, req, res = entry.split(",")
            stages[key].append((int(ns), status, int(req), int(res)))
        if len(stages["TASK"]) != 1:
            raise ValueError("missing task span")
        yield line, (name, "warm" if warm == "true" else "new"), passed == "true", stages
    if not seen:
        raise ValueError("no task samples")


def export(path, destination):
    groups = defaultdict(list)
    archive = []
    for line, group, passed, events in samples(path):
        archive.append(line)
        groups[group].append((passed, events))
    destination.with_suffix(".txt.gz").write_bytes(
        gzip.compress(("\n".join(archive) + "\n").encode(), mtime=0))
    with destination.with_suffix(".tsv").open("w", encoding="utf8", newline="") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow("task gateway cohort stage tasks failures calls p50_us p95_us max_us req_bytes resp_bytes outcomes".split())
        for (name, temperature), data in sorted(groups.items()):
            for cohort, match in [("all", None), ("success", True), ("failure", False)]:
                batch = [events for passed, events in data if match is None or passed == match]
                for stage in sorted({key for events in batch for key in events}):
                    # Per-task sum of intervals in the same stage. Includes tasks with zero calls.
                    times = sorted(sum(x[0] for x in e.get(stage, ())) for e in batch)
                    rows = [r for e in batch for r in e.get(stage, ())]
                    outcomes = Counter(r[1] for r in rows)
                    stats = (median(times), times[math.ceil(.95 * len(times)) - 1], max(times))
                    writer.writerow((name, temperature, cohort, stage, len(batch),
                                     sum(not ok for ok, _ in data) if match is not True else 0, len(rows),
                                     *(format(t / 1000, ".3f") for t in stats),
                                     sum(r[2] for r in rows), sum(r[3] for r in rows),
                                     " ".join(f"{k}={v}" for k, v in sorted(outcomes.items()))))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    parser.add_argument("destination", type=Path, help="file stem for .txt.gz and .tsv")
    opts = parser.parse_args()
    export(opts.log, opts.destination)
