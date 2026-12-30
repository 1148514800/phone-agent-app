#!/usr/bin/env python3
"""Pre-build & delivery signing verification for PAOS suites.

Enforces fail-closed signing invariants without ever creating replacement keys,
uploading private keys, relaxing checks, or uninstalling installed apps:
1. Reads PAOS_SIGNING_PROPS and verifies the keystore actually holds `paos.keyAlias`
   whose SHA-256 certificate digest exactly matches `paos.certSha256`.
2. Optionally checks compatibility against an explicit expected certificate SHA-256
   (`--expected-cert` / `PAOS_EXPECTED_CERT_SHA256`) or a historical verification manifest
   (`--reference-manifest`, e.g. docs/evidence/phone-agent-0.6.1/apk-verification.json).
3. Returns exit code 0 when valid (and compatible if `--strict-upgrade` is set),
   exit code 2 when cross-signed upgrade is BLOCKED (`--strict-upgrade`),
   and exit code 1 on malformed/corrupted/mismatched local signing configuration.
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys


def load_properties(path: Path) -> dict:
    if not path.is_file():
        raise FileNotFoundError(f"Signing properties missing: {path}")
    props = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        props[k.strip()] = v.strip()
    return props


def normalize_sha256(value: str) -> str:
    cleaned = re.sub(r"[^0-9a-fA-F]", "", value or "").lower()
    if len(cleaned) != 64:
        raise ValueError(f"Invalid SHA-256 digest length ({len(cleaned)} chars)")
    return cleaned


def extract_keystore_cert_sha256(
    store_file: Path,
    store_password: str,
    key_alias: str,
    keytool_bin: str = "keytool",
) -> str:
    if not store_file.is_file():
        raise FileNotFoundError(f"Keystore file missing: {store_file}")
    cmd = [
        keytool_bin,
        "-list",
        "-v",
        "-keystore",
        str(store_file),
        "-alias",
        key_alias,
        "-storepass:env",
        "PAOS_VERIFY_SECRET",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, env={**os.environ, "PAOS_VERIFY_SECRET": store_password})
    if proc.returncode != 0:
        raise RuntimeError(f"keytool failed for alias '{key_alias}' (rc={proc.returncode})")
    match = re.search(r"SHA256:\s*([0-9A-Fa-f:]+)", proc.stdout)
    if not match:
        raise RuntimeError(f"Could not parse SHA256 fingerprint from keytool output for alias '{key_alias}'")
    return normalize_sha256(match.group(1))


def evaluate_signing_compatibility(
    actual_cert: str,
    declared_cert: str,
    expected_cert: str = None,
    reference_certs: dict = None,
) -> dict:
    actual = normalize_sha256(actual_cert)
    declared = normalize_sha256(declared_cert)
    if actual != declared:
        return {
            "status": "CONFIG_MISMATCH",
            "actualCertSha256": actual,
            "declaredCertSha256": declared,
            "inPlaceUpgradeStatus": "BLOCKED",
            "reason": "Keystore certificate SHA-256 does not match paos.certSha256 in signing.properties.",
        }

    references = {}
    for label, digest in (reference_certs or {}).items():
        norm = normalize_sha256(digest)
        references[label] = {
            "certSha256": norm,
            "compatible": norm == actual,
            "inPlaceUpgradeStatus": "COMPATIBLE" if norm == actual else "CROSS_SIGNED_UPGRADE_BLOCKED",
        }

    expected_norm = normalize_sha256(expected_cert) if expected_cert else None
    if expected_norm and expected_norm != actual:
        return {
            "status": "CROSS_SIGNED_UPGRADE_BLOCKED",
            "actualCertSha256": actual,
            "declaredCertSha256": declared,
            "expectedCertSha256": expected_norm,
            "inPlaceUpgradeStatus": "CROSS_SIGNED_UPGRADE_BLOCKED",
            "references": references,
            "reason": (
                "Local keystore certificate does not match expected installed suite certificate. "
                "Do NOT uninstall, wipe user data, or generate a replacement key; acquire the matching keystore "
                "or mark cross-signed in-place upgrade BLOCKED."
            ),
        }

    return {
        "status": "VERIFIED",
        "actualCertSha256": actual,
        "declaredCertSha256": declared,
        "expectedCertSha256": expected_norm,
        "inPlaceUpgradeStatus": "COMPATIBLE" if expected_norm else "UNVERIFIED",
        "references": references,
        "reason": "Keystore certificate matches signing.properties"
        + (" and expected target certificate." if expected_norm else "."),
    }


def reference_signer(manifest: dict) -> str:
    """Both legacy suite manifests and per-APK reports must identify one signer."""
    values = set()
    if "actualCertSha256" in manifest:
        values.add(normalize_sha256(manifest["actualCertSha256"]))
    if "certificate" in manifest:
        values.add(normalize_sha256(manifest["certificate"]))
    if "signer" in manifest:
        values.add(normalize_sha256(manifest["signer"]))
    if "apks" in manifest:
        official = [row for row in manifest["apks"] if row.get("official") is True]
        if not official:
            raise ValueError("No official APKs in reference manifest")
        values.update(normalize_sha256(row["signerCertSha256"]) for row in official)
    if len(values) != 1:
        raise ValueError("Missing or conflicting reference signers")
    return values.pop()


def main():
    parser = argparse.ArgumentParser(description="Verify PAOS pre-build signing configuration and upgrade compatibility.")
    parser.add_argument(
        "--signing-props",
        type=Path,
        default=Path(os.environ.get("PAOS_SIGNING_PROPS", ".dev-env/keystores/signing.properties")),
    )
    parser.add_argument("--expected-cert", default=os.environ.get("PAOS_EXPECTED_CERT_SHA256", "").strip() or None)
    parser.add_argument("--reference-manifest", action="append", default=[], help="Optional label=path to apk-verification.json")
    parser.add_argument("--strict-upgrade", action="store_true", help="Exit 2 when expected-cert mismatches actual keystore")
    parser.add_argument("--json", action="store_true", help="Emit JSON output only")
    parser.add_argument("--suite", type=Path, nargs=8, help="Check the eight signed PAOS application APKs")
    args = parser.parse_args()

    java_home = os.environ.get("JAVA_HOME")
    keytool = str(Path(java_home) / "bin/keytool") if java_home and (Path(java_home) / "bin/keytool").exists() else "keytool"

    try:
        props = load_properties(args.signing_props)
        store_path = Path(props["paos.storeFile"])
        if not store_path.is_absolute():
            store_path = (args.signing_props.parent / store_path).resolve()
        actual = extract_keystore_cert_sha256(
            store_file=store_path,
            store_password=props["paos.storePassword"],
            key_alias=props["paos.keyAlias"],
            keytool_bin=keytool,
        )
        ref_certs = {}
        for item in args.reference_manifest:
            if "=" in item:
                label, raw_path = item.split("=", 1)
            else:
                raw_path = item
                label = Path(raw_path).parent.name
            manifest = json.loads(Path(raw_path).read_text(encoding="utf-8"))
            if label in ref_certs:
                raise ValueError("Duplicate reference label")
            ref_certs[label] = reference_signer(manifest)

        report = evaluate_signing_compatibility(
            actual_cert=actual,
            declared_cert=props["paos.certSha256"],
            expected_cert=args.expected_cert,
            reference_certs=ref_certs,
        )
        if args.suite:
            tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "35.0.0"
            expected = {"com.paos." + app for app in ("phoneagent","notes","todo","calendar","camera","gallery","alarm","expense")}
            for path in args.suite:
                info = subprocess.check_output([tools/"apksigner","verify","--print-certs",path],text=True)
                digests = re.findall(r"Signer #\d+ certificate SHA-256 digest: (\w+)",info)
                if digests != [actual]:
                    raise ValueError("Unexpected APK signer " + path.name)
                package = subprocess.check_output([tools/"aapt2","dump","packagename",path],text=True).strip()
                expected.remove(package)
            if expected:
                raise ValueError("Incomplete application suite")
            report["verifiedApks"] = len(args.suite)
    except Exception as exc:
        err = {"status": "ERROR", "reason": str(exc)}
        print(json.dumps(err, indent=2) if args.json else f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)

    if args.json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        print(f"PAOS Signing Pre-Build Check: {report['status']} (cert={report['actualCertSha256'][:16]}...)")
        for label, info in report.get("references", {}).items():
            print(f"  - vs {label}: {info['inPlaceUpgradeStatus']} (cert={info['certSha256'][:16]}...)")
        if report["status"] != "VERIFIED":
            print(f"  Detail: {report['reason']}")

    if report["status"] == "CONFIG_MISMATCH":
        sys.exit(1)
    if report["status"] == "CROSS_SIGNED_UPGRADE_BLOCKED" and args.strict_upgrade:
        sys.exit(2)


if __name__ == "__main__":
    main()
