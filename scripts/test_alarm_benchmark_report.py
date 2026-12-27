"""Tests for aggregation only. These synthetic input rows are never used as device evidence."""
import json
from pathlib import Path
import tempfile
import unittest

import alarm_benchmark_report as report


class ReportTest(unittest.TestCase):
    def parse(self, *lines):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "run.log"
            path.write_text("\n".join(lines), encoding="utf-16")
            return report.read_log(path)

    def row(self, number, **overrides):
        data = dict(scenario=number, model="script", device="emulator", status="PASS",
                    expected="SCHEDULED", calls=2, tokens=None, elapsedMs=14,
                    verifiedMs=25, suiteMs=30, registered=True, accurate=True, duplicate=False,
                    timeAccurate=True, wrongWrite=False, falseSuccess=None, clarified=None)
        return report.PREFIX + json.dumps(dict(data, **overrides))

    def test_later_success_cannot_erase_failure_or_change_its_measurements(self):
        first = self.parse(self.row(1, status="FAIL", accurate=False, wrongWrite=True, probe="REFUSED"))
        last = self.parse(self.row(1))
        rendered = report.render([first, last])
        self.assertIn("1 | 明早七点叫我起床 | FAIL | PASS", rendered)
        self.assertIn("错误闹钟写入率，基础场景 | 1/1 (100.0%) | 0/1 (0.0%)", rendered)
        self.assertIn("1 | 1 | REFUSED", rendered)
        self.assertIn("Token 消耗 | — | —", rendered)

    def test_interrupt_cannot_disappear_or_be_counted_as_zero_duration(self):
        interrupted = self.parse("PAOS_ALARM_START 1 SCHEDULED")
        rendered = report.render([interrupted, self.parse(self.row(1))])
        self.assertIn("1 | 明早七点叫我起床 | INTERRUPTED | PASS", rendered)
        self.assertIn("请求至独立核验总耗时 / 中位数，毫秒 | — | 25 / 25", rendered)

    def test_rescan_cannot_contribute_to_initial_rate(self):
        def scan(number, apps):
            return "PAOS_ALARM_DISCOVERY " + json.dumps(dict(
                device="emulator", connected=sorted(apps), attempt=number, elapsedMs=12))
        run = self.parse(scan(1, report.PEERS - {"paos.notes"}), scan(2, report.PEERS), self.row(1))
        rendered = report.render([run])
        self.assertIn("5/6 (83.3%)", rendered)
        self.assertIn("0/1 (0.0%)", rendered)
        with self.assertRaises(ValueError):
            self.parse(scan(1, ["paos.notes", "paos.notes"]))

    def test_no_duplicate_in_one_run_or_false_passes(self):
        for data in [[self.row(1), self.row(1)], [self.row(1, timeAccurate=False)],
                     [self.row(25, wrongWrite=None)], [self.row(28, calls=0)],
                     [self.row(1, device="phone")], [self.row(1, model="cloud")],
                     [self.row(16)], [self.row(20, expected="NOTIFICATIONS_DISABLED", registered=False)]]:
            with self.assertRaises(ValueError):
                self.parse(*data)


if __name__ == "__main__":
    unittest.main()
