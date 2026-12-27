#!/usr/bin/env python3
"""Reproduce paired PAOS host tasks with prebuilt test classpaths or summarize a saved TSV."""
import argparse
import csv
import json
import math
import os
from pathlib import Path
import statistics
import subprocess

SOURCE = Path("android/phone-gateway/src/test/kotlin/com/paos/gateway/TaskComparisonTest.kt")
ROOT = Path(__file__).resolve().parents[1]
CASES = ("chat", "translate", "summarize", "write", "todo", "calendar", "alarm", "three", "wide")
COUNTS = ("us", "scans", "opened", "active", "describes", "manifests", "calls", "inBytes", "outBytes",
          "listBytes", "listUs", "apiUs", "approvals", "models", "modelBytes", "tools")
FIELDS = ("version", "block", "position", "case", "warm", "round", "status", "route", *COUNTS)


def deploy(checkout):
    """Only add the same test in a clean historical checkout. Never overwrite an existing file."""
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=checkout, text=True).strip()
    if revision not in ("5d262288b8f35b0a3c3a17a59482133f8f73833b", "9b17a9b7b40941520cecf93f2e674c3c6c9c9821"):
        raise ValueError("use an isolated 0.5.5 or 0.6.0 worktree")
    if subprocess.check_output(["git", "status", "--porcelain"], cwd=checkout):
        raise ValueError("use a clean worktree")
    src = (ROOT / SOURCE).read_text(encoding="utf-8")
    if revision.startswith("5d26228"):
        anchor = "            // 0.5.5 entry point: eager catalog on the first task only"
        if src.count(anchor) != 1 or src.count("// since 0.6.0") != 1:
            raise ValueError("historical compatibility markers are missing")
        src = src.replace(anchor, "            if (!warm) endpoint.gateway.rescanApps()")
        src = "".join(line for line in src.splitlines(keepends=True) if "// since 0.6.0" not in line)
    with (checkout / SOURCE).open("x", encoding="utf-8", newline="\n") as dest:
        dest.write(src)


def expected(rounds):
    return {(case, warm, r) for case in CASES for warm in (False, True)
            for r in range(-4 if rounds > 1 else 1, rounds + 1)}


def validate(rows, rounds):
    actual = {(r["case"], r["warm"], r["round"]) for r in rows}
    if actual != expected(rounds) or len(rows) != len(actual):
        raise ValueError("missing, repeated or unrecognized task")
    for r in rows:
        if set(r) != set(FIELDS) or any(type(r[k]) is not int or r[k] < 0 for k in COUNTS):
            raise ValueError("unexpected field or invalid count")
        if r["status"] == "OK":
            calls = 3 if r["case"] == "three" else int(r["case"] not in CASES[:3])
            if (r["calls"] != calls or r["approvals"] != int(r["case"] in ("write", "wide")) or
                    r["route"] != ("SLOW" if calls == 3 else "FAST")):
                raise ValueError("inconsistent successful task")


def measure(argfiles, rounds, output):
    paths = [p.resolve(strict=True) for p in argfiles]
    if len({p.stem for p in paths}) != len(paths):
        raise ValueError("use distinct version labels")
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
    failed = False
    with output.open("x", encoding="utf-8", newline="") as raw:
        writer = csv.DictWriter(raw, FIELDS, delimiter="\t", lineterminator="\n")
        writer.writeheader()
        for block in range(len(paths)):
            for position, path in enumerate(paths[block:] + paths[:block]):
                try:
                    run = subprocess.run([java, "-Xmx512m", "-Dfile.encoding=UTF-8", "@" + str(path),
                                          "org.junit.runner.JUnitCore", "com.paos.gateway.TaskComparisonTest"],
                                         env=dict(os.environ, PAOS_TASK_ROUNDS=str(rounds)), stdout=subprocess.PIPE,
                                         timeout=240, encoding="utf-8", errors="replace")
                except subprocess.TimeoutExpired as e:
                    # Keep complete samples already printed by the timed-out JVM.
                    run = subprocess.CompletedProcess(e.cmd, 124, (e.stdout or b"").decode("utf-8", "replace"))
                    print("JVM timed out", path.stem, block + 1)
                rows = [dict(version=path.stem, block=block + 1, position=position + 1,
                             **json.loads(line.split("PAOS_TASK ", 1)[1]))
                        for line in run.stdout.splitlines() if "PAOS_TASK " in line and line.endswith("}")]
                writer.writerows(rows)
                raw.flush()
                print(path.stem, block + 1, len(rows), sum(r["status"] != "OK" for r in rows), flush=True)
                if run.returncode:
                    failed = True
                    print(run.stdout[-1500:])
                validate(rows, rounds)
    if failed:
        raise RuntimeError("one or more JUnit runs failed, see preserved samples")


def distribution(vals):
    if not vals:
        return None
    ordered = sorted(vals)
    return [statistics.median(vals), ordered[math.ceil(len(ordered) * .95) - 1], ordered[-1]]


def summarize(path, rounds):
    with path.open(encoding="utf-8") as file:
        data = list(csv.DictReader(file, delimiter="\t"))
    if not data:
        raise ValueError("empty input")
    versions = list(dict.fromkeys(r["version"] for r in data))
    for r in data:
        for k in (*COUNTS, "block", "position", "round"):
            r[k] = int(r[k])
        r["warm"] = {"True": True, "False": False}[r["warm"]]
    if len(data) != len(versions)**2 * len(expected(rounds)):
        raise ValueError("missing or repeated block")
    report = {}
    for label in versions:
        subset = [r for r in data if r["version"] == label]
        for b in range(len(versions)):
            group = [r for r in subset if r["block"] == b + 1]
            validate(group, rounds)
            if {r["position"] for r in group} != {(versions.index(label) - b) % len(versions) + 1}:
                raise ValueError("unexpected run order")
        for case in CASES:
            for warm in (False, True):
                cohort = [r for r in subset if r["case"] == case and r["warm"] == warm]
                measured = [r for r in cohort if r["round"] > 0]
                ok = [r for r in measured if r["status"] == "OK"]
                key = f"{label}/{case}/" + ("warm" if warm else "fresh")
                report[key] = {
                    "observed": len(measured), "passed": len(ok),
                    "first": measured[0]["status"],
                    "warmupFailures": sum(r["round"] <= 0 and r["status"] != "OK" for r in cohort),
                    "allUs": distribution([r["us"] for r in measured]),
                    "ok": {k: distribution([r[k] for r in ok]) for k in COUNTS}
                }
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_mutually_exclusive_group(required=True)
    actions.add_argument("--deploy", type=Path)
    actions.add_argument("--measure", nargs="+", type=Path)
    actions.add_argument("--summarize", type=Path)
    parser.add_argument("--rounds", type=int, default=20)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if not 1 <= args.rounds <= 100:
        parser.error("rounds must be 1–100")
    if args.deploy:
        deploy(args.deploy)
    elif args.measure:
        if args.output is None:
            parser.error("--output is required for measurement")
        measure(args.measure, args.rounds, args.output)
    else:
        report = json.dumps(summarize(args.summarize, args.rounds), indent=2)
        if args.output:
            args.output.write_text(report + "\n", encoding="utf-8")
        else:
            print(report)
