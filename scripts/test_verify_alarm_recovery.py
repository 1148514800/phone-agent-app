"""Offline fixture checks. No device, system service, audio or user is involved."""
import json
from types import SimpleNamespace
import unittest

from verify_alarm_recovery import ROOT, verify_snapshot


class RecoveryEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.row = dict(alarmId="sample", triggerMs=100_000, receivedMs=100_100,
                        playerStartedMs=100_260, state="COMPLETED", lastOutcome="COMPLETED", completed=True)
        self.device = SimpleNamespace(fixture=lambda report, phase: self.row)
        self.observed = dict(mode="reclaim", alarmId="sample", scheduledMs=100_000,
                             oldPid=100, deliveryPid=101, processGone=True, registeredAfterExit=True,
                             backgroundVerified=True, goneObservedMs=10_000, preDeliveryCheckMs=80_000,
                             isForeground=True, ringServiceObserved=True, foregroundObservedMs=100_200,
                             activePlayerObservedMs=100_280, playbackStarted=True, controlPlayerObservedMs=100_310,
                             dismissRequestedMs=100_330, completionObservedMs=100_460, releaseObservedMs=100_510)

    def test_independent_audio_observation_and_persistent_completion(self):
        verify_snapshot(self.device, self.observed)
        self.assertEqual(100, self.observed["receiveOffsetMs"])
        self.assertEqual(260, self.observed["playerStartOffsetMs"])
        self.assertEqual(180, self.observed["releaseAfterDismissMs"])

    def test_no_cold_claim_on_missing_or_contradictory_evidence(self):
        for field in self.observed:
            if field == "mode":
                continue
            partial = self.observed.copy()
            del partial[field]
            with self.subTest(field=field), self.assertRaises(RuntimeError):
                verify_snapshot(self.device, partial)
        for field, value in dict(deliveryPid=100, processGone=False, isForeground="false",
                                 preDeliveryCheckMs=100_001, foregroundObservedMs=100_290,
                                 activePlayerObservedMs=100_320, playbackStarted=1,
                                 controlPlayerObservedMs=100_350, dismissRequestedMs=100_230,
                                 completionObservedMs=100_299, releaseObservedMs=100_450).items():
            with self.subTest(field=field), self.assertRaises(RuntimeError):
                verify_snapshot(self.device, dict(self.observed, **{field: value}))

    def test_other_occurrence_timeout_and_vibration_do_not_count(self):
        for field, value in dict(alarmId="other", triggerMs=99_999, receivedMs=99_999, playerStartedMs=100_400,
                                 completed=False, state="MISSED", lastOutcome="VIBRATION_ONLY").items():
            with self.subTest(field=field), self.assertRaises(RuntimeError):
                wrong = SimpleNamespace(fixture=lambda report, phase: dict(self.row, **{field: value}))
                verify_snapshot(wrong, self.observed.copy())

    def test_readback_cannot_supply_missing_control_or_audio_observation(self):
        for mode in ("kill", "replace", "replace-kill", "reclaim"):
            for field in ("controlPlayerObservedMs", "dismissRequestedMs", "releaseObservedMs"):
                partial = dict(self.observed, mode=mode)
                spoofed = dict(self.row, **{field: partial.pop(field)})
                with self.subTest(mode=mode, field=field), self.assertRaises(RuntimeError):
                    verify_snapshot(SimpleNamespace(fixture=lambda report, phase: spoofed), partial)

    def test_archived_reclaims_still_lack_a_confirmed_dismissal(self):
        # Re-read the committed attempts individually. A later marker from another run must not fill a gap.
        for number in (3, 4, 6):
            path = ROOT / "docs/evidence/alarm-0.1.2" / f"recover{number}.json"
            rows = json.loads(path.read_text("utf-8"))
            self.assertEqual("FAIL", rows[-1]["result"])
            stage = [r for r in rows if r.get("stage") == "reclaim"][-1]
            self.assertTrue(stage["registeredAfterExit"] and stage["processGone"])
            self.assertEqual(number >= 4, stage.get("isForeground") is True)
            self.assertEqual(number == 6, "activePlayerObservedMs" in stage)
            self.assertNotIn("dismissRequestedMs", stage)
            # Even a hypothetical successful DB readback could not prove this runtime outcome.
            synthetic = dict(self.row, alarmId=stage["alarmId"], triggerMs=stage["scheduledMs"])
            with self.assertRaisesRegex(RuntimeError, "controlPlayerObservedMs"):
                verify_snapshot(SimpleNamespace(fixture=lambda report, phase: synthetic),
                                dict(stage, mode="reclaim"))
