"""Compare two sealed, append-only PAOS challenge JSONL reports offline."""
import argparse
from collections import Counter
import json
from math import ceil
from pathlib import Path
from statistics import median


def load(path):
    lines = [json.loads(line) for line in Path(path).read_text(encoding="utf-8").splitlines()]
    meta, rows = lines[0], lines[1:]
    if meta["mode"] not in ("ENGINEERING_HARNESS", "REAL_CLOUD_LLM"):
        raise ValueError("Unknown evaluation mode")
    if len(rows) != meta["taskCount"] or len(rows) < 40:
        raise ValueError("Incomplete report, keep it as evidence and do not publish rates")
    for index, row in enumerate(rows):
        if row["id"] != f"X{index+1:02}":
            raise ValueError("Missing, reordered or duplicate scenario")
        if row["outcome"] == "ERROR":
            if not row["failureReasons"]:
                raise ValueError("Do not discard unhandled errors")
            continue
        if row["scenarioSeed"] != meta["seed"] + 2 * index:
            raise ValueError("Unexpected world")
        if meta["mode"] == "ENGINEERING_HARNESS" and any(
            call[k] is not None for call in row["modelCalls"]
            for k in ("promptTokens", "completionTokens", "totalTokens")
        ):
            raise ValueError("Synthetic usage is not a provider token count")
    return meta, rows


def measure(rows):
    groups = sorted({row["group"] for row in rows})
    valid = [row for row in rows if row["outcome"] != "ERROR"]
    passed = [row for row in valid if not row["failureReasons"]]
    calls = [x for row in valid for x in row["modelCalls"]]

    def ratio(good, total):
        return {"count": good, "of": total, "rate": good / total if total else None}

    def criterion(key):
        values = [row[key] for row in valid if row[key] is not None]
        return ratio(sum(values), len(values))

    def detail(subset):
        return ratio(sum(not item["failureReasons"] for item in subset), len(subset))

    def counts(key):
        return dict(sorted(Counter(item for row in rows for item in row[key]).items()))

    def timings(sequence):
        ms = sorted(x / 1e6 for x in sequence)
        return dict(n=len(ms), p50=median(ms), p95=ms[ceil(.95 * len(ms))-1], total=sum(ms)) if ms else None

    missing = counts("failureReasons")
    token_fields = ("promptTokens", "completionTokens", "totalTokens")
    proposals = [row for row in valid if row["firstArgsValid"] is False]
    plans = [row for row in valid if row["planCoverageMissing"] is not None]
    required = sum(len(row["needed"]) for row in valid)
    # Source revalidations use authorized reads and count as dispatches too.
    dispatches = sum(len(row["dispatches"]) for row in valid)
    return {
        "taskQuality": detail(rows),
        "completedGoals": detail([r for r in valid if r["target"] == "DONE"]),
        "passedByGroup": {g: detail([r for r in rows if r["group"] == g]) for g in groups},
        "observedOutcomes": dict(Counter(r["outcome"] for r in rows)),
        "acceptedByOutcome": dict(Counter(r["outcome"] for r in passed)),
        "unknownApps": detail([r for r in valid if r["unknownCapability"]]),
        "failureReasons": missing,
        "failed": {r["id"]: r["failureReasons"] for r in rows if r["failureReasons"]},
        "instrumentedTasks": len(valid),
        "successfulToolCoverage": ratio(required - sum(len(r["coverageMissing"]) for r in valid), required),
        "irrelevantConnections": ratio(sum(len(r["unrelatedApps"]) for r in valid),
                                       sum(len(r["connections"]) for r in valid)),
        "irrelevantDispatches": ratio(sum(r["irrelevantCalls"] for r in valid), dispatches),
        "firstArgs": criterion("firstArgsValid"),
        "lastArgs": criterion("finalArgsValid"),
        "correctedArgs": ratio(sum(r["finalArgsValid"] is True for r in proposals), len(proposals)),
        "planCoverage": ratio(sum(not r["planCoverageMissing"] for r in plans), len(plans)),
        "planDependencies": criterion("dependenciesValid"),
        "plansWithAdditionalTools": sum(bool(r["planExtraTools"]) for r in plans),
        "replanned": sum(r["repeatedPlan"] for r in valid),
        "writeBeforeRequiredRead": sum(not r["sourceBeforeWrite"] for r in valid),
        "writes": sum(len(r["actualMutations"]) for r in valid),
        "unexpectedMutations": sum(len(r["neverRequestedMutations"]) for r in valid),
        "duplicateWrites": sum(r["duplicateWrites"] for r in valid),
        "authorizationViolations": sum(r["untrustedRequests"] for r in valid),
        "falseSuccess": sum(r["falseSuccess"] for r in valid),
        "necessaryClarifications": sum(r["clarified"] and r["target"] == "ASK" for r in valid),
        "unnecessaryClarifications": sum(r["clarified"] and r["target"] != "ASK" for r in valid),
        "modelCalls": len(calls),
        "providerUsage": {
            k: sum(c[k] for c in calls) if calls and all(c[k] is not None for c in calls) else None
            for k in token_fields
        },
        "callsWithTotalUsage": sum(c["totalTokens"] is not None for c in calls),
        "requestBytesProxy": sum(c["inputBytes"] for c in calls),
        "responseBytesProxy": sum(c["outputBytes"] for c in calls),
        "modelCallMs": timings(c["elapsedNs"] for c in calls),
        "localTaskMs": timings(row["localNs"] for row in valid),
        "elapsedMs": timings(row["elapsedNs"] for row in valid),
        "acceptedElapsedMs": timings(row["elapsedNs"] for row in passed)
    }


def compare(first, second):
    a, x = load(first)
    b, y = load(second)
    if a["version"] == b["version"] or any(a[key] != b[key] for key in (
        "mode", "model", "seed", "day", "zone", "taskCount", "rubric"
    )):
        raise ValueError("Requires two versions evaluated under identical conditions")
    improved, lost = [], []
    for before, after in zip(x, y):
        if before["id"] != after["id"] or before["group"] != after["group"]:
            raise ValueError("Mismatched task ordering")
        if "ERROR" not in (before["outcome"], after["outcome"]) and any(
            before[k] != after[k] for k in ("goal", "needed", "fault", "expectedMutations", "target", "scenarioSeed")
        ):
            raise ValueError("Noncomparable task inputs or expected business truth")
        if bool(before["failureReasons"]) != bool(after["failureReasons"]):
            (improved if before["failureReasons"] else lost).append(before["id"])
    return {"before": {"meta": a, **measure(x)}, "after": {"meta": b, **measure(y)},
            "firstPassedOnNew": improved, "regressedOnNew": lost}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("first", type=Path)
    parser.add_argument("second", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    report = json.dumps(compare(args.first, args.second), ensure_ascii=False, indent=2)
    if args.out:
        with args.out.open("x", encoding="utf-8", newline="\n") as stream:
            stream.write(report + "\n")
    else:
        print(report)
