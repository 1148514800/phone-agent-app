#!/usr/bin/env python3
"""Summarize fresh Android gateway trials without dropping timeouts or treating absent calls as replies."""
import argparse
import json
import math
from pathlib import Path
from statistics import median

PREFIX = "PAOS_GATEWAY_COST "
TIMES = ("catalogMs", "targetMs", "read0Ms", "read1Ms", "singleMs", "totalMs", "cpuMs", "heapBytes")
COUNTS = ("round", "boundAtCatalog", "connected", "all")
FLAGS = ("alarm", "read0", "read1")


def read_rows(path, expected=10):
    raw = path.read_bytes()
    text = raw.decode("utf-16" if raw.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig")
    rows = []
    for line in text.splitlines():
        if PREFIX not in line:
            continue
        row = json.loads(line.split(PREFIX, 1)[1])
        if row["round"] != len(rows) + 1:
            raise ValueError("missing, repeated or out-of-order trial")
        if row["version"] not in ("0.5.5", "0.6.0", "0.6.1", "0.6.2", "0.7.0") or (rows and rows[0]["version"] != row["version"]):
            raise ValueError("each file must describe one version")
        for key in TIMES + COUNTS:
            if key in row and (type(row[key]) is not int or row[key] < 0):
                raise ValueError(key)
        for key in FLAGS:
            if key in row and type(row[key]) is not bool:
                raise ValueError(key)
        if row.get("connected", 0) > 6 or row.get("all", 0) > 6:
            raise ValueError("unexpected peer count")
        if row.get("alarm") and not row.get("connected"):
            raise ValueError("target without live connection")
        if any(k in row for k in ("read0", "read1")) and not row.get("alarm"):
            raise ValueError("read without target")
        if "error" not in row:
            required = {"catalogMs", "targetMs", "connected", "alarm", "singleMs", "all", "totalMs", "cpuMs", "heapBytes"}
            if row["version"] in ("0.6.0", "0.6.1", "0.6.2", "0.7.0"):
                required.add("boundAtCatalog")
            if row.get("alarm"):
                required.update(("read0", "read1", "read0Ms", "read1Ms"))
            if not required.issubset(row):
                raise ValueError("incomplete trial")
        # No arbitrary error message, tool arguments, IDs or output data in the archive.
        safe = {key: row[key] for key in ("version",) + TIMES + COUNTS + FLAGS if key in row}
        if "error" in row:
            safe["error"] = row["error"] if row["error"] in ("inventory_timeout", "queue_timeout") else "exception"
        if row.get("targetStatus") in ("CONNECTED", "DISCONNECTED", "UNAVAILABLE", "INCOMPATIBLE_PROTOCOL",
                                       "IDENTITY_CONFLICT", "INVALID_MANIFEST", "ABSENT"):
            safe["targetStatus"] = row["targetStatus"]
        rows.append(safe)
    if len(rows) != expected or not rows:
        raise ValueError(f"expected {expected} trials, got {len(rows)}")
    return rows


def timing(values):
    ordered = sorted(values)
    if not ordered:
        return {"n": 0, "p50": None, "p95": None}
    return {"n": len(ordered), "p50": median(ordered), "p95": ordered[math.ceil(.95 * len(ordered)) - 1]}


def summarize(rows):
    target = [r for r in rows if r.get("alarm")]
    completed = [r for r in target if r.get("read0") and r.get("read1") and "error" not in r]
    reads = [r[k] for r in rows for k in ("read0", "read1") if k in r]
    return {
        "version": rows[0]["version"], "rounds": len(rows),
        "targetConnected": len(target), "allConnected": sum(r.get("all") == 6 for r in rows),
        "twoReadsComplete": len(completed), "scheduledReadSlots": len(rows) * 2,
        "observedReadResults": len(reads), "validReadResults": sum(reads),
        "observedMetrics": {k: timing([r[k] for r in rows if k in r]) for k in TIMES},
        "successOnly": {"targetMs": timing([r["targetMs"] for r in target if "targetMs" in r]),
                        "singleMs": timing([r["singleMs"] for r in completed])},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", type=Path, nargs="+")
    parser.add_argument("--rounds", type=int, default=10)
    parser.add_argument("--archive", type=Path)
    args = parser.parse_args()
    for path in args.files:
        rows = read_rows(path, args.rounds)
        report = summarize(rows)
        print(path.name, json.dumps(report))
        if args.archive:
            args.archive.mkdir(parents=True, exist_ok=True)
            data = "".join(PREFIX + json.dumps(r, separators=(",", ":")) + "\n" for r in rows)
            (args.archive / (path.stem + ".txt")).write_text(data, encoding="utf-8")
            (args.archive / (path.stem + ".json")).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
