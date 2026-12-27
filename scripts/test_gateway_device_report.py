import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from gateway_device_report import PREFIX, read_rows, summarize


class GatewayDeviceReportTest(unittest.TestCase):
    failed = dict(version="0.6.0", round=1, catalogMs=1, targetMs=12, connected=0, alarm=False,
                  all=5, boundAtCatalog=0, singleMs=12, totalMs=23, cpuMs=3, heapBytes=123)
    second = dict(failed, round=2, connected=1, alarm=True, targetMs=2, read0=False,
                  read1=True, read0Ms=5, read1Ms=5)

    def parse(self, *rows):
        with TemporaryDirectory() as folder:
            file = Path(folder) / "adb.txt"
            file.write_text("".join("INSTRUMENTATION_STATUS: stream=" + PREFIX + json.dumps(r) + "\n"
                                    for r in rows), encoding="utf-16")
            return read_rows(file, 2)

    def test_read_slots_are_not_receipts(self):
        result = summarize(self.parse(self.failed, self.second))
        self.assertEqual((4, 2, 1, 0), tuple(result[k] for k in
                         ("scheduledReadSlots", "observedReadResults", "validReadResults", "twoReadsComplete")))
        self.assertEqual(7, result["observedMetrics"]["targetMs"]["p50"])
        self.assertEqual(2, result["successOnly"]["targetMs"]["p50"])
        self.assertIsNone(result["successOnly"]["singleMs"]["p95"])

    def test_rejects_incomplete_mixed_and_duplicate_samples(self):
        for tail in ((), (self.failed,), (dict(self.second, version="0.5.5"),),
                     (dict(self.second, alarm=False),), (dict(self.second, read0="false"),)):
            with self.assertRaises(ValueError):
                self.parse(self.failed, *tail)

    def test_current_version_keeps_failed_targets_and_requires_binding_count(self):
        first, second = (dict(row, version="0.6.1") for row in (self.failed, self.second))
        self.assertEqual(1, summarize(self.parse(first, second))["targetConnected"])
        del first["boundAtCatalog"]
        with self.assertRaises(ValueError):
            self.parse(first, second)

    def test_failed_attempt_kept_without_private_error(self):
        rows = self.parse(dict(version="0.6.0", round=1, error="test message", body="private"), self.second)
        self.assertEqual(dict(version="0.6.0", round=1, error="exception"), rows[0])
        self.assertEqual(2, summarize(rows)["rounds"])
