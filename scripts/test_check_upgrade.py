"""The device transport is replaced before any command can run."""
from contextlib import redirect_stdout
from copy import deepcopy
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import check_upgrade as u

HISTORY = Path(__file__).resolve().parents[1] / "docs/evidence/paos-0.8.5/apk-verification.json"
REV, CERT, ROWS = u.manifest(HISTORY)
TOOLS = Path("fixture/build-tools/34.0.0")
OTHER = "c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df"


class UpgradeChecks(unittest.TestCase):
    def setUp(self):
        # Every test, including authorization errors, runs without SDK or device access.
        trap = patch.object(u.subprocess, "run", side_effect=AssertionError("real subprocess forbidden"))
        trap.start()
        self.addCleanup(trap.stop)
        self.row = dict(ROWS[u.EXPENSE], minSdk=26, abis=["arm64-v8a"])

    def test_archive_missing_duplicate_foreign_or_untrusted(self):
        data = json.loads(HISTORY.read_text(encoding="utf-8"))
        for mutate in [lambda d: d["packages"].pop(),
                       lambda d: d["packages"].append(d["packages"][0]),
                       lambda d: d.update(entryPilot=True),
                       lambda d: d["packages"][0].update(package="com.paos.fake"),
                       lambda d: d["packages"][0].update(signer=OTHER),
                       lambda d: d["packages"][0].update(buildConfigCert=OTHER),
                       lambda d: d["packages"][0].update(file="../outside.apk"),
                       lambda d: d["packages"][0].update(file="PAOS-PILOT.apk")]:
            case = deepcopy(data)
            mutate(case)
            with self.subTest(change=mutate), patch.object(Path, "read_text", return_value=json.dumps(case)):
                with self.assertRaises(u.Blocked):
                    u.manifest(HISTORY)

    def test_hash_and_exact_set_must_match_before_verification(self):
        with TemporaryDirectory() as temp:
            root = Path(temp)
            (root / HISTORY.name).write_bytes(HISTORY.read_bytes())
            with self.assertRaisesRegex(u.Blocked, "SOURCE_OR_SIGNER"):
                u.verify_suite(root, REV, OTHER, TOOLS)
            with self.assertRaisesRegex(u.Blocked, "SOURCE_OR_SIGNER"):
                u.verify_suite(root, "f" * 40, CERT, TOOLS)
            with self.assertRaisesRegex(u.Blocked, "UNEXPECTED_APK_SET"):
                u.verify_suite(root, REV, CERT, TOOLS)
            for r in ROWS.values():
                (root / r["file"]).touch()
            with (root / ROWS[u.PACKAGES[0]]["file"]).open("wb") as stub:
                stub.truncate(ROWS[u.PACKAGES[0]]["bytes"])
            with self.assertRaisesRegex(u.Blocked, "APK_HASH_MISMATCH"):
                u.verify_suite(root, REV, CERT, TOOLS)

    def inspect(self, *, extra="", package=u.EXPENSE, pilot="false", pin=CERT):
        sig = f"Verified using v2 (APK Signature Scheme v2): true\nSigner #1 certificate SHA-256 digest: {CERT}\n"
        info = f"package: name='{package}' versionCode='6' versionName='0.1.5'\nsdkVersion:'26'"
        fields = dict(VERSION_CODE="6", APPLICATION_ID='"com.paos.expense"', ENTRY_PILOT=pilot,
                      PAOS_CERT_SHA256=f'"{pin}"', VERSION_NAME='"0.1.5"')
        with patch.object(u, "run", side_effect=[sig + extra, info]), patch.object(u, "build_fields", return_value=fields):
            return u.inspect_apk(TOOLS, Path("PAOS-Expense-0.1.5.apk"), u.EXPENSE, CERT)

    def test_same_package_version_and_cert_do_not_authorize_pilot(self):
        self.assertFalse(self.inspect()["entryPilot"])
        for pilot in ["true", None]:
            with self.assertRaisesRegex(u.Blocked, "PILOT_OR_UNVERIFIED"):
                self.inspect(pilot=pilot)

    def test_multiple_signers_wrong_pin_and_wrong_package(self):
        for change in [dict(extra=f"Signer #2 certificate SHA-256 digest: {OTHER}\n"),
                       dict(pin=OTHER), dict(package="com.paos.todo")]:
            with self.subTest(change=change), self.assertRaises(u.Blocked):
                self.inspect(**change)

    def test_unauthorized_or_unspecified_device_never_runs_a_command(self):
        with patch.object(u, "run") as run:
            for serial, allowed in [("", True), ("phone", False), ("-d", True), ("host:123", True)]:
                with self.assertRaisesRegex(u.Blocked, "CONSENT"):
                    u.device_check(serial, allowed, TOOLS, ROWS)
            run.assert_not_called()

    def test_archive_alone_never_implies_any_device_was_checked(self):
        args = ["check", "--suite", ".", "--source", REV, "--build-tools", ".", "--reference", str(HISTORY)]
        out = io.StringIO()
        with patch("sys.argv", args), patch.object(u, "verify_suite", return_value=ROWS), \
                patch.object(u, "device_check") as check, redirect_stdout(out):
            self.assertEqual(0, u.main())
            check.assert_not_called()
        self.assertEqual("BLOCKED_NOT_CHECKED", json.loads(out.getvalue())["device"]["status"])

    def probe(self, previous, *, sdk="35", abi="arm64-v8a", split=False, replaced=False):
        path = "package:/data/app/~~A==/com.paos.expense-b==/base.apk"
        inventory = "package:com.paos.expense" if previous else ""
        scripted = ["0", sdk, abi, "OS4.0.5.0", inventory]
        if previous:
            scripted += [path + ("\npackage:/data/app/S/split.apk" if split else ""),
                         "", path.replace("A", "B") if replaced else path]
        with patch.object(u, "run", side_effect=scripted + ["0", inventory]) as run, \
                patch.object(u, "inspect_apk", return_value=previous):
            out = u.device_check("SIMULATED", True, TOOLS, {u.EXPENSE: self.row})
        for call in run.call_args_list:
            self.assertEqual(("-s", "SIMULATED"), call.args[1:3])
            self.assertIn(call.args[3:5], [("shell", "getprop"), ("shell", "am"), ("shell", "pm"),
                                         ("pull", path[8:])])
        self.assertNotIn("SIMULATED", json.dumps(out))
        self.assertNotIn("/data/app/", json.dumps(out))
        return out["packages"][u.EXPENSE]["result"]

    def test_owner_absence_and_signed_update_are_distinct(self):
        self.assertEqual("NOT_LISTED_FOR_OWNER", self.probe(None))
        self.assertEqual("SAME_VERSION", self.probe(self.row))
        self.assertEqual("SAME_SIGNER_HIGHER_CODE", self.probe(dict(self.row, code=5, version="0.1.4")))

    def test_installed_signer_newer_code_or_platform_block_upgrade(self):
        self.assertEqual("BLOCKED_SIGNER", self.probe(dict(self.row, signer=OTHER)))
        self.assertEqual("BLOCKED_DOWNGRADE", self.probe(dict(self.row, code=7)))
        self.assertEqual("BLOCKED_VERSION_CONFLICT", self.probe(dict(self.row, version="1.0.0")))
        self.assertEqual("BLOCKED_PLATFORM", self.probe(self.row, sdk="25"))
        self.assertEqual("BLOCKED_PLATFORM", self.probe(self.row, abi="x86"))

    def test_split_and_changed_apks_stop_check(self):
        with self.assertRaisesRegex(u.Blocked, "SPLIT"):
            self.probe(self.row, split=True)
        with self.assertRaisesRegex(u.Blocked, "PACKAGE_CHANGED"):
            self.probe(self.row, replaced=True)
