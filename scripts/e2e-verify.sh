#!/usr/bin/env bash
# Executes the complete Phase 0 end-to-end acceptance verification suite on the
# project-scoped Android emulator and records logs in $PAOS_LOGS_DIR.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"
mkdir -p "$PAOS_LOGS_DIR"
LOG_FILE="$PAOS_LOGS_DIR/e2e-verify-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG_FILE") 2>&1

KEEP_EMULATOR=0
for arg in "$@"; do
  [ "$arg" = "--keep-emulator" ] && KEEP_EMULATOR=1
done

cleanup() {
  if [ "$KEEP_EMULATOR" != "1" ]; then
    echo ""
    echo "=== Cleanup: Stopping PAOS Emulator ==="
    ./scripts/emulator.sh stop || true
  fi
}
trap cleanup EXIT

run_instrument() {
  local serial="$1"
  shift
  local out
  out="$(adb -s "$serial" shell am instrument -w -r "$@" 2>&1)"
  echo "$out"
  if echo "$out" | grep -qE "FAILURES!!!|Process crashed|INSTRUMENTATION_CODE: 0|shortMsg=Process crashed"; then
    echo "ERROR: Instrumentation test failed!" >&2
    return 1
  fi
  if ! echo "$out" | grep -qE "OK \([0-9]+ tests?\)|INSTRUMENTATION_STATUS_CODE: 0"; then
    echo "ERROR: Unexpected instrumentation output!" >&2
    return 1
  fi
}

echo "=== PAOS Phase 0 End-to-End Acceptance Verification ==="
echo "Log file: $LOG_FILE"

./scripts/emulator.sh start --headless
SERIAL="$(./scripts/emulator.sh serial)"
echo "Using PAOS emulator: $SERIAL"

PHONE_AGENT_APK="android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
PHONE_AGENT_TEST_APK="android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
NOTES_APK="android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
NOTES_TEST_APK="android/apps/notes/build/outputs/apk/androidTest/debug/notes-debug-androidTest.apk"
UNTRUSTED_APK="android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk"
UNTRUSTED_TEST_APK="android/apps/untrusted-caller/build/outputs/apk/androidTest/debug/untrusted-caller-debug-androidTest.apk"

# Clean slate
adb -s "$SERIAL" logcat -c || true
for pkg in com.paos.notes com.paos.notes.test com.paos.phoneagent com.paos.phoneagent.test com.paos.untrusted.caller com.paos.untrusted.caller.test; do
  adb -s "$SERIAL" uninstall "$pkg" >/dev/null 2>&1 || true
done

echo ""
echo "=== [Criterion A] Independent APK Install Order & Launch (Separate Processes/UIDs) ==="
adb -s "$SERIAL" install -r "$PHONE_AGENT_APK"
adb -s "$SERIAL" install -r "$NOTES_APK"
adb -s "$SERIAL" install -r "$PHONE_AGENT_TEST_APK"
adb -s "$SERIAL" install -r "$NOTES_TEST_APK"

adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
echo "--- Running PAOS processes ---"
adb -s "$SERIAL" shell ps -A | grep com.paos
AGENT_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/(userId|appId)=/ {print $1; exit}')"
NOTES_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.notes | awk '/(userId|appId)=/ {print $1; exit}')"
echo "Phone Agent UID: $AGENT_UID | Notes UID: $NOTES_UID"
[ -n "$AGENT_UID" ] && [ -n "$NOTES_UID" ] && [ "$AGENT_UID" != "$NOTES_UID" ]

echo ""
echo "=== [Notes Room + Atomic Transaction Test] ==="
run_instrument "$SERIAL" -e class com.paos.notes.NotesRoomTransactionTest \
  com.paos.notes.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Criteria B, C, F, H, K] Cross-APK Binder E2E + Shared Conformance Vectors ==="
