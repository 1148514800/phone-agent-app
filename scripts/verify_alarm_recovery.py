#!/usr/bin/env python3
"""Opt-in real-time AlarmManager recovery on the dedicated, unlocked PAOS Alarm emulator.

Install the signed Phone Agent, Alarm and their Android test APKs first. Leave the emulator
idle, with no other scheduled alarms. Run once per mode. Use an installed 0.1.1 for an
upgrade test or 0.1.2 for a same-version replacement. Never downgrade or reset a device.
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
SERIAL = "emulator-5576"
AVD = "PAOS_Alarm_Test_34"
ALARM = "com.paos.alarm"
PHONE = "com.paos.phoneagent"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


class Device:
    def __init__(self, options):
        self.adb = options.adb
        self.path = options.avd.resolve(strict=True)
        self.verify()

    def run(self, *cmd, timeout=60, missing_ok=False):
        result = subprocess.run([self.adb, "-s", SERIAL, *cmd], capture_output=True, timeout=timeout,
                                encoding="utf-8", errors="replace")
        if missing_ok and result.returncode == 1 and not result.stdout.strip():
            return ""
        require(result.returncode == 0, f"adb {cmd[0]} {cmd[1]} returned {result.returncode}")
        return result.stdout.strip()

    def verify(self):
        require(self.run("shell", "getprop", "ro.kernel.qemu") == "1", "Not a QEMU emulator")
        require(self.run("shell", "getprop", "ro.hardware") == "ranchu", "Unexpected emulator hardware")
        name = self.run("emu", "avd", "name").splitlines()[0].strip()
        path = self.run("emu", "avd", "path").splitlines()[0].strip()
        require(name == AVD and os.path.samefile(path, self.path), "Wrong AVD name or directory")

    def now_ms(self):
        # Device clock, not the host's clock. Only used to bound the collection window.
        return int(self.run("shell", "date", "+%s")) * 1000

    def version(self):
        package = self.run("shell", "dumpsys", "package", ALARM)
        match = re.search(r"\bversionName=(\S+)", package)
        require(match and match[1] in ("0.1.1", "0.1.2"), "Unsupported or missing installed Alarm version")
        return match[1]

    def ring_service(self):
        services = self.run("shell", "dumpsys", "activity", "services", ALARM)
        return bool(re.search(r"ServiceRecord\{[^\n]*com\.paos\.alarm/(?:com\.paos\.alarm)?\.ring\.RingService\b", services))

    def pid(self):
        return self.run("shell", "pidof", ALARM, missing_ok=True)

    def fixture(self, report, phase):
        self.verify()
        pkg, cls = (ALARM, "AlarmRecoveryEvidenceTest") if phase == "snapshot" else (PHONE, "AlarmRecoveryFixture")
        args = {
            "class": f"{pkg}.{cls}", "alarmRecovery": SERIAL, "phase": phase,
            "nonce": report["nonce"], "minutes": str(report["minutes"])
        }
        if report.get("alarmId"):
            args["alarmId"] = report["alarmId"]
        command = ["shell", "am", "instrument", "-w", "-r"]
        for key, value in args.items():
            command.extend(["-e", key, value])
        command.append(f"{pkg}.test/androidx.test.runner.AndroidJUnitRunner")
        # A software-only cold boot may spend minutes starting the Android test runner.
        # This is a host collection limit, never an app IPC deadline.
        output = self.run(*command, timeout=540)
        marker = re.search(r"INSTRUMENTATION_STATUS: paosRecovery=(\{.*\})", output)
        if not marker or not re.search(r"OK \(1 tests?\)", output):
            detail = next((line[:180] for line in output.splitlines()
                           if "IllegalStateException:" in line or "TimeoutCancellationException:" in line), "")
            raise RuntimeError(f"{phase} fixture failed or skipped. {detail}")
        evidence = json.loads(marker[1])
        print(json.dumps({"stage": phase, **evidence}), flush=True)
        return evidence


def replace(device, options, report):
    device.verify()
    result = device.run("install", "-r", str(options.apk.resolve()), timeout=420)
    require("Success" in result, "Android rejected the replacement APK")
    report["versionAfter"] = device.version()
    require(report["versionAfter"] == "0.1.2", "Unexpected version after replacement")
    report["upgrade"] = report["versionBefore"] != report["versionAfter"]


def kill_background(device, report):
    device.verify()
    device.run("shell", "input", "keyevent", "KEYCODE_HOME")
    time.sleep(3)
    report["oldPid"] = device.pid()
    require(report["oldPid"], "No background Alarm process to reclaim")
    def another_task_resumed():
        tasks = device.run("shell", "dumpsys", "activity", "activities")
        resumed = [line for line in tasks.splitlines() if "ResumedActivity" in line or "mResumed" in line]
        return bool(resumed) and all(ALARM not in line for line in resumed)

    report["backgroundVerified"] = another_task_resumed()
    require(report["backgroundVerified"], "Unable to verify a different foreground task")
    for _ in range(10):
        device.run("shell", "am", "kill", "--user", "0", ALARM)
        time.sleep(1)
        if not device.pid():
            report["processGone"] = True
            report["goneObservedMs"] = device.now_ms()
            require(report["goneObservedMs"] < report["scheduledMs"], "Process exited too late")
            print(f"Verified background PID {report['oldPid']} has exited", file=sys.stderr, flush=True)
            return
    raise RuntimeError("Android kept Alarm alive. No force-stop fallback.")


def validate_apk(options):
    result = subprocess.run([options.aapt, "dump", "badging", str(options.apk.resolve(strict=True))],
                            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60, check=True)
    require(re.search(r"^package: name='com\.paos\.alarm' versionCode='3' versionName='0\.1\.2'", result.stdout, re.M),
            "Expected only PAOS Alarm 0.1.2 (3)")


def verify_delivery(device, report):
    due = report["scheduledMs"]
    remaining = due - device.now_ms()
    report["leadAfterActionMs"] = remaining
    require(remaining >= 10_000, "Too little lead after action. Increase --minutes")
    # Do not bind, launch, or instrument Alarm until a real system delivery is observed.
    # Calling alarm.get sooner could silently repair the schedule we are trying to test.
    time.sleep(max(0, remaining / 1000 - 35))
    device.verify()
    if report["mode"] == "kill":
        absent = not device.pid()
        report["preDeliveryCheckMs"] = device.now_ms()
        require(absent and report["preDeliveryCheckMs"] < due, "Unable to confirm absence before delivery")
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline and device.now_ms() < due + 90_000:
        if device.ring_service():
            report["ringServiceObserved"] = True
            report["deliveryPid"] = device.pid()
            break
        time.sleep(1)
    require(report.get("ringServiceObserved"), "No RingService observed before the deadline")
    if report["mode"] == "kill":
        require(report["deliveryPid"] and report["deliveryPid"] != report["oldPid"], "No new Alarm process")
    device.verify()
    # Show controls only now. The test taps Dismiss only when the unique synthetic label is visible.
    print("RingService observed after system deadline", flush=True)
    device.run("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    device.run("shell", "am", "start", "-n", ALARM + "/.ui.MainActivity")
    report.update(device.fixture(report, "observe"))
    report.update(device.fixture(report, "snapshot"))
    require(report["triggerMs"] == due, "Wrong occurrence delivered")
    report["receiveOffsetMs"] = report["receivedMs"] - due
    require(report["playbackStarted"] and report["playerStartedMs"], "No confirmed player start")
    report["playerStartOffsetMs"] = report["playerStartedMs"] - due
    require(due <= report["receivedMs"] <= report["playerStartedMs"] <= report["completionObservedMs"],
            "Inconsistent occurrence times")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", required=True, choices=("kill", "replace"))
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--aapt", default="aapt")
    parser.add_argument("--avd", type=Path, default=ROOT / ".dev-env/android/avd" / (AVD + ".avd"))
    parser.add_argument("--apk", type=Path, default=ROOT / "android/apps/alarm/build/outputs/apk/debug/alarm-debug.apk")
    parser.add_argument("--minutes", type=int, choices=range(1, 16))
    options = parser.parse_args()
    if options.mode == "replace":
        validate_apk(options)
    device = Device(options)
    require(not device.ring_service(), "Another alarm is ringing")
    report = {
        "serial": SERIAL, "mode": options.mode, "nonce": str(uuid.uuid4()), "result": "FAIL",
        "minutes": options.minutes or (6 if options.mode == "replace" else 2),
        "versionBefore": device.version()
    }
    if options.mode == "kill":
        require(report["versionBefore"] == "0.1.2", "Kill test requires Alarm 0.1.2")
    print("Recovery run " + report["nonce"], file=sys.stderr, flush=True)
    try:
        report.update(device.fixture(report, "prepare"))
        print(f"Verified AlarmManager trigger at {report['scheduledMs']} ms", file=sys.stderr, flush=True)
        if options.mode == "replace":
            replace(device, options, report)
        else:
            kill_background(device, report)
        verify_delivery(device, report)
        report["result"] = "PASS"
    except (RuntimeError, OSError, ValueError, subprocess.SubprocessError) as exc:
        report["failure"] = str(exc)
    finally:
        try:
            report.update(device.fixture(report, "cleanup"))
        except (RuntimeError, OSError, ValueError, subprocess.SubprocessError) as exc:
            report.update(result="FAIL", cleanupFailure=str(exc))
        print(json.dumps(report, sort_keys=True), flush=True)
    return 0 if report["result"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
