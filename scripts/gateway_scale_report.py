#!/usr/bin/env python3
"""Compare gateway and runtime JUnit reports or their compact, path-free TSV archives."""
import argparse
import csv
import json
from pathlib import Path
import statistics
import xml.etree.ElementTree as ET

SIZES = (6, 20, 50)
MODES = {"single": "单应用", "warm": "热复用", "three": "三应用", "degraded": "无关故障", "full": "全量"}
FIELDS = "size round mode scans opens describe manifests metadataBytes tools calls active readyUs callUs totalUs".split()


CASES = {"chat": "聊天", "translate": "翻译", "summarize": "摘要", "single": "笔记", "alarm": "闹钟", "three": "三应用"}


def records(path, suite, prefix):
    """Do not ingest or store host names, stack traces, request contents or system properties."""
    if path.suffix == ".xml":
        root = ET.parse(path).getroot()
        if root.get("name") != suite or any(
            int(root.get(k, "0")) for k in ("errors", "failures", "skipped")
        ):
            raise ValueError(f"{path}: not a passing {suite} suite")
        lines = (root.findtext("system-out") or "").splitlines()
        return [json.loads(s[len(prefix):]) for s in lines if s.startswith(prefix)]
    with path.open(encoding="utf-8", newline="") as source:
        return [{k: v if k in ("mode", "case", "apps", "targeted") else int(v)
                 for k, v in row.items()} for row in csv.DictReader(source, delimiter="\t")]


def samples(path):
    rows = records(path, "com.paos.gateway.GatewayScaleTest", "PAOS_SCALE ")
    expected = {(n, mode, i) for n in SIZES for mode in MODES for i in range(1, 11)}
    for row in rows:
        key = row["size"], row["mode"], row["round"]
        if key not in expected or set(row) != set(FIELDS):
            raise ValueError(f"Unexpected or repeated observation: {key}")
        expected.remove(key)
        if any(type(row[f]) is not int or row[f] < 0 for f in FIELDS if f != "mode"):
            raise ValueError(f"Invalid measurement: {key}")
        if row["calls"] != {"full": 0, "three": 3}.get(row["mode"], 1):
            raise ValueError(f"Wrong number of business calls: {key}")
    if expected:
        raise ValueError(f"{path}: missing {len(expected)} observations")
    return rows


def demand_samples(path):
    rows = records(path, "com.paos.agent.core.DemandPayloadTest", "PAOS_DEMAND ")
    expected = {(mode, case, i) for mode in ("false", "true") for case in CASES for i in range(1, 11)}
    for row in rows:
        row["targeted"] = str(row["targeted"]).lower()
        key = row["targeted"], row["case"], row["round"]
        if key not in expected or set(row) != set("case round targeted apps prepares reads models tools bytes totalUs".split()):
            raise ValueError(f"Unexpected or repeated runtime sample: {key}")
        expected.remove(key)
        if row["reads"] != {"single": 1, "alarm": 1, "three": 3}.get(row["case"], 0):
            raise ValueError(f"Wrong number of fixture reads: {key}")
    if expected:
        raise ValueError(f"{path}: missing {len(expected)} runtime samples")
    return rows


def archive(path, rows):
    with path.open("w", encoding="utf-8", newline="") as target:
        writer = csv.DictWriter(target, fieldnames=list(rows[0]), delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def summarize(rows):
    def metric(key):
        values = [row[key] for row in rows]
        return str(values[0]) if min(values) == max(values) else f"{min(values)}–{max(values)}"

    # Nearest-rank p95 for ten observations is the maximum. No outlier removal.
    total = [r["totalUs"] for r in rows]
    if "case" in rows[0]:
        return [metric("apps"), metric("models"), metric("tools"), metric("bytes"),
                f"{statistics.median(total)/1000:.4f}", f"{max(total)/1000:.3f}"]
    ready = [r["readyUs"] for r in rows]
    return [metric("opens"), metric("describe"), metric("manifests"), metric("metadataBytes"),
            metric("tools"), f"{statistics.median(ready)/1000:.4f}",
            f"{statistics.median(total)/1000:.4f}", f"{max(total)/1000:.3f}"]


def table(old, new):
    yield "| 应用数 | 工作量 | 打开 | 描述 | 清单 | 元数据 B | 可用工具 | 准备 p50 ms | 总时长 p50 ms | 总时长 p95 ms |"
    yield "|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|"
    for size in SIZES:
        for mode, label in MODES.items():
            a, b = [summarize([r for r in sample if r["size"] == size and r["mode"] == mode])
                    for sample in (old, new)]
            pairs = [f"{x} → {y}" if x != y else x for x, y in zip(a, b)]
            yield f"| {size} | {label} | " + " | ".join(pairs) + " |"


def demand_table(rows):
    yield "| 场景 | 准备应用数 | 模型调用 | 工具定义数 | 请求合计 B | 总时长 p50 ms | 总时长 p95 ms |"
    yield "|---|---:|---:|---:|---:|---:|---:|"
    for case, label in CASES.items():
        a, b = [summarize([dict(r, apps=len(r["apps"].split(",")) if r["apps"] else 0)
                           for r in rows if r["case"] == case and r["targeted"] == mode])
                for mode in ("false", "true")]
        pairs = [f"{x} → {y}" if x != y else x for x, y in zip(a, b)]
        yield f"| {label} | " + " | ".join(pairs) + " |"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--archive", type=Path, help="Directory for the sanitized sample tables")
    parser.add_argument("--demand", type=Path, help="Optional DemandPayloadTest XML or TSV")
    args = parser.parse_args()
    old, new = samples(args.before), samples(args.after)
    if old == new:
        raise ValueError("Identical runs. Check that both Gradle executions actually produced new reports.")
    demand = demand_samples(args.demand) if args.demand else None
    if args.archive:
        args.archive.mkdir(parents=True, exist_ok=True)
        archive(args.archive / "scale-before.tsv", old)
        archive(args.archive / "scale-after.tsv", new)
        if demand:
            archive(args.archive / "scale-demand.tsv", demand)
    print("\n".join(table(old, new)))
    if demand:
        print()
        print("\n".join(demand_table(demand)))


if __name__ == "__main__":
    main()
