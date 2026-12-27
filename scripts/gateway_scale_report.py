#!/usr/bin/env python3
"""Compare GatewayScaleTest XML or its compact, path-free TSV archives."""
import argparse
import csv
import json
from pathlib import Path
import statistics
import xml.etree.ElementTree as ET

SIZES = (6, 20, 50)
MODES = {"single": "单应用", "warm": "热复用", "three": "三应用", "degraded": "无关故障", "full": "全量"}
FIELDS = "size round mode scans opens describe manifests metadataBytes tools calls active readyUs callUs totalUs".split()


def samples(path):
    if path.suffix == ".xml":
        root = ET.parse(path).getroot()
        if root.get("name") != "com.paos.gateway.GatewayScaleTest" or any(
            int(root.get(k, "0")) for k in ("errors", "failures", "skipped")
        ):
            raise ValueError(f"{path}: not a passing GatewayScaleTest suite")
        lines = (root.findtext("system-out") or "").splitlines()
        rows = [json.loads(s[len("PAOS_SCALE "):]) for s in lines if s.startswith("PAOS_SCALE ")]
    else:
        with path.open(encoding="utf-8", newline="") as source:
            rows = [{k: v if k == "mode" else int(v) for k, v in row.items()}
                    for row in csv.DictReader(source, delimiter="\t")]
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


def archive(path, rows):
    with path.open("w", encoding="utf-8", newline="") as target:
        writer = csv.DictWriter(target, fieldnames=FIELDS, delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def summarize(rows):
    def metric(key):
        values = [row[key] for row in rows]
        return str(values[0]) if min(values) == max(values) else f"{min(values)}–{max(values)}"

    # Nearest-rank p95 for ten observations is the maximum. No outlier removal.
    total = [r["totalUs"] for r in rows]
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--archive", type=Path, help="Directory for the two sanitized sample tables")
    args = parser.parse_args()
    old, new = samples(args.before), samples(args.after)
    if args.archive:
        args.archive.mkdir(parents=True, exist_ok=True)
        archive(args.archive / "scale-before.tsv", old)
        archive(args.archive / "scale-after.tsv", new)
    print("\n".join(table(old, new)))


if __name__ == "__main__":
    main()
