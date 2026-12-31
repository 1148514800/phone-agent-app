#!/usr/bin/env python3
"""Read-only PAOS package check. Never install, open an app, read signing keys or enumerate devices."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from verify_signing import reference_signer

PACKAGES = tuple("com.paos." + app for app in
                 "phoneagent notes todo calendar camera gallery alarm expense".split())
EXPENSE = "com.paos.expense"
EXE = ".exe" if os.name == "nt" else ""


class Blocked(Exception):
    """Only emit fixed public reasons, never tool output, device IDs or user paths."""


def require(ok, reason):
    if not ok:
        raise Blocked(reason)


def run(*cmd):
    result = subprocess.run(cmd, capture_output=True, timeout=60, stdin=subprocess.DEVNULL)
    require(result.returncode == 0, "TOOL_FAILED")
    return result.stdout.decode("utf-8", errors="replace").strip()


def one(pattern, output):
    hits = re.findall(pattern, output, re.MULTILINE)
    require(len(hits) == 1, "MISSING_OR_AMBIGUOUS_METADATA")
    return hits[0]


def digest(value):
    require(re.fullmatch("[0-9a-fA-F]{64}", value), "INVALID_SHA256")
    return value.lower()


def manifest(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    require(data.get("entryPilot", False) is False and data["aapVersion"] == "v0.1", "NOT_NORMAL_SUITE")
    rows = {r["package"]: r for r in data["packages"]}
    require(len(data["packages"]) == 8 and set(rows) == set(PACKAGES), "INCOMPLETE_SUITE")
    require(re.fullmatch("[a-f0-9]{40}", data["source"]), "INVALID_REVISION")
    cert = digest(data["signer"])
    require(cert == reference_signer(data), "MIXED_SIGNATURE")
    for row in rows.values():
        require(digest(row["signer"]) == cert == digest(row["buildConfigCert"]), "MIXED_SIGNATURE")
        require(type(row["code"]) is int and row["code"] > 0 and
                re.fullmatch(r"\d+[.]\d+[.]\d+", row["version"]), "INVALID_VERSION")
        require(re.fullmatch(r"PAOS-[a-zA-Z0-9.-]+\.apk", row["file"]) and
                "pilot" not in row["file"].lower(), "INVALID_FILE")
        digest(row["sha256"])
    require(len({r["file"].lower() for r in rows.values()}) == 8, "DUPLICATE_FILE")
    agent = rows[PACKAGES[0]]
    require((agent["code"], agent["version"]) == (data["phoneAgentVersionCode"], data["phoneAgentVersion"]),
            "AGENT_VERSION_MISMATCH")
    return data["source"], cert, rows


def build_fields(tools, apk, package):
    """Read the signed debug APK itself. A pilot APK can be renamed and has the normal signer."""
    descriptor = "L" + package.replace(".", "/") + "/BuildConfig;"
    matches = []
    with ZipFile(apk) as archive, TemporaryDirectory() as temp:
        dex = Path(temp) / "config.dex"
        for part in archive.infolist():
            if not re.fullmatch(r"classes\d*\.dex", part.filename):
                continue
            require(part.file_size <= 64 * 1024 * 1024, "UNEXPECTED_DEX_SIZE")
            code = archive.read(part)
            if b"PAOS_CERT_SHA256" not in code or descriptor.encode() not in code:
                continue
            dex.write_bytes(code)
            dump = run(tools / ("dexdump" + EXE), "-n", "-e", dex)
            matches.extend(block for block in dump.split("Class #")
                           if re.search(r"Class descriptor\s*:\s*'" + re.escape(descriptor) + "'", block))
    require(len(matches) == 1, "MISSING_OR_AMBIGUOUS_BUILD_CONFIG")
    return dict(re.findall(r"name\s*:\s*'(\w+)'\s+type\s*:.*\s+access\s*:.*\s+value\s*:\s*([^\r\n]+)",
                           matches[0].split("Instance fields")[0]))


def inspect_apk(tools, apk, package, expected):
    java = Path(os.environ["JAVA_HOME"]) / "bin" / ("java" + EXE) if os.getenv("JAVA_HOME") else "java"
    sig = run(java, "-Duser.language=en", "-jar", tools / "lib/apksigner.jar",
              "verify", "--verbose", "--print-certs", apk)
    require(re.search(r"^Verified using v2 [^\n]+: true\s*$", sig, re.MULTILINE), "UNVERIFIED_V2")
    cert = digest(one(r"^Signer #\d+ certificate SHA-256 digest: (\w+)", sig))
    badging = run(tools / ("aapt" + EXE), "dump", "badging", apk)
    header = one(r"^package: (.*)$", badging)
    name, code, version = one(r"^name='([^']+)' versionCode='(\d+)' versionName='(\d+[.]\d+[.]\d+)'", header)
    require(name == package and "split=" not in header and "versionCodeMajor=" not in header, "PACKAGE_MISMATCH")
    result = dict(package=name, code=int(code), version=version, signer=cert,
                  minSdk=int(one(r"^sdkVersion:'(\d+)'", badging)),
                  abis=re.findall(r"'([\w-]+)'", " ".join(re.findall("^native-code: (.*)$", badging, re.MULTILINE))))
    if cert == expected:
        config = build_fields(tools, apk, package)
        require(config.get("PAOS_CERT_SHA256", "").strip('"').lower() == cert
                and config.get("APPLICATION_ID") == f'"{package}"'
                and config.get("VERSION_NAME") == f'"{version}"' and config.get("VERSION_CODE") == code,
                "BUILD_CONFIG_MISMATCH")
        if name == EXPENSE:
            require(config.get("ENTRY_PILOT") == "false", "PILOT_OR_UNVERIFIED_EXPENSE")
            result["entryPilot"] = False
    return result


def verify_suite(root, source, expected, tools):
    revision, cert, rows = manifest(root / "apk-verification.json")
    require(source == revision and digest(expected) == cert, "SOURCE_OR_SIGNER_MISMATCH")
    require({f.name for f in root.iterdir() if f.suffix.lower() == ".apk"} ==
            {r["file"] for r in rows.values()}, "UNEXPECTED_APK_SET")
    verified = {}
    for name, row in rows.items():
        apk = root / row["file"]
        require(apk.is_file() and not apk.is_symlink() and apk.stat().st_size == row["bytes"], "INVALID_APK")
        before = apk.stat()
        checksum = hashlib.sha256()
        with apk.open("rb") as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b""):
                checksum.update(block)
        require(checksum.hexdigest() == row["sha256"], "APK_HASH_MISMATCH")
        info = inspect_apk(tools, apk, name, cert)
        after = apk.stat()
        require(os.path.samestat(before, after) and before.st_mtime_ns == after.st_mtime_ns
                and before.st_size == after.st_size, "PACKAGE_CHANGED")
        require(all(info[k] == row[k] for k in ("signer", "version", "code")), "MANIFEST_MISMATCH")
        verified[name] = dict(info, sha256=checksum.hexdigest())
    return verified


def compare(current, prior):
    if prior is None:
        return "NOT_LISTED_FOR_OWNER"
    if current["signer"] != prior["signer"]:
        return "BLOCKED_SIGNER"
    if current["code"] < prior["code"]:
        return "BLOCKED_DOWNGRADE"
    if current["code"] == prior["code"]:
        return "SAME_VERSION" if current["version"] == prior["version"] else "BLOCKED_VERSION_CONFLICT"
    return "SAME_SIGNER_HIGHER_CODE"


def device_check(serial, authorized, tools, suite):
    require(authorized and re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}", serial), "EXPLICIT_CONSENT_REQUIRED")

    def adb(*args):
        return run(tools.parent.parent / "platform-tools" / ("adb" + EXE), "-s", serial, *args)

    require(adb("shell", "am", "get-current-user") == "0", "VERIFY_OWNER_PROFILE")
    sdk = int(adb("shell", "getprop", "ro.build.version.sdk"))
    abis = set(adb("shell", "getprop", "ro.product.cpu.abilist").split(","))
    require(sdk > 0 and "" not in abis, "UNKNOWN_PLATFORM")
    system = adb("shell", "getprop", "ro.mi.os.version.incremental")

    def inventory():
        observed = adb("shell", "pm", "list", "packages", "-u", "--user", "0", "com.paos.").splitlines()
        require(all(re.fullmatch(r"package:com[.]paos[.][\w.]+", line) for line in observed),
                "INCOMPLETE_INVENTORY")
        return set(observed)

    installed = inventory()
    rows = {}
    for pkg, candidate in suite.items():
        prior = None
        if "package:" + pkg in installed:
            cmd = ("shell", "pm", "path", "--user", "0", pkg)
            entry = adb(*cmd)
            require(re.fullmatch(r"package:/data/app/[\w.+=~/-]+/base\.apk", entry)
                    and ".." not in entry, "UNVERIFIED_PATH_OR_SPLIT")
            with TemporaryDirectory() as tmp:
                apk = Path(tmp) / "base.apk"
                adb("pull", entry[8:], apk)
                prior = inspect_apk(tools, apk, pkg, candidate["signer"])
            require(adb(*cmd) == entry, "PACKAGE_CHANGED")
        result = compare(candidate, prior)
        if candidate["minSdk"] > sdk or candidate["abis"] and not abis.intersection(candidate["abis"]):
            result = "BLOCKED_PLATFORM"
        rows[pkg] = dict(result=result, installed=prior)
    require(adb("shell", "am", "get-current-user") == "0" and inventory() == installed, "INVENTORY_CHANGED")
    blocked = any(v["result"].startswith("BLOCKED") for v in rows.values())
    return dict(status="BLOCKED" if blocked else "STATIC_CHECK_ONLY", sdk=sdk,
                hyperOS=system if re.fullmatch(r"OS[\w.]{1,40}", system) else "UNVERIFIED", packages=rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--suite", type=Path, required=True)
    parser.add_argument("--source", required=True, help="Trusted production commit, full SHA")
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--expected-cert", default=os.getenv("PAOS_EXPECTED_CERT_SHA256", ""))
    parser.add_argument("--reference", type=Path, help="Previous official archive manifest, never device evidence")
    parser.add_argument("--device-serial", help="Only after user permission to read installed PAOS APKs")
    parser.add_argument("--authorized-read-only", action="store_true")
    args = parser.parse_args()
    try:
        suite = verify_suite(args.suite, args.source, args.expected_cert, args.build_tools)
        report = dict(source=args.source, packages=suite, device=dict(status="BLOCKED_NOT_CHECKED"),
                      upgradeTest="PENDING", dataRetention="PENDING")
        results = {}
        if args.reference:
            revision, _, previous = manifest(args.reference)
            results = {k: compare(v, previous[k]) for k, v in suite.items()}
            report["archiveOnly"] = dict(source=revision, results=results)
        if args.device_serial is not None or args.authorized_read_only:
            report["device"] = device_check(args.device_serial or "", args.authorized_read_only,
                                            args.build_tools, suite)
        print(json.dumps(report, indent=2))
        if (any(v.startswith("BLOCKED") for v in results.values())
                or report["device"]["status"] == "BLOCKED"):
            return 2
        return 0
    except Exception as error:
        reason = str(error) if isinstance(error, Blocked) else "UNVERIFIED_INPUT_OR_TOOL"
        print(json.dumps(dict(status="BLOCKED", reason=reason)))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
