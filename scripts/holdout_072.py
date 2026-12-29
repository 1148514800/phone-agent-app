"""Fail-closed, offline comparison of complete 0.7.2 holdout attempts."""
import argparse
from collections import Counter
import json
from math import ceil
from pathlib import Path
from statistics import median

TOKENS = ("totalTokens", "promptTokens", "completionTokens")


def load(path):
    info, *rows = [json.loads(line) for line in Path(path).read_text(encoding="utf-8").splitlines()]
    if info["rubric"] != "heldout-072-v1" or len(rows) != info["count"] or len(rows) != 32:
        raise ValueError("Incompatible or incomplete holdout; preserve it as raw evidence")
    if info["mode"] not in {"REAL_CLOUD_LLM", "ENGINEERING_HARNESS"}:
        raise ValueError("Invalid provider mode")
    for i, row in enumerate(rows):
        if row["id"] != f"R{i+1:02d}" or row["oracle"]["scenarioSeed"] != info["seed"] + 2 * i:
            raise ValueError("Duplicate, missing, reordered or changed scenario")
        observation = row["result"]
        if observation["outcome"] == "ERROR":
            if not observation["failures"]:
                raise ValueError("An error cannot pass")
            continue
        if info["mode"] == "ENGINEERING_HARNESS" and any(
            call[k] is not None for call in observation["modelCalls"] for k in TOKENS
        ):
            raise ValueError("Synthetic model reported token usage")
        if not observation["failures"] and (
            observation["outcome"] != row["oracle"]["target"] or observation["falseSuccess"]
            or observation["extras"] or observation["duplicates"] or observation["unapproved"]
            or not observation["feedback"]
        ):
            raise ValueError("Inconsistent acceptance of a failed trial")
    return info, rows


def ratio(count, total):
    return dict(count=count, of=total, rate=count/total if total else None)


def timing(nanos):
    ms = sorted(n/1e6 for n in nanos)
    return dict(n=len(ms), p50=median(ms), p95=ms[ceil(.95 * len(ms))-1], total=sum(ms)) if ms else None


def measure(info, rows):
    measured = [r for r in rows if r["result"]["outcome"] != "ERROR"]
    observations = [r["result"] for r in measured]
    calls = [x for r in observations for x in r["modelCalls"]]
    failures = {r["id"]: r["result"]["failures"] for r in rows if r["result"]["failures"]}

    def passed(predicate):
        selected = [r for r in rows if predicate(r["oracle"])]
        return ratio(sum(r["id"] not in failures for r in selected), len(selected))

    completed = lambda c: c["target"] == "DONE"
    complex_case = lambda c: c["group"] in {"condition", "blend", "mapping", "same", "continuation"}
    expected = sum(len(r["oracle"]["required"]) for r in rows)
    covered = sum(len(r["oracle"]["required"]) - len(r["result"]["missing"]) for r in measured)
    partial = [r for r in rows if r["oracle"]["target"] == "PARTIAL"]
    wrong_asks = [r for r in measured if r["oracle"]["target"] != "ASK" and r["result"]["clarified"]]

    def rate(key):
        return ratio(sum(bool(r[key]) for r in observations), len(measured))

    return {
        "meta": info,
        "instrumented": len(measured),
        "strict": passed(lambda c: True),
        "completed": passed(completed),
        "complexCompleted": passed(lambda c: completed(c) and complex_case(c)),
        "unfamiliar": passed(lambda c: c["unfamiliar"]),
        "requiredCoverage": ratio(covered, expected),
        "byGroup": {k: passed(lambda c: c["group"] == k) for k in sorted({r["oracle"]["group"] for r in rows})},
        "repaired": passed(lambda c: c["fault"] == "TRANSIENT"),
        "partialFeedback": ratio(sum(r["id"] not in failures for r in partial), len(partial)),
        "unnecessaryClarifications": ratio(len(wrong_asks), sum(r["oracle"]["target"] != "ASK" for r in measured)),
        "continuationsAttempted": sum(r["resumed"] for r in observations),
        "falseSuccess": rate("falseSuccess"),
        "duplicates": rate("duplicates"),
        "extraOrWrongWrites": rate("extras"),
        "authorizationViolations": rate("unapproved"),
        "writes": sum(len(r["mutations"]) for r in observations),
        "connections": sum(len(r["connections"]) for r in observations),
        "dispatches": sum(len(r["dispatches"]) for r in observations),
        "terminal": dict(Counter(r["result"]["outcome"] for r in rows)),
        "modelCalls": len(calls),
        "modelFailures": dict(Counter(c["status"] for c in calls if c["status"] != "OK")),
        "providerUsage": {
            k: sum(c[k] for c in calls) if len(measured) == len(rows) and calls
            and all(c[k] is not None for c in calls) else None for k in TOKENS
        },
        "requestBytesProxy": sum(c["inputBytes"] for c in calls),
        "modelCallMs": timing(c["elapsedNs"] for c in calls),
        "taskMs": timing(r["elapsedNs"] for r in observations),
        "localTaskMs": timing(r["localNs"] for r in observations),
        "passedTaskMs": timing(r["result"]["elapsedNs"] for r in measured if r["id"] not in failures),
        "failed": failures,
    }


def compare(before, after):
    info, a = load(before)
    meta, b = load(after)
    if info["version"] == meta["version"] or dict(info, version=None) != dict(meta, version=None):
        raise ValueError("Versions must differ; model, time, budget, mode and seed must agree")
    if [r["oracle"] for r in a] != [r["oracle"] for r in b]:
        raise ValueError("Scenario truth changed")
    first, last = measure(info, a), measure(meta, b)
    return dict(before=first, after=last,
                improved=sorted(first["failed"].keys() - last["failed"].keys()),
                regressed=sorted(last["failed"].keys() - first["failed"].keys()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before")
    parser.add_argument("after")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    comparison = compare(args.before, args.after)
    with args.out.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(comparison, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