run_instrument "$SERIAL" -e class com.paos.phoneagent.PhoneAgentE2eBinderTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Criteria C (UI), D (Manual->Agent), E (Process Restart Persistence)] ==="
run_instrument "$SERIAL" \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#createPersistentMarkerNoteOverBinder \
  -e markerTitle "PAOS_Restart_Marker_Note" \
  -e markerContent "Must_survive_Notes_and_Phone_Agent_process_restarts" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Verify Notes APP UI visibly renders the note created via Phone Agent Binder IPC
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/notes_ui.xml
UI_XML="$(adb -s "$SERIAL" shell cat /sdcard/notes_ui.xml)"
if echo "$UI_XML" | grep -Fq "PAOS_Restart_Marker_Note"; then
  echo "[OK] Notes APP Compose UI displays 'PAOS_Restart_Marker_Note' created by Phone Agent!"
else
  echo "ERROR: Notes APP UI dump did not contain 'PAOS_Restart_Marker_Note'" >&2
  exit 1
fi

# Create a manual note directly inside Notes APP persistent Room DB
run_instrument "$SERIAL" \
  -e class com.paos.notes.NotesManualFlowTest#createManualNoteInPersistentDatabase \
  -e manualTitle "Manual_User_Note" \
  -e manualContent "Created_inside_Notes_APP_manual_flow" \
  com.paos.notes.test/androidx.test.runner.AndroidJUnitRunner

# Force-stop BOTH APPs to simulate process termination & restart
adb -s "$SERIAL" shell am force-stop com.paos.notes
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1
echo "Processes after force-stop: $(adb -s "$SERIAL" shell ps -A | grep com.paos || echo 'none (both terminated)')"

# Verify BOTH notes survive restart and Phone Agent queries them over Binder (notes.list + notes.get)
run_instrument "$SERIAL" \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyExpectedNoteVisibleOverBinderAfterRestart \
  -e expectedTitle "PAOS_Restart_Marker_Note" \
  -e expectedContent "Must_survive_Notes_and_Phone_Agent_process_restarts" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyExpectedNoteVisibleOverBinderAfterRestart \
  -e expectedTitle "Manual_User_Note" \
  -e expectedContent "Created_inside_Notes_APP_manual_flow" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Criterion G] Untrusted Different-Signature Caller Blocked ==="
adb -s "$SERIAL" install -r "$UNTRUSTED_APK"
adb -s "$SERIAL" install -r "$UNTRUSTED_TEST_APK"

run_instrument "$SERIAL" \
  -e class com.paos.untrusted.caller.UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToNotesService \
  com.paos.untrusted.caller.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" uninstall com.paos.untrusted.caller
adb -s "$SERIAL" uninstall com.paos.untrusted.caller.test

echo ""
echo "=== [Criterion I] Notes APP Uninstalled -> APP_UNAVAILABLE (No Crash) -> Reinstalled -> Re-discovered ==="
adb -s "$SERIAL" uninstall com.paos.notes

run_instrument "$SERIAL" \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#missingNotesAppReturnsAppUnavailableWithoutCrash \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" install -r "$NOTES_APK"

run_instrument "$SERIAL" \
  -e class com.paos.phoneagent.PhoneAgentE2eBinderTest#endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Privacy Check] Verify Private Note Bodies Never Logged to Logcat ==="
LOGCAT_DUMP="$(adb -s "$SERIAL" logcat -d || true)"
if echo "$LOGCAT_DUMP" | grep -Fq "Must_survive_Notes_and_Phone_Agent_process_restarts"; then
  echo "ERROR: Private note body leaked into logcat!" >&2
  exit 1
fi
if echo "$LOGCAT_DUMP" | grep -Fq "Created_inside_Notes_APP_manual_flow"; then
  echo "ERROR: Manual note body leaked into logcat!" >&2
  exit 1
fi
echo "[OK] Zero private note content bodies found in Logcat."

echo ""
echo "=== ALL PHASE 0 E2E VERIFICATION CHECKS PASSED ==="
