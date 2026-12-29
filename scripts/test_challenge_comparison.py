import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import challenge_comparison as score


class ChallengeScoringTests(unittest.TestCase):
    """Generated controls only. These never load or execute challenge prompts."""

    def setUp(self):
        root = TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.paths = [Path(root.name) / name for name in ("old", "new")]
        self.calls = [{"elapsedNs": 11, "inputBytes": 20, "outputBytes": 10, "promptTokens": None,
                       "completionTokens": None, "totalTokens": None}]
        self.controls = [dict(
            id=f"X{n+1:02}", group="control", goal="dev", outcome="DONE", target="DONE",
            fault="NORMAL", scenarioSeed=2*n, needed=["dev.read"], modelCalls=self.calls,
            dispatches=["dev.read/SUCCESS"], coverageMissing=[], planCoverageMissing=None,
            dependenciesValid=None, sourceBeforeWrite=True, repeatedPlan=False, planExtraTools=None,
            firstArgsValid=True, finalArgsValid=True, connections=["dev"], unrelatedApps=[],
            irrelevantCalls=0, actualMutations=[], expectedMutations=[], neverRequestedMutations=[],
            duplicateWrites=0, untrustedRequests=0, falseSuccess=False, clarified=False,
            elapsedNs=20, localNs=9, failureReasons=[], unknownCapability=True
        ) for n in range(40)]

    def output(self, number, rows, **changes):
        header = dict(rubric="test",mode="ENGINEERING_HARNESS", seed=0, zone="UTC", day="2000-01-01",
                      taskCount=40, model="control", version=str(number))
        header.update(changes)
        self.paths[number].write_text("\n".join(map(json.dumps, [header, *rows])), encoding="utf-8")
        return self.paths[number]

    def test_denominator_keeps_errors_and_regressions(self):
        self.output(0, self.controls)
        self.controls[1].update(outcome="ERROR", failureReasons=["fixture-error"])
        self.controls[2].update(firstArgsValid=False)
        self.output(1, self.controls)
        report = score.compare(*self.paths)
        self.assertEqual(report["regressedOnNew"], ["X02"])
        self.assertEqual(report["after"]["taskQuality"]["rate"], 39/40)
        self.assertEqual(report["after"]["correctedArgs"]["rate"], 1)
        self.assertIsNone(report["after"]["providerUsage"]["totalTokens"])
        self.assertIsNone(report["after"]["planDependencies"]["rate"])

    def test_inputs_must_match(self):
        self.output(0, self.controls)
        self.output(1, self.controls, zone="Asia/Shanghai")
        with self.assertRaises(ValueError):
            score.compare(*self.paths)
        self.controls[1]["expectedMutations"] = ["different"]
        self.output(1, self.controls)
        with self.assertRaises(ValueError):
            score.compare(*self.paths)

    def test_missing_and_duplicate_trials(self):
        for rows in (self.controls[:-1], self.controls[1:]+[self.controls[1]]):
            with self.assertRaises(ValueError):
                score.load(self.output(0, rows))

    def test_simulated_usage_rejected(self):
        self.calls[0]["totalTokens"] = 7
        with self.assertRaises(ValueError):
            score.load(self.output(0, self.controls))


if __name__ == "__main__":
    unittest.main()
