import csv
import json
import subprocess
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from task_comparison import COUNTS, FIELDS, distribution, expected, measure, summarize, validate


def fixture():
    rows = []
    for name, warm, n in expected(1):
        values = dict.fromkeys(COUNTS, 1)
        values.update(case=name, warm=warm, round=n, route="SLOW" if name == "three" else "FAST",
                      calls=3 if name == "three" else int(name not in ("chat", "translate", "summarize")),
                      approvals=int(name in ("write", "wide")), status="OK", block=1, version="control", position=1)
        rows.append(values)
    return rows


class TaskComparisonTests(unittest.TestCase):
    def test_requires_complete_pairs(self):
        rows = fixture()
        validate(rows, 1)
        for broken in (rows[1:], rows + [rows[0]], rows[1:] + [rows[1]],
                       rows[1:] + [dict(rows[0], approvals=5)]):
            with self.assertRaises(ValueError):
                validate(broken, 1)

    def test_failure_is_not_speedup(self):
        rows = fixture()
        rows[0].update(us=0, status="FAILED")
        with TemporaryDirectory() as folder:
            p = Path(folder) / "samples.tsv"
            with p.open("w", newline="") as file:
                writer = csv.DictWriter(file, FIELDS, delimiter="\t")
                writer.writeheader()
                writer.writerows(rows)
            report = summarize(p, 1)
            result, = [v for v in report.values() if v["first"] == "FAILED"]
            self.assertEqual(1, result["observed"])
            self.assertEqual(0, result["passed"])
            self.assertIsNone(result["ok"]["us"])
            self.assertEqual([0, 0, 0], result["allUs"])

    def test_percentile(self):
        self.assertEqual([10.5, 19, 20], distribution(range(1, 21)))

    def test_partial_run_preserved_and_rejected(self):
        row = {k: v for k, v in fixture()[0].items() if k not in ("version", "block", "position")}
        partial = ("PAOS_TASK " + json.dumps(row) + "\nPAOS_TASK {").encode()
        error = subprocess.TimeoutExpired("java", 240, output=partial)
        with TemporaryDirectory() as folder, patch("subprocess.run", side_effect=error), patch("builtins.print"):
            path = Path(folder) / "incomplete.tsv"
            with self.assertRaises(ValueError):
                measure([Path(__file__)], 1, path)
            self.assertEqual(2, len(path.read_text().splitlines()))
            with self.assertRaises(ValueError):
                summarize(path, 1)
