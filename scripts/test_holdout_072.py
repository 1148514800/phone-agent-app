"""Synthetic comparator controls only. No held-out prompts or Android access."""
import copy
import json
import tempfile
import unittest
from pathlib import Path

from holdout_072 import compare


class HoldoutComparisonTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.before = Path(self.directory.name) / "before.jsonl"
        self.after = Path(self.directory.name) / "after.jsonl"
        self.header = dict(version="a", count=32, mode="ENGINEERING_HARNESS",
                           rubric="heldout-072-v1", seed=22, model="probe", zone="UTC", budget="1")
        control = dict(outcome="DONE", feedback=True, mutations=[], duplicates=0, unapproved=0,
                       dispatches=[], connections=[], failures=[], extras=0, falseSuccess=False,
                       missing=[], clarified=False, resumed=False, elapsedNs=2, localNs=1, modelCalls=[])
        self.rows = [
            dict(id=f"R{i+1:02d}", result=copy.deepcopy(control),
                 oracle=dict(goal=f"control-{i}", scenarioSeed=22+2*i, required=[], target="DONE",
                             group="control", fault="NORMAL", unfamiliar=False))
            for i in range(32)
        ]
        self.save(self.before)
        self.header["version"] = "b"

    def save(self, path):
        path.write_text("\n".join(json.dumps(item) for item in [self.header, *self.rows]), encoding="utf-8")

    def test_preserves_exception_as_first_failure(self):
        self.rows[1]["result"] = dict(outcome="ERROR", failures=["TestError"])
        self.save(self.after)
        report = compare(self.before, self.after)
        self.assertEqual(report["regressed"], ["R02"])
        self.assertEqual(report["after"]["strict"]["count"], 31)
        self.assertEqual(report["after"]["instrumented"], 31)
        self.assertIsNone(report["after"]["providerUsage"]["totalTokens"])

    def test_reject_mismatches(self):
        for changed in ("budget", "mode", "model", "zone"):
            with self.subTest(changed=changed):
                header = self.header.copy()
                self.header[changed] = "different"
                self.save(self.after)
                with self.assertRaises(ValueError):
                    compare(self.before, self.after)
                self.header = header
        self.rows[0]["oracle"]["goal"] = "replacement"
        self.save(self.after)
        with self.assertRaises(ValueError):
            compare(self.before, self.after)

    def test_no_missing_or_reordered_rows(self):
        self.rows.reverse()
        self.save(self.after)
        with self.assertRaises(ValueError):
            compare(self.before, self.after)
        self.rows.pop()
        self.save(self.after)
        with self.assertRaises(ValueError):
            compare(self.before, self.after)

    def test_no_fake_usage_or_pass_despite_authorization_error(self):
        row = self.rows[0]["result"]
        row["modelCalls"] = [dict(promptTokens=1, completionTokens=2, totalTokens=3)]
        self.save(self.after)
        with self.assertRaises(ValueError):
            compare(self.before, self.after)
        row["modelCalls"] = []
        row["unapproved"] = 1
        self.save(self.after)
        with self.assertRaises(ValueError):
            compare(self.before, self.after)
