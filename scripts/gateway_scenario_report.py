#!/usr/bin/env python3
"""Compare numbered AAP scenarios, keeping missing observations distinct from failures."""
import argparse
from collections import Counter
import json
from pathlib import Path

from alarm_benchmark_report import read_log
from gateway_device_report import timing

BASE = set(range(1, 25))
DENIED = {19, 20}
NEGATIVE = set(range(25, 29))
NORMAL = (BASE - DENIED) | NEGATIVE
SINGLE = {1, 2, 3, 4}
CROSS = {9, 10, 11, 12, 13, 14, 15, 18}
FLAGS = ("accurate", "registered", "timeAccurate", "falseSuccess", "wrongWrite", "duplicate", "clarified")


def describe(records, expected):
    rows = [records[n] for n in sorted(expected & records.keys())]
    measured = [r for r in rows if r["status"] != "INTERRUPTED"]
    traces = [(r["scenario"], t) for r in measured for t in r.get("trace", [])]
    statuses = Counter(t["status"] for _, t in traces)
    def observed(flag):
        values = [r[flag] for r in measured if r.get(flag) is not None]
        return {"yes": sum(values), "observed": len(values)}
    return {
        "expected": len(expected),
        "unstarted": sorted(expected - records.keys()),
        "status": dict(Counter(r["status"] for r in rows)),
        "runtimeMs": timing([r["elapsedMs"] for r in measured]),
        "verifiedMs": timing([r["verifiedMs"] for r in measured if r.get("verifiedMs") is not None]),
        "calls": sum(r["calls"] for r in measured),
        "evidence": {flag: observed(flag) for flag in FLAGS},
        "toolStatuses": dict(statuses),
        # 22 deliberately discards a response. Its original trace does not contain the retry.
        "unknownOutside22": [n for n, t in traces if n != 22 and "OUTCOME_UNKNOWN" in t["status"]],
        "missingAlarmReceipts": [r["scenario"] for r in measured if r.get("probe") == "ALARM_RECEIPT_MISSING"],
    }


def compare(baseline, current):
    common = {n for n in NORMAL if baseline.get(n, {}).get("status") == current.get(n, {}).get("status") == "PASS"}
    def matched(group):
        ids = sorted(group & common)
        return {"scenarios": ids, **{
            label: timing([records[n]["elapsedMs"] for n in ids])
            for label, records in (("baselineMs", baseline), ("currentMs", current))
        }}
    return {
        "commonScope": describe(current, NORMAL),
        "normalBase": describe(current, BASE - DENIED),
        "negative": describe(current, NEGATIVE),
        "denied": describe(current, DENIED),
        "base24": describe(current, BASE),
        "simple": describe(current, SINGLE),
        "complex": describe(current, CROSS),
        "matchedSuccess": {"simple": matched(SINGLE), "complex": matched(CROSS)},
    }


def load_round(files):
    rows = {}
    for file in files:
        _, new = read_log(file)
        if rows.keys() & new.keys():
            raise ValueError("duplicate scenario in a round, keep repeats in separate rounds")
        rows.update(new)
    return rows


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", nargs="+", type=Path, required=True)
    parser.add_argument("--run", action="append", nargs="+", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    base = load_round(args.baseline)
    results = [dict(files=[f.name for f in group], **compare(base, load_round(group)))
               for group in [args.baseline, *args.run]]
    args.output.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8", newline="\n")
