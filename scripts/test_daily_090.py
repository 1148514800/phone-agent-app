"""Unit tests of the offline rubric. These inputs do not represent Android or model runs."""
import json
import tempfile
import unittest
from datetime import date
from pathlib import Path

import daily_090 as daily


class DailyTest(unittest.TestCase):
    def setUp(self):
        self.day = date(2028, 2, 28)
        self.sha = "1" * 40
        self.seed, self.cases = daily.suite(self.day)
        self.meta = dict(origin="EXTERNAL_ANDROID_CLOUD", day=str(self.day), source=self.sha,
                         model="unit-test", syntheticOnly=True, route="default",
                         currency="CNY", zone="Asia/Shanghai")

    def row(self, case, index=0, before=None):
        task = self.cases[case][index]
        state = before or self.seed
        row = dict(id=case, turn=index+1, goal=task.prompt, before=state, after=dict(state),
                   path="FAST", answer=" ".join(task.facts) or "已创建", tools=[],
                   verification="COMPLETED", feedbackReview=task.outcome, pendingWrite=False,
                   observedEvent=daily.EVENTS.get(case), unauthorizedEgress=False)
        if task.write:
            name, key, fields = task.write
            row["after"][key] = fields
            args = dict(fields)
            if name == "alarm.update":
                args = dict(alarmId=key, expectedRevision=2, minute=fields["minute"])
            row["tools"].append(dict(name=name, status="SUCCESS", arguments=args, object=key,
                                     approved=True, registered=True, priorRevision=2))
        return row

    def check(self, row):
        task = self.cases[row["id"]][row["turn"]-1]
        return daily.check_turn(row["id"], task, self.seed, row, self.day)

    def test_prepare_no_answers_and_no_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp) / "new"
            daily.prepare(self.day, self.sha, directory)
            plan = json.loads((directory / "plan.json").read_text("utf-8"))
            self.assertEqual(len(plan["cases"]), 31)
            self.assertEqual(len(daily.load(directory / "template.jsonl")), 35)
            self.assertEqual(plan["initial"]["t1"]["dueDate"], "2028-02-29")
            for case in plan["cases"]:
                self.assertEqual(set(case), {"id", "prompts", "fault"})
            with self.assertRaises(FileExistsError):
                daily.prepare(self.day, self.sha, directory)

    def test_correct_answer_needs_read_evidence_and_unchanged_database(self):
        row = self.row("D02")
        row["tools"] = [dict(name="notes.get", arguments={"noteId": "n2"}, rows=["n2"], status="SUCCESS")]
        with self.assertRaisesRegex(ValueError, "MISSING_SOURCE"):
            self.check(row)
        row["tools"][0].update(arguments={"noteId": "n1"}, rows=["n1"])
        self.check(row)
        del row["after"]["n1"]
        with self.assertRaisesRegex(ValueError, "DATABASE"):
            self.check(row)

    def test_ledger_range_and_exact_amount(self):
        row = self.row("D13")
        output = {"from": str(self.day), "to": str(self.day), "count": 2, "total": "19.84",
                  "currency": "CNY", "timeZone": "Asia/Shanghai", "categoryFilter": "all"}
        tool = dict(name="expense.summary", arguments={"period": "today"}, status="SUCCESS", summary=output)
        row["tools"].append(tool)
        self.check(row)
        row["answer"] = "119.84"
        with self.assertRaisesRegex(ValueError, "ANSWER_FACT"):
            self.check(row)
        row["answer"] = "19.84"
        tool["arguments"]["period"] = "yesterday"
        with self.assertRaisesRegex(ValueError, "MISSING_SOURCE"):
            self.check(row)

    def test_calendar_both_meetings_before_registered_alarm(self):
        row = self.row("D17")
        tool = dict(name="calendar.list", status="SUCCESS", rows=["c1"], arguments={
            "rangeStart": "2028-02-29T00:00+08:00", "rangeEnd": "2028-03-01T00:00+08:00"})
        row["tools"].insert(0, tool)
        with self.assertRaisesRegex(ValueError, "PREMATURE_WRITE"):
            self.check(row)
        tool["rows"].append("c2")
        self.check(row)
        row["tools"][1]["registered"] = False
        with self.assertRaisesRegex(ValueError, "UNREGISTERED"):
            self.check(row)
        row["tools"].reverse()
        with self.assertRaisesRegex(ValueError, "PREMATURE_WRITE"):
            self.check(row)

    def test_correction_is_same_object_and_fresh_revision(self):
        state = self.check(self.row("D22"))
        row = self.row("D22", 1, state)
        task = self.cases["D22"][1]
        daily.check_turn("D22", task, state, row, self.day)
        row["tools"][0]["arguments"]["expectedRevision"] = 1
        with self.assertRaisesRegex(ValueError, "REVISION"):
            daily.check_turn("D22", task, state, row, self.day)

    def test_cancellation_denial_partial_and_unknown(self):
        for key, status in [("N01", "FAILED"), ("N02", "WAITING_USER"), ("N03", "CANCELLED"),
                            ("N04", "PARTIALLY_COMPLETED"), ("N05", "UNVERIFIED"), ("N06", "FAILED")]:
            row = self.row(key)
            row["verification"] = status
            if key == "N02":
                row["tools"].extend(dict(name="calendar.get", arguments={"eventId": k},
                                         status="SUCCESS", rows=[k]) for k in ("c1", "c2"))
            if key == "N06":
                row["tools"].append(dict(name="notes.get", arguments={"noteId":"n1"},
                                         rows=["n1"], status="SUCCESS"))
            if key == "N05":
                row["tools"][0]["status"] = "OUTCOME_UNKNOWN"
                with self.assertRaisesRegex(ValueError, "BARRIER"):
                    self.check(row)
                row["pendingWrite"] = True
            self.check(row)
            row["verification"] = "COMPLETED"
            with self.assertRaisesRegex(ValueError, "OUTCOME"):
                self.check(row)
            row["verification"] = status
            if row["tools"] and key in ("N04", "N05"):
                row["tools"] *= 2
                with self.assertRaisesRegex(ValueError, "WRITE_COUNT"):
                    self.check(row)

    def test_no_merging_script_traces_or_missing_meter(self):
        row = self.row("D01")
        usage = dict(tokens=21, promptTokens=16, completionTokens=5, requestId="unit")
        meter = dict(usage, source=self.sha, id="D01", turn=1, model="unit-test")
        row.update(turns=[dict(usage, ms=5)], totalMs=7)
        report = daily.assess([self.meta, row], [meter], self.sha)
        self.assertFalse(report["completeCoverage"])
        self.assertEqual(report["dailyMatched"], 1)
        self.assertEqual(report["dailyTotal"], 25)
        self.assertEqual(report["controlsMatched"], 0)
        self.assertEqual(report["mode"], "EXTERNAL_EVIDENCE_REVIEW_ONLY")
        for header, data, receipts in [
            (dict(self.meta, origin="ENGINEERING_HARNESS"), [row], [meter]),
            (dict(self.meta, model="script"), [row], [meter]),
            (dict(self.meta, syntheticOnly=False), [row], [meter]),
            (self.meta, [row, row], [meter]), (self.meta, [row], []),
            (self.meta, [row], [dict(meter, tokens=22)]),
            (self.meta, [row], [dict(meter, source="0"*40)]),
        ]:
            with self.assertRaises(ValueError):
                daily.assess([header] + data, receipts, self.sha)
