"""Compare two complete original-suite reports without pooling attempts."""
import argparse
import json
from pathlib import Path


def verify(report):
    expected = {f"{part}{index:02d}" for part, n in (("C", 64), ("H", 22)) for index in range(1, n + 1)}
    tasks = {t["taskId"]: t for t in report["tasks"]}
    if set(tasks) != expected or len(report["tasks"]) != 86:
        raise ValueError("Incomplete or duplicate cases")
    s = [t["strict"] for t in tasks.values()]
    aggregate = report["combined"]
    if aggregate["strictPassCount"] != sum(x["strictPass"] for x in s):
        raise ValueError("Pass-count mismatch")
    if aggregate["strictVerifiedCompleteCount"] != sum(x["expected"] == "COMPLETE" and x["strictPass"] for x in s):
        raise ValueError("Completed-count mismatch")
    if aggregate["totalModelCalls"] != sum(len(x["providerCalls"]) for x in s):
        raise ValueError("Call-count mismatch")
    if report["executionMode"] == "ENGINEERING_HARNESS" and aggregate["usageReturnedCalls"]:
        raise ValueError("A scripted run cannot report API usage")
    for row in s:
        if row["strictPass"] and (row["failures"] or row["outcome"] != row["expected"]):
            raise ValueError("Contradictory quality result")
    return tasks


def compare(before, after):
    for key in ("executionMode", "modelLabel"):
        if before[key] != after[key]:
            raise ValueError("Mixed model or execution modes")
    a, b = verify(before), verify(after)
    changed = []
    for key in sorted(a):
        old, new = a[key], b[key]
        if any(old[x] != new[x] for x in ("category", "userGoal", "heldOut")) or (
            old["strict"]["expected"] != new["strict"]["expected"]
        ):
            raise ValueError(f"Different task or truth for {key}")
        left, right = old["strict"], new["strict"]
        if (left["outcome"], left["failures"]) != (right["outcome"], right["failures"]):
            changed.append(dict(taskId=key, previous=left["outcome"], now=right["outcome"],
                                previousFailures=left["failures"], failures=right["failures"]))

    def score(report):
        metrics = report["combined"]
        by_category = {name: [group["strictPassCount"], group["taskCount"]]
                       for name, group in report["byCategory"].items()}
        return dict(version=report["codeVersion"], generatedAt=report["generatedAtIso"],
                    metrics=metrics, strictByCategory=by_category)

    return dict(mode=before["executionMode"], model=before["modelLabel"], before=score(before), after=score(after),
                fixed=sorted(k for k in a if b[k]["strict"]["strictPass"] and not a[k]["strict"]["strictPass"]),
                regressed=sorted(k for k in a if a[k]["strict"]["strictPass"] and not b[k]["strict"]["strictPass"]),
                changed=changed)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("before", "after", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    reports = (json.loads(p.read_text(encoding="utf-8")) for p in (args.before, args.after))
    result = compare(*reports)
    with args.output.open("x", encoding="utf-8", newline="\n") as out:
        json.dump(result, out, ensure_ascii=False, indent=2)
        out.write("\n")
