import unittest

import verify_signing


CERT_A = "c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df"
CERT_B = "724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91"


class VerifySigningTest(unittest.TestCase):
    def test_official_release_signer_cannot_be_silently_omitted(self):
        rows = [{"official": True, "signerCertSha256": CERT_A},
                {"official": False, "signerCertSha256": CERT_B}]
        self.assertEqual(CERT_A, verify_signing.reference_signer({"apks": rows}))
        self.assertEqual(CERT_B, verify_signing.reference_signer({"signer": CERT_B}))
        for invalid in ({}, {"apks": []}, {"signer": CERT_B, "apks": rows}):
            with self.assertRaises(ValueError):
                verify_signing.reference_signer(invalid)

    def test_unidentified_target_does_not_imply_upgrade(self):
        self.assertEqual("UNVERIFIED", verify_signing.evaluate_signing_compatibility(CERT_A,CERT_A)["inPlaceUpgradeStatus"])
        for name in ("certificate", "actualCertSha256"):
            self.assertEqual(CERT_A, verify_signing.reference_signer({name:CERT_A}))

    def test_matching_keystore_and_expected_cert_passes(self):
        res = verify_signing.evaluate_signing_compatibility(
            actual_cert=CERT_A,
            declared_cert=CERT_A.upper(),
            expected_cert=CERT_A,
            reference_certs={"macos-0.6.2": CERT_A, "windows-0.6.1": CERT_B},
        )
        self.assertEqual(res["status"], "VERIFIED")
        self.assertEqual(res["inPlaceUpgradeStatus"], "COMPATIBLE")
        self.assertTrue(res["references"]["macos-0.6.2"]["compatible"])
        self.assertFalse(res["references"]["windows-0.6.1"]["compatible"])
        self.assertEqual(res["references"]["windows-0.6.1"]["inPlaceUpgradeStatus"], "CROSS_SIGNED_UPGRADE_BLOCKED")

    def test_mismatched_keystore_vs_properties_fails_closed(self):
        res = verify_signing.evaluate_signing_compatibility(
            actual_cert=CERT_A,
            declared_cert=CERT_B,
        )
        self.assertEqual(res["status"], "CONFIG_MISMATCH")
        self.assertEqual(res["inPlaceUpgradeStatus"], "BLOCKED")

    def test_cross_signed_expected_cert_marks_upgrade_blocked(self):
        res = verify_signing.evaluate_signing_compatibility(
            actual_cert=CERT_A,
            declared_cert=CERT_A,
            expected_cert=CERT_B,
        )
        self.assertEqual(res["status"], "CROSS_SIGNED_UPGRADE_BLOCKED")
        self.assertEqual(res["inPlaceUpgradeStatus"], "CROSS_SIGNED_UPGRADE_BLOCKED")

    def test_invalid_digest_rejected(self):
        with self.assertRaises(ValueError):
            verify_signing.normalize_sha256("not-a-sha256")


if __name__ == "__main__":
    unittest.main()
