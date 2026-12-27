import unittest
from unittest.mock import patch

from gateway_scenario_report import compare, describe, load_round


class GatewayScenarioReportTest(unittest.TestCase):
    baseline = {1: dict(scenario=1, status="PASS", elapsedMs=10, calls=2, duplicate=False),
                2: dict(scenario=2, status="PASS", elapsedMs=20, calls=2)}

    def test_pairs_only_matching_successes_and_keeps_missing(self):
        run = compare(self.baseline, {
            1: dict(self.baseline[1], elapsedMs=13),
            2: dict(self.baseline[2], status="FAIL"),
            4: dict(scenario=4, status="INTERRUPTED")
        })
        self.assertEqual({"PASS": 1, "FAIL": 1, "INTERRUPTED": 1}, run["simple"]["status"])
        self.assertEqual([3], run["simple"]["unstarted"])
        self.assertEqual(2, run["simple"]["runtimeMs"]["n"])
        self.assertEqual({"yes": 0, "observed": 1}, run["simple"]["evidence"]["duplicate"])
        self.assertEqual([1], run["matchedSuccess"]["simple"]["scenarios"])
        self.assertEqual(13, run["matchedSuccess"]["simple"]["currentMs"]["p95"])
        self.assertIsNone(run["matchedSuccess"]["complex"]["currentMs"]["p95"])

    def test_deliberate_reply_loss_kept_separate(self):
        records = {i: dict(scenario=i, status="FAIL", elapsedMs=5, calls=1, trace=[dict(status="OUTCOME_UNKNOWN")])
                   for i in (1, 22)}
        result = describe(records, set(records))
        self.assertEqual([1], result["unknownOutside22"])
        self.assertEqual(2, result["toolStatuses"]["OUTCOME_UNKNOWN"])

    def test_do_not_collapse_repeated_attempts(self):
        with patch("gateway_scenario_report.read_log", return_value=([], self.baseline)):
            with self.assertRaises(ValueError):
                load_round(["one", "two"])
