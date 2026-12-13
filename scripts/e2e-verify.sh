#!/usr/bin/env bash
# Executes the Phase 0 through 3.9 end-to-end acceptance verification suite
# strictly on the verified project-scoped PAOS Android emulator.
#
# Safety guarantees:
# - Auto-builds ALL required debug and androidTest APKs before running.
# - Rechecks emulator identity before each device operation, including cleanup and host watchers.
# - Strictly verifies BOTH instrumentation success status AND exact expected test count.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"
mkdir -p "$PAOS_LOGS_DIR"
LOG_FILE="$PAOS_LOGS_DIR/e2e-verify-$(date +%Y%m%d-%H%M%S).log"
# Use a pipeline rather than /dev/fd process substitution (not available in all macOS sandboxes).
# pipefail propagates the inner runner's status. Keep generated screenshots out of tracked docs.
if [ "${1:-}" != --logged-run ]; then
  bash "$SCRIPT_DIR/e2e-verify.sh" --logged-run "$LOG_FILE" "$@" 2>&1 | tee -a "$LOG_FILE"
  exit $?
fi
LOG_FILE="$2"
shift 2
SCREENSHOTS="${LOG_FILE%.log}-screenshots"

KEEP_EMULATOR=0
SERIAL=""
P381_WATCHER_PID=""
for arg in "$@"; do
  [ "$arg" = "--keep-emulator" ] && KEEP_EMULATOR=1
done

# Never inherit a device from the environment. The emulator serial can be reused during a long
# test run, so verify both the AVD name and path again before each command. The verifier runs in
# another process and uses the real adb. Explicit returns are required even under `set +e`.
adb() {
  if [[ -z "$SERIAL" || "${1:-}" != -s || "${2:-}" != "$SERIAL" ]]; then
    echo "ERROR: E2E requires the verified PAOS emulator serial." >&2
    return 1
  fi
  ./scripts/emulator.sh verify-serial "$SERIAL" >/dev/null || return 1
  command adb "$@"
}

cleanup() {
  if [ -n "$P381_WATCHER_PID" ]; then
    kill "$P381_WATCHER_PID" 2>/dev/null || true
    wait "$P381_WATCHER_PID" 2>/dev/null || true
  fi
  ./scripts/desktop.sh stop >/dev/null 2>&1 || true
  if [ -n "${SERIAL:-}" ]; then
    adb -s "$SERIAL" shell svc wifi enable >/dev/null 2>&1 || true
    adb -s "$SERIAL" shell svc data enable >/dev/null 2>&1 || true
    adb -s "$SERIAL" forward --remove tcp:18444 >/dev/null 2>&1 || true
  fi
  if [ -n "$SERIAL" ] && [ "$KEEP_EMULATOR" != "1" ]; then
    echo ""
    echo "=== Cleanup: Stopping PAOS Emulator ==="
    ./scripts/emulator.sh stop || true
  fi
}
trap cleanup EXIT

# Safe uninstall helper: refuses unless target is verified PAOS dedicated emulator
safe_uninstall() {
  local serial="$1"
  local pkg="$2"
  local installed
  installed="$(adb -s "$serial" shell pm list packages "$pkg" | tr -d '\r')"
  if grep -Fxq "package:$pkg" <<< "$installed"; then
    adb -s "$serial" uninstall "$pkg"
  fi
}

safe_clear_notes() {
  local result
  result="$(adb -s "$SERIAL" shell pm clear com.paos.notes | tr -d '\r')"
  if [ "$result" != "Success" ]; then
    echo "ERROR: pm clear com.paos.notes did not report success." >&2
    return 1
  fi
}

# Strict instrumentation runner: requires exact expected test count + OK + zero failure/crash markers
run_instrument() {
  local serial="$1"
  local expected_count="$2"
  shift 2

  local out rc
  set +e
  out="$(adb -s "$serial" shell am instrument -w -r "$@" 2>&1)"
  rc=$?
  set -e
  echo "$out"

  if [ "$rc" -ne 0 ]; then
    echo "ERROR: adb shell am instrument exited with code $rc" >&2
    return 1
  fi
  out="${out//$'\r'/}"
  if grep -qE 'FAILURES!!!|Process crashed|INSTRUMENTATION_FAILED|Tests run: 0|INSTRUMENTATION_CODE: 0|^INSTRUMENTATION_STATUS_CODE: -' <<< "$out"; then
    echo "ERROR: Instrumentation reported failure, crash, or zero tests!" >&2
    adb -s "$serial" logcat -b crash -d -t 80 || true
    return 1
  fi

  local expected_ok
  if [ "$expected_count" = "1" ]; then
    expected_ok="OK (1 test)"
  else
    expected_ok="OK (${expected_count} tests)"
  fi

  if ! grep -Fxq "$expected_ok" <<< "$out" || ! grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$out" ||
      [ "$(grep -Fxc 'INSTRUMENTATION_STATUS_CODE: 0' <<< "$out")" -ne "$expected_count" ]; then
    echo "ERROR: Expected '$expected_ok', $expected_count successful test completions and instrumentation success!" >&2
    return 1
  fi
  echo "[PASS] Verified exact instrumentation summary: $expected_ok"
}

echo "=== PAOS Phase 0 through 3.9 End-to-End Acceptance Verification ==="
echo "Git HEAD : $(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
echo "Log file : $LOG_FILE"

echo ""
echo "=== [Step 0] Building All Required Debug, Instrumentation Test APKs & Desktop CLI ==="
./gradlew \
  :android:phone-agent:assembleDebug :android:phone-agent:assembleDebugAndroidTest \
  :android:apps:notes:assembleDebug :android:apps:notes:assembleDebugAndroidTest \
  :android:apps:todo:assembleDebug :android:apps:todo:assembleDebugAndroidTest \
  :android:apps:calendar:assembleDebug :android:apps:calendar:assembleDebugAndroidTest \
  :android:apps:untrusted-caller:assembleDebug :android:apps:untrusted-caller:assembleDebugAndroidTest \
  :android:apps:test-fixtures:assembleDebug :android:apps:test-fixtures:assembleDebugAndroidTest \
  :desktop-cli:installDist \
  --console=plain

PHONE_AGENT_APK="android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
PHONE_AGENT_TEST_APK="android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
NOTES_APK="android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
NOTES_TEST_APK="android/apps/notes/build/outputs/apk/androidTest/debug/notes-debug-androidTest.apk"
TODO_APK="android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
TODO_TEST_APK="android/apps/todo/build/outputs/apk/androidTest/debug/todo-debug-androidTest.apk"
CALENDAR_APK="android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk"
CALENDAR_TEST_APK="android/apps/calendar/build/outputs/apk/androidTest/debug/calendar-debug-androidTest.apk"
UNTRUSTED_APK="android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk"
UNTRUSTED_TEST_APK="android/apps/untrusted-caller/build/outputs/apk/androidTest/debug/untrusted-caller-debug-androidTest.apk"
FIXTURES_APK="android/apps/test-fixtures/build/outputs/apk/debug/test-fixtures-debug.apk"
FIXTURES_TEST_APK="android/apps/test-fixtures/build/outputs/apk/androidTest/debug/test-fixtures-debug-androidTest.apk"

echo ""
echo "=== [Static Permission Audit] Verify Calendar APK requests ZERO INTERNET & ZERO system calendar permissions ==="
AAPT2_BIN="$ANDROID_HOME/build-tools/${PAOS_ANDROID_BUILD_TOOLS}/aapt2"
CAL_PERMS="$("$AAPT2_BIN" dump permissions "$CALENDAR_APK" 2>&1 || true)"
echo "$CAL_PERMS"
if echo "$CAL_PERMS" | grep -qE "android\.permission\.INTERNET|READ_CALENDAR|WRITE_CALENDAR"; then
  echo "ERROR: Calendar APK must NOT request INTERNET or system calendar permissions!" >&2
  exit 1
fi
echo "[PASS] Calendar APK requests zero INTERNET and zero system calendar permissions."

AGENT_PERMS="$("$AAPT2_BIN" dump permissions "$PHONE_AGENT_APK" 2>&1 || true)"
if echo "$AGENT_PERMS" | grep -qE "SCHEDULE_EXACT_ALARM|USE_EXACT_ALARM|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"; then
  echo "ERROR: Phone Agent APK must NOT request exact alarm or ignore-battery-optimization permissions!" >&2
  exit 1
fi
echo "[PASS] Phone Agent APK requests zero exact-alarm and zero ignore-battery-optimization permissions."

./scripts/emulator.sh start --headless
SERIAL="$(./scripts/emulator.sh serial)"
./scripts/emulator.sh verify-serial "$SERIAL"

# Disable animations for deterministic Compose UI tests
adb -s "$SERIAL" shell settings put global window_animation_scale 0 || true
adb -s "$SERIAL" shell settings put global transition_animation_scale 0 || true
adb -s "$SERIAL" shell settings put global animator_duration_scale 0 || true

# Clean slate strictly on verified PAOS emulator
adb -s "$SERIAL" logcat -c || true
for pkg in \
  com.paos.notes com.paos.notes.test \
  com.paos.todo com.paos.todo.test \
  com.paos.calendar com.paos.calendar.test \
  com.paos.phoneagent com.paos.phoneagent.test \
  com.paos.untrusted.caller com.paos.untrusted.caller.test \
  com.paos.test.fixtures com.paos.test.fixtures.test; do
  safe_uninstall "$SERIAL" "$pkg"
done

echo ""
echo "=== [Criterion A & Phase 3.3] Independent 4-APK Install Order & Launch (Separate Processes/UIDs) ==="
adb -s "$SERIAL" install -r "$PHONE_AGENT_APK"
adb -s "$SERIAL" install -r "$NOTES_APK"
adb -s "$SERIAL" install -r "$TODO_APK"
adb -s "$SERIAL" install -r "$CALENDAR_APK"
adb -s "$SERIAL" shell pm clear com.paos.phoneagent >/dev/null || true
adb -s "$SERIAL" shell pm clear com.paos.notes >/dev/null || true
adb -s "$SERIAL" shell pm clear com.paos.todo >/dev/null || true
adb -s "$SERIAL" shell pm clear com.paos.calendar >/dev/null || true
adb -s "$SERIAL" install -r "$PHONE_AGENT_TEST_APK"
adb -s "$SERIAL" install -r "$NOTES_TEST_APK"
adb -s "$SERIAL" install -r "$TODO_TEST_APK"
adb -s "$SERIAL" install -r "$CALENDAR_TEST_APK"

adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
adb -s "$SERIAL" shell am start -W -n com.paos.todo/.ui.MainActivity
adb -s "$SERIAL" shell am start -W -n com.paos.calendar/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell ps -A | grep com.paos
AGENT_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/(userId|appId)=/ {print $1; exit}')"
NOTES_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.notes | awk '/(userId|appId)=/ {print $1; exit}')"
TODO_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.todo | awk '/(userId|appId)=/ {print $1; exit}')"
CALENDAR_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.calendar | awk '/(userId|appId)=/ {print $1; exit}')"
echo "Phone Agent UID: $AGENT_UID | Notes UID: $NOTES_UID | Todo UID: $TODO_UID | Calendar UID: $CALENDAR_UID"
[ -n "$AGENT_UID" ] && [ -n "$NOTES_UID" ] && [ -n "$TODO_UID" ] && [ -n "$CALENDAR_UID" ] \
  && [ "$AGENT_UID" != "$NOTES_UID" ] && [ "$AGENT_UID" != "$TODO_UID" ] && [ "$AGENT_UID" != "$CALENDAR_UID" ] \
  && [ "$NOTES_UID" != "$TODO_UID" ] && [ "$NOTES_UID" != "$CALENDAR_UID" ] && [ "$TODO_UID" != "$CALENDAR_UID" ]

echo ""
# Always run the authority gates, regardless of local model availability. Phase 3.8.2 needs a
# clean install before any earlier test can record an explicit grant or user revocation veto.
echo "=== [Phase 3.8.2] Authority lifecycle, version parity and Simple Mode warning ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase382AuthorityAndBannerE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo "=== [Phase 3.8.3] Revoke commit failure, historical MemoryGrant migration and corrupt ledger recovery ==="
run_instrument "$SERIAL" 3 \
  -e class com.paos.phoneagent.Phase383AuthorityRecoveryE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Notes Room + Atomic Transaction Test] ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.notes.NotesRoomTransactionTest \
  com.paos.notes.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Criteria B, C, F, H, K] Cross-APK Binder E2E + Shared 19-Vector Conformance Suite ==="
run_instrument "$SERIAL" 2 \
  -e class com.paos.phoneagent.PhoneAgentE2eBinderTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 0.1 #2] Real Notes Compose UI Input & Save ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.notes.NotesUiComposeTest#createNoteThroughRealNotesComposeUi \
  com.paos.notes.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 0.1 #1 & #3a] Real Phone Agent Compose UI: Grant, Create Note, Verify Privacy History ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#uiGrantCreateNoteAndVerifyPrivacySafeHistory \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Verify Notes APP UI visibly renders note created via Phone Agent UI
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/notes_ui.xml
UI_XML="$(adb -s "$SERIAL" shell cat /sdcard/notes_ui.xml)"
if echo "$UI_XML" | grep -Fq "UI_Agent_Created_Note"; then
  echo "[PASS] Notes APP Compose UI displays 'UI_Agent_Created_Note' created via Phone Agent UI!"
else
  echo "ERROR: Notes APP UI dump did not contain 'UI_Agent_Created_Note'" >&2
  exit 1
fi

echo ""
echo "=== [Phase 0.1 #3b & Criteria D, E] Force-Stop Both APPs -> Verify Persisted Grant & Read Notes UI Note -> Revoke via UI ==="
adb -s "$SERIAL" shell am force-stop com.paos.notes
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1
echo "Processes after force-stop: $(adb -s "$SERIAL" shell ps -A | grep com.paos || echo 'none (both terminated)')"

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 0.1 #3c] Force-Stop Phone Agent -> Verify Persisted Revocation Still Blocks Calls ==="
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedRevocationAfterRestartBlocksCalls \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 0.1 #7] Live Binder Connection Process-Death Recovery ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 0.1 #4, #5, #6, #8, #9] Same-Signed Non-Gateway Caller, Duplicate appId, Slow Binder Timeout+Retry, Malformed Responses ==="
adb -s "$SERIAL" install -r "$FIXTURES_APK"
adb -s "$SERIAL" install -r "$FIXTURES_TEST_APK"

# #4: Same-signed non-Gateway caller rejected by NotesAgentService
run_instrument "$SERIAL" 1 \
  -e class com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService \
  com.paos.test.fixtures.test/androidx.test.runner.AndroidJUnitRunner

# #5: DuplicateAppIdFixtureService collides with pinned com.paos.notes -> quarantined as IDENTITY_CONFLICT
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# #8 & #9: SlowBinderFixtureService -> prompt EXECUTION_TIMEOUT + same-key idempotent retry (zero duplicates)
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# #6: MalformedBinderFixtureService -> wrong-ID/wrong-tool/both-keys/oversized/broken-JSON rejected without crash
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Phase 1.1 #1, #2, #3: Real Binder write cancel -> OUTCOME_UNKNOWN + duplicate write blocked + safe same-key retry
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Phase 2 Section 4.2: Real Binder commit-then-crash (DeadObjectException after dispatch) -> OUTCOME_UNKNOWN + zero-duplicate retry
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderCommitThenCrashMarksOutcomeUnknownAndSameKeyRetryReplaysWithoutDuplicate \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Phase 2 Section 4.1: Real Phone Agent process force-stop mid-slow-write -> restart blocks new writes until user resolves
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase2PreHardeningRestartTest#phase1StartSlowWriteAndLeavePersistedUnresolvedJournal \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase2PreHardeningRestartTest#phase2AfterForceStopVerifyUnresolvedWriteBlocksNewWritesUntilResolved \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

safe_uninstall "$SERIAL" com.paos.test.fixtures
safe_uninstall "$SERIAL" com.paos.test.fixtures.test

echo ""
echo "=== [Criterion G] Differently Signed Untrusted Caller Blocked & Decoy Service Rejected ==="
adb -s "$SERIAL" install -r "$UNTRUSTED_APK"
adb -s "$SERIAL" install -r "$UNTRUSTED_TEST_APK"

run_instrument "$SERIAL" 3 \
  -e class com.paos.untrusted.caller.UntrustedCallerSecurityTest \
  com.paos.untrusted.caller.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

safe_uninstall "$SERIAL" com.paos.untrusted.caller
safe_uninstall "$SERIAL" com.paos.untrusted.caller.test

echo ""
echo "=== [Criterion I] Notes APP Uninstalled -> APP_UNAVAILABLE (No Crash) -> Reinstalled -> Re-discovered ==="
safe_uninstall "$SERIAL" com.paos.notes

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentLifecycleE2eTest#missingNotesAppReturnsAppUnavailableWithoutCrash \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" install -r "$NOTES_APK"

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.PhoneAgentE2eBinderTest#endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 1 UI & Integration] Chat Home, Keystore Model Config Persistence, Mock HTTP -> Real Binder Notes ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase1AgentE2eUiTest#launchesDirectlyToChatAndSavesEncryptedModelConfigViaSettingsUi \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelConfigPersistedAcrossRestart \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase1AgentE2eUiTest#mockHttpDrivesRealBinderNotesApproveRejectCloudEgressAndRevocation \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Confirm note created by Agent Chat approval is visibly rendered in Notes APP UI
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/notes_phase1_ui.xml
UI_P1_XML="$(adb -s "$SERIAL" shell cat /sdcard/notes_phase1_ui.xml)"
if echo "$UI_P1_XML" | grep -Fq "Phase1_Chat_Approved_Note"; then
  echo "[PASS] Notes APP Compose UI displays 'Phase1_Chat_Approved_Note' created via Agent Chat approval!"
else
  echo "ERROR: Notes APP UI dump did not contain 'Phase1_Chat_Approved_Note'" >&2
  exit 1
fi

echo ""
echo "=== [Phase 2 Todo Standalone Room & Compose UI + Multi-APP Binder & Mock HTTP Cross-APP E2E] ==="
run_instrument "$SERIAL" 2 \
  -e class com.paos.todo.TodoRoomAndToolsTest \
  com.paos.todo.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.todo.TodoUiComposeTest#standaloneTodoCreateFilterAndCompleteFlowWorks \
  com.paos.todo.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase2MultiAppE2eTest#verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Confirm Agent-created todo is visibly rendered in PAOS Todo Compose UI
adb -s "$SERIAL" shell am start -W -n com.paos.todo/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/todo_phase2_ui.xml
UI_P2_XML="$(adb -s "$SERIAL" shell cat /sdcard/todo_phase2_ui.xml)"
if echo "$UI_P2_XML" | grep -Fq "Phase2_Todo_From_Notes_1"; then
  echo "[PASS] Todo APP Compose UI displays 'Phase2_Todo_From_Notes_1' created via Notes -> Todo Agent collaboration!"
else
  echo "ERROR: Todo APP UI dump did not contain 'Phase2_Todo_From_Notes_1'" >&2
  exit 1
fi

# Uninstall Todo APP -> verify Notes remains fully operational -> reinstall Todo APP
safe_uninstall "$SERIAL" com.paos.todo
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase2MultiAppE2eTest#verifyNotesRemainsOperationalWhenTodoIsUninstalled \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" install -r "$TODO_APK"

echo ""
echo "=== [Phase 3 Real Bidirectional Mac Desktop Gateway <-> Android Emulator mTLS E2E] ==="
echo "NOTE: Automated emulator <-> Mac verification uses 10.0.2.2 and adb forward over REAL mTLS HTTPS."
echo "      Physical Android phone Wi-Fi LAN verification (Criterion O) is tracked separately."

./scripts/desktop.sh stop >/dev/null 2>&1 || true
./scripts/desktop.sh start --bind 127.0.0.1 --port 18443

EXCHANGE_HOST_DIR="$PAOS_ENV_ROOT/tmp/phase3-e2e"
mkdir -p "$EXCHANGE_HOST_DIR"
MAC_BUNDLE_HOST="$EXCHANGE_HOST_DIR/mac_bundle.json"
PHONE_BUNDLE_HOST="$EXCHANGE_HOST_DIR/phone_bundle.json"
EXCHANGE_EMU_DIR="/sdcard/Android/data/com.paos.phoneagent/files"

./scripts/desktop.sh cli identity show --endpoint https://10.0.2.2:18443 --bundle-only > "$MAC_BUNDLE_HOST"
adb -s "$SERIAL" shell mkdir -p "$EXCHANGE_EMU_DIR"
adb -s "$SERIAL" push "$MAC_BUNDLE_HOST" "$EXCHANGE_EMU_DIR/mac_bundle.json"

# Step 1: Pair Mac via real Devices Compose UI & export Phone's AndroidKeyStore public Pairing Bundle
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase3CrossDeviceE2eTest#step1PairMacViaDevicesUiAndExportPhoneBundle \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" pull "$EXCHANGE_EMU_DIR/phone_bundle.json" "$PHONE_BUNDLE_HOST"
PHONE_DEV_ID="$(python3 -c "import json; print(json.load(open('$PHONE_BUNDLE_HOST'))['deviceId'])")"
PHONE_CERT_FP="$(python3 -c "import json; print(json.load(open('$PHONE_BUNDLE_HOST'))['certSha256'])")"
echo "Paired Phone Device ID: $PHONE_DEV_ID | Cert FP: ${PHONE_CERT_FP:0:16}..."

# Pair Phone on Mac CLI with explicit SHA-256 fingerprint confirmation & grant Phone access to Mac paos.desktop
./scripts/desktop.sh cli devices revoke --device "$PHONE_DEV_ID" >/dev/null 2>&1 || true
./scripts/desktop.sh cli devices pair --bundle-file "$PHONE_BUNDLE_HOST" --confirm-fingerprint "$PHONE_CERT_FP"
./scripts/desktop.sh cli devices grant --device "$PHONE_DEV_ID" --app paos.desktop --tool desktop.status --egress metadata
./scripts/desktop.sh cli devices grant --device "$PHONE_DEV_ID" --app paos.desktop --tool desktop.demo.list --egress private_content
./scripts/desktop.sh cli devices grant --device "$PHONE_DEV_ID" --app paos.desktop --tool desktop.demo.get --egress private_content

# Step 2 (Scenarios B, C, D): Phone Agent -> Real Mac Desktop Gateway (mTLS) -> Real Todo + Real Notes + Offline Resilience
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase3CrossDeviceE2eTest#step2PhoneAgentCallsRealMacDesktopAndExecutesCrossDeviceCrossAppScenarioC \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Step 3 (Scenario A): Real Mac CLI -> adb forward -> Real Phone Gateway mTLS Server -> Real Binder Notes/Todo + On-Phone Approval + Idempotency + Revocation
adb -s "$SERIAL" forward tcp:18444 tcp:18444
adb -s "$SERIAL" shell rm -f "$EXCHANGE_EMU_DIR/phone_server_ready" "$EXCHANGE_EMU_DIR/mac_cli_phase1_done" "$EXCHANGE_EMU_DIR/phone_revoked_ready" "$EXCHANGE_EMU_DIR/mac_cli_all_done"

P3_STEP3_LOG="$EXCHANGE_HOST_DIR/phase3_step3_instrument.log"
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase3CrossDeviceE2eTest#step3ServePhoneNetworkForRealMacCliWithLiveApprovalAndRevocation \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner > "$P3_STEP3_LOG" 2>&1 &
STEP3_PID=$!

# Wait for Phone Network Server ready marker
READY_OK=0
for _ in $(seq 1 60); do
  if adb -s "$SERIAL" shell "[ -f $EXCHANGE_EMU_DIR/phone_server_ready ] && echo OK" 2>/dev/null | grep -Fq "OK"; then
    READY_OK=1
    break
  fi
  sleep 0.5
done
if [ "$READY_OK" != "1" ]; then
  cat "$P3_STEP3_LOG" >&2
  echo "ERROR: Phone Network Server did not become ready in time!" >&2
  exit 1
fi

echo "--- Running REAL Mac CLI Scenario A commands over mTLS ---"
APPS_OUT="$(./scripts/desktop.sh cli apps list --device "$PHONE_DEV_ID")"
echo "$APPS_OUT"
echo "$APPS_OUT" | grep -Fq "paos.notes"
echo "$APPS_OUT" | grep -Fq "paos.todo"

TOOLS_NOTES_OUT="$(./scripts/desktop.sh cli tools list --device "$PHONE_DEV_ID" --app paos.notes)"
echo "$TOOLS_NOTES_OUT" | grep -Fq "notes.list"
TOOLS_TODO_OUT="$(./scripts/desktop.sh cli tools list --device "$PHONE_DEV_ID" --app paos.todo)"
echo "$TOOLS_TODO_OUT" | grep -Fq "todo.create"

TODO_LIST_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.todo --tool todo.list --args '{"status":"all"}')"
echo "$TODO_LIST_OUT" | grep -Fq "Phase3_Mac_Task_1"

NOTES_LIST_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.notes --tool notes.list --args '{"limit":20}')"
echo "$NOTES_LIST_OUT" | grep -Fq "Phase3_Mac_Summary_Note"
FIRST_NOTE_ID="$(echo "$NOTES_LIST_OUT" | python3 -c "import sys, json; d=json.load(sys.stdin); print(d['output']['items'][0]['noteId'])")"
NOTE_GET_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.notes --tool notes.get --args "{\"noteId\":\"$FIRST_NOTE_ID\"}")"
echo "$NOTE_GET_OUT" | grep -Fq '"status": "SUCCESS"'

# Remote Write: Mac CLI calls todo.create -> approved on Phone UI -> verified replayed on same op-id -> conflict on mutated args!
MAC_CREATE_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.todo --tool todo.create --args '{"title":"Mac_CLI_Created_Todo","priority":"high"}' --op-id mac-e2e-op-1 --write)"
echo "$MAC_CREATE_OUT"
echo "$MAC_CREATE_OUT" | grep -Fq '"status": "SUCCESS"'
MAC_TODO_ID="$(echo "$MAC_CREATE_OUT" | python3 -c "import sys, json; print(json.load(sys.stdin)['output']['todoId'])")"

MAC_REPLAY_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.todo --tool todo.create --args '{"title":"Mac_CLI_Created_Todo","priority":"high"}' --op-id mac-e2e-op-1 --write)"
echo "$MAC_REPLAY_OUT" | grep -Fq '"replayed": true'
echo "$MAC_REPLAY_OUT" | grep -Fq "$MAC_TODO_ID"

set +e
./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.todo --tool todo.create --args '{"title":"Mac_CLI_Conflicting_Title","priority":"high"}' --op-id mac-e2e-op-1 --write >/dev/null 2>&1
CONFLICT_RC=$?
set -e
if [ "$CONFLICT_RC" -eq 0 ]; then
  echo "ERROR: Expected IDEMPOTENCY_CONFLICT when reusing op-id with mutated arguments!" >&2
  exit 1
fi
echo "[PASS] Mac CLI Scenario A read/write/approval/same-key replay/idempotency conflict verified over REAL mTLS!"

# Signal Phone to revoke Mac pairing, wait for revocation marker, then verify Mac CLI is rejected!
adb -s "$SERIAL" shell touch "$EXCHANGE_EMU_DIR/mac_cli_phase1_done"
REVOKED_OK=0
for _ in $(seq 1 40); do
  if adb -s "$SERIAL" shell "[ -f $EXCHANGE_EMU_DIR/phone_revoked_ready ] && echo OK" 2>/dev/null | grep -Fq "OK"; then
    REVOKED_OK=1
    break
  fi
  sleep 0.5
done
[ "$REVOKED_OK" = "1" ]

set +e
./scripts/desktop.sh cli apps list --device "$PHONE_DEV_ID" >/dev/null 2>&1
AFTER_REVOKE_RC=$?
set -e
if [ "$AFTER_REVOKE_RC" -eq 0 ]; then
  echo "ERROR: Revoked Mac was still able to call Phone Gateway!" >&2
  exit 1
fi
echo "[PASS] Unpaired/Revoked Mac immediately rejected over mTLS!"

adb -s "$SERIAL" shell touch "$EXCHANGE_EMU_DIR/mac_cli_all_done"
if ! wait "$STEP3_PID"; then
  cat "$P3_STEP3_LOG" >&2
  exit 1
fi
cat "$P3_STEP3_LOG"

# Confirm Mac CLI-created todo is visibly rendered in PAOS Todo Compose UI!
adb -s "$SERIAL" shell am start -W -n com.paos.todo/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/todo_phase3_ui.xml
UI_P3_XML="$(adb -s "$SERIAL" shell cat /sdcard/todo_phase3_ui.xml)"
if echo "$UI_P3_XML" | grep -Fq "Mac_CLI_Created_Todo"; then
  echo "[PASS] Todo APP Compose UI displays 'Mac_CLI_Created_Todo' created via REAL Mac CLI over mTLS!"
else
  echo "ERROR: Todo APP UI dump did not contain 'Mac_CLI_Created_Todo'" >&2
  exit 1
fi

./scripts/desktop.sh cli devices revoke --device "$PHONE_DEV_ID" >/dev/null 2>&1 || true
./scripts/desktop.sh stop
adb -s "$SERIAL" forward --remove tcp:18444 >/dev/null 2>&1 || true

echo ""
echo "=== [Phase 3.2 Multi-Language Support: Independent Per-App Locale, Chinese Tool Flow, Restart Persistence & Screenshots] ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.notes.NotesLocalizationE2eTest#notesResolvesSystemLocalesSwitchesZhAndEnAndCreatesChineseNote \
  com.paos.notes.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.todo.TodoLocalizationE2eTest#todoResolvesSystemLocalesSwitchesZhAndEnAndCreatesCompletesTodoPreservingDbEnums \
  com.paos.todo.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 2 \
  -e class com.paos.phoneagent.Phase32LocalizationE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Real cold-restart persistence (am force-stop) & 3-APP independent per-app language verification + real screenshots!
SCREENSHOT_DIR="$SCREENSHOTS/phase3_2"
mkdir -p "$SCREENSHOT_DIR"

# 1. Set independent per-app locales: Phone Agent=zh-CN, Notes=en, Todo=zh-CN -> cold restart all 3 APPs!
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales zh-CN
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.notes --locales en
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.todo --locales zh-CN
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
adb -s "$SERIAL" shell am force-stop com.paos.notes
adb -s "$SERIAL" shell am force-stop com.paos.todo

# Verify Phone Agent cold-restarts in Simplified Chinese + capture screenshot
adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p32_agent_zh.xml
AGENT_ZH_XML="$(adb -s "$SERIAL" shell cat /sdcard/p32_agent_zh.xml)"
echo "$AGENT_ZH_XML" | grep -Fq "PAOS 助手"
echo "$AGENT_ZH_XML" | grep -Fq "聊天"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_DIR/phone-agent-zh.png"
echo "[PASS] Phone Agent persisted Simplified Chinese after cold force-stop restart (screenshot saved)."

# Verify Notes stayed independently in English while Phone Agent & Todo are Chinese + capture screenshot
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p32_notes_en.xml
NOTES_EN_XML="$(adb -s "$SERIAL" shell cat /sdcard/p32_notes_en.xml)"
echo "$NOTES_EN_XML" | grep -Fq "PAOS Notes"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_DIR/notes-en.png"
echo "[PASS] Notes remained independently in English after cold restart (screenshot saved)."

# Verify Todo persisted Simplified Chinese after cold restart + capture screenshot
adb -s "$SERIAL" shell am start -W -n com.paos.todo/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p32_todo_zh.xml
TODO_ZH_XML="$(adb -s "$SERIAL" shell cat /sdcard/p32_todo_zh.xml)"
echo "$TODO_ZH_XML" | grep -Fq "PAOS 待办"
echo "$TODO_ZH_XML" | grep -Fq "待完成"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_DIR/todo-zh.png"
echo "[PASS] Todo persisted Simplified Chinese after cold force-stop restart (screenshot saved)."

# 2. Switch opposite languages: Phone Agent=en, Notes=zh-CN, Todo=en -> cold restart & verify + capture screenshots
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales en
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.notes --locales zh-CN
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.todo --locales en
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
adb -s "$SERIAL" shell am force-stop com.paos.notes
adb -s "$SERIAL" shell am force-stop com.paos.todo

adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p32_agent_en.xml
AGENT_EN_XML="$(adb -s "$SERIAL" shell cat /sdcard/p32_agent_en.xml)"
echo "$AGENT_EN_XML" | grep -Fq "PAOS Agent"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_DIR/phone-agent-en.png"

adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p32_notes_zh.xml
NOTES_ZH_XML="$(adb -s "$SERIAL" shell cat /sdcard/p32_notes_zh.xml)"
echo "$NOTES_ZH_XML" | grep -Fq "PAOS 笔记"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_DIR/notes-zh.png"

adb -s "$SERIAL" shell am start -W -n com.paos.todo/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p32_todo_en.xml
TODO_EN_XML="$(adb -s "$SERIAL" shell cat /sdcard/p32_todo_en.xml)"
echo "$TODO_EN_XML" | grep -Fq "PAOS Todo"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_DIR/todo-en.png"
echo "[PASS] Verified all 3 APPs switch independently between zh-CN & en across cold restarts (6 screenshots captured)."

# 3. Restore all 3 APPs to Follow System (empty per-app locale list)
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales ""
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.notes --locales ""
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.todo --locales ""

echo ""
echo "=== [Phase 3.3 Calendar APP, Three-APP Collaboration, UX Fixes & Bilingual Calendar Screenshots] ==="
run_instrument "$SERIAL" 4 \
  -e class com.paos.calendar.CalendarRoomAndToolsTest \
  com.paos.calendar.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.calendar.CalendarUiAndLocalizationE2eTest \
  com.paos.calendar.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 4 \
  -e class com.paos.phoneagent.Phase33CalendarAndTriAppE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Verify Calendar uninstall resilience (Notes & Todo remain fully operational) -> reinstall Calendar
safe_uninstall "$SERIAL" com.paos.calendar
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.CalendarUninstallResilienceE2eTest#verifyNotesAndTodoRemainOperationalWhenCalendarIsUninstalled \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" install -r "$CALENDAR_APK"
adb -s "$SERIAL" install -r "$CALENDAR_TEST_APK"

# Seed visible events via Calendar UI test and capture real bilingual Chinese & English Calendar screenshots + cold-restart persistence
run_instrument "$SERIAL" 1 \
  -e class com.paos.calendar.CalendarUiAndLocalizationE2eTest \
  com.paos.calendar.test/androidx.test.runner.AndroidJUnitRunner

SCREENSHOT_P33_DIR="$SCREENSHOTS/phase3_3"
mkdir -p "$SCREENSHOT_P33_DIR"

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.calendar --locales zh-CN
adb -s "$SERIAL" shell am force-stop com.paos.calendar
adb -s "$SERIAL" shell am start -W -n com.paos.calendar/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p33_cal_zh.xml
CAL_ZH_XML="$(adb -s "$SERIAL" shell cat /sdcard/p33_cal_zh.xml)"
echo "$CAL_ZH_XML" | grep -Fq "PAOS 日历"
echo "$CAL_ZH_XML" | grep -Fq "今天"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P33_DIR/calendar-zh.png"
echo "[PASS] Calendar persisted Simplified Chinese after cold force-stop restart (screenshot saved)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.calendar --locales en
adb -s "$SERIAL" shell am force-stop com.paos.calendar
adb -s "$SERIAL" shell am start -W -n com.paos.calendar/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/p33_cal_en.xml
CAL_EN_XML="$(adb -s "$SERIAL" shell cat /sdcard/p33_cal_en.xml)"
echo "$CAL_EN_XML" | grep -Fq "PAOS Calendar"
echo "$CAL_EN_XML" | grep -Fq "Today"
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P33_DIR/calendar-en.png"
echo "[PASS] Calendar persisted English after cold force-stop restart (screenshot saved)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.calendar --locales ""

echo ""
echo "=== [Phase 3.4 Streaming, Real-Time Events, Encrypted Session History, IME Draft Privacy & Bilingual Screenshots] ==="
run_instrument "$SERIAL" 3 \
  -e class com.paos.phoneagent.Phase34SessionHistoryStreamingAndVoiceE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Cold-restart history persistence check & Phase 3.4 Chinese/English Chat & History screenshots
SCREENSHOT_P34_DIR="$SCREENSHOTS/phase3_4"
mkdir -p "$SCREENSHOT_P34_DIR"

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales zh-CN
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase34ColdRestartHistoryVerifyTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
sleep 2
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P34_DIR/chat-zh.png"
echo "[PASS] Verified encrypted history cold-restart persistence & captured Phase 3.4 Chinese Chat UI screenshot (chat-zh.png)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales en
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
sleep 2
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P34_DIR/chat-en.png"
echo "[PASS] Captured Phase 3.4 English Chat UI screenshot (chat-en.png)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales ""

echo ""
echo "=== [Phase 3.5 Proactive Scheduled Tasks, Real WorkManager Auto-Trigger, Pre-Fixes & Bilingual Screenshots] ==="
run_instrument "$SERIAL" 3 \
  -e class com.paos.phoneagent.Phase35ProactiveAndPreFixesE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

SCREENSHOT_P35_DIR="$SCREENSHOTS/phase3_5"
mkdir -p "$SCREENSHOT_P35_DIR"

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales zh-CN
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase35ColdRestartProactiveVerifyTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" shell am start -W -a com.paos.phoneagent.action.OPEN_PROACTIVE_RUN -n com.paos.phoneagent/.ui.MainActivity --es extra_proactive_task_id "open_tasks_tab_only"
sleep 2
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P35_DIR/tasks-zh.png"
echo "[PASS] Verified encrypted proactive tasks cold-restart persistence & captured Phase 3.5 Chinese Tasks UI screenshot (tasks-zh.png)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales en
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
adb -s "$SERIAL" shell am start -W -a com.paos.phoneagent.action.OPEN_PROACTIVE_RUN -n com.paos.phoneagent/.ui.MainActivity --es extra_proactive_task_id "open_tasks_tab_only"
sleep 2
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P35_DIR/tasks-en.png"
echo "[PASS] Captured Phase 3.5 English Tasks UI screenshot (tasks-en.png)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales ""

echo ""
echo "=== [Phase 3.6 Long-Term Memory Engine, Phase 3.5 Pre-Fixes & Bilingual Screenshots] ==="
run_instrument "$SERIAL" 5 \
  -e class com.paos.phoneagent.Phase36MemoryAndPreFixesE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

SCREENSHOT_P36_DIR="$SCREENSHOTS/phase3_6"
mkdir -p "$SCREENSHOT_P36_DIR"

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales zh-CN
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase36ColdRestartMemoryVerifyTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" shell am start -W -a com.paos.phoneagent.action.OPEN_MEMORY_SCREEN -n com.paos.phoneagent/.ui.MainActivity
sleep 2
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P36_DIR/memory-zh.png"
echo "[PASS] Verified encrypted memory cold-restart persistence & captured Phase 3.6 Chinese Memory UI screenshot (memory-zh.png)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales en
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
adb -s "$SERIAL" shell am start -W -a com.paos.phoneagent.action.OPEN_MEMORY_SCREEN -n com.paos.phoneagent/.ui.MainActivity
sleep 2
adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P36_DIR/memory-en.png"
echo "[PASS] Captured Phase 3.6 English Memory UI screenshot (memory-en.png)."

adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales ""

echo ""
echo "=== [Phase 3.7 Real On-Device LLM (LiteRT-LM + Qwen2.5-1.5B-Instruct), Hybrid Router, Offline Mode & Screenshots] ==="
LOCAL_MODEL_HOST="$PAOS_ENV_ROOT/models/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
if [ -f "$LOCAL_MODEL_HOST" ]; then
  echo "Staging real on-device model to emulator (/data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm)..."
  adb -s "$SERIAL" push "$LOCAL_MODEL_HOST" /data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm
  run_instrument "$SERIAL" 4 \
    -e class com.paos.phoneagent.Phase37OnDeviceLlmAndHybridE2eTest \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  echo "--- Phase 3.7 Measured On-Device Benchmark & Tool Calling Logs ---"
  adb -s "$SERIAL" logcat -d -s PAOS_PHASE37_BENCHMARK:I PAOS_PHASE37_TOOL:I || true

  SCREENSHOT_P37_DIR="$SCREENSHOTS/phase3_7"
  mkdir -p "$SCREENSHOT_P37_DIR"

  adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales zh-CN
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
  adb -s "$SERIAL" shell am start -W -a com.paos.phoneagent.action.OPEN_SETTINGS_SCREEN -n com.paos.phoneagent/.ui.MainActivity
  sleep 2
  adb -s "$SERIAL" shell input swipe 540 1600 540 900 300 || true
  sleep 1
  adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P37_DIR/settings-local-zh.png"
  echo "[PASS] Captured Phase 3.7 Chinese Local Model Settings screenshot (settings-local-zh.png)."

  adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales en
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
  adb -s "$SERIAL" shell am start -W -a com.paos.phoneagent.action.OPEN_SETTINGS_SCREEN -n com.paos.phoneagent/.ui.MainActivity
  sleep 2
  adb -s "$SERIAL" shell input swipe 540 1600 540 900 300 || true
  sleep 1
  adb -s "$SERIAL" exec-out screencap -p > "$SCREENSHOT_P37_DIR/settings-local-en.png"
  echo "[PASS] Captured Phase 3.7 English Local Model Settings screenshot (settings-local-en.png)."

  adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales ""
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent || true
  adb -s "$SERIAL" shell am kill-all || true
  sleep 1

  echo ""
  echo "=== [Phase 3.7.1 P1 Policy/Revocation, Real 3-APP On-Device Tool Calling & Genuine OS Offline E2E] ==="
  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase371HardeningAndRealToolE2eTest#test1_p1UnifiedPolicyAndLiveRevocationAcrossAllEntryPoints \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase371HardeningAndRealToolE2eTest#test2_realOnDeviceQwenToolCallingSeparatelyForNotesTodoAndCalendar \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  echo "--- Disabling Android OS Wi-Fi & Mobile Data for genuine offline verification (NO test override!) ---"
  adb -s "$SERIAL" shell svc wifi disable || true
  adb -s "$SERIAL" shell svc data disable || true
  sleep 3

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase371HardeningAndRealToolE2eTest#test3_realOsOfflineWithoutTestOverrideRunsLocalChatAndToolCalling \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  echo "--- Re-enabling Android OS Wi-Fi & Mobile Data ---"
  adb -s "$SERIAL" shell svc wifi enable || true
  adb -s "$SERIAL" shell svc data enable || true
  sleep 2

  echo "--- Phase 3.7.1 Security, Per-APP Tool Audit & Genuine Offline Logs ---"
  adb -s "$SERIAL" logcat -d -s PAOS_PHASE371_SECURITY:I PAOS_PHASE371_TOOL_AUDIT:I PAOS_PHASE371_OFFLINE:I || true

  echo ""
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent || true
  adb -s "$SERIAL" shell am kill-all || true
  sleep 1
  echo "=== [Phase 3.7.2 Request-Level Permit, Retroactive Privilege Denial, Keystore Key Rotation & Fixed/Open-Ended Real Tool Regression] ==="
  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase372SecurityAndToolRegressionE2eTest#test1_e2eRetroactivePrivilegeDenialNonResurrectionAndKeystoreCredentialRotation \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase372SecurityAndToolRegressionE2eTest#test2_e2eRealOnDeviceToolCallingFixedBenchmarkAndOpenEndedRegression \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  echo "--- Phase 3.7.2 Security & Fixed vs Open-Ended Real On-Device Tool Audit Logs ---"
  adb -s "$SERIAL" logcat -d -s PAOS_PHASE372_SECURITY:I PAOS_PHASE372_TOOL_AUDIT:I || true

  echo ""
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent || true
  adb -s "$SERIAL" shell am kill-all || true
  sleep 1
  echo "=== [Phase 3.8 Productization, 5-Tab IA, Unified Permission Center, Real pm clear Instance Generation, Afternoon Schedule Fix & In-Place Upgrade E2E] ==="
  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test1_onboardingSkipCompleteAndUpgradePreservation \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test2_fiveTabsDashboardAppsDetailTasksMemoryPermissionCenterAndTheme \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test3_realBinderInstanceGenerationBeforePmClear \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  echo "--- Running REAL Android OS 'pm clear com.paos.notes' to verify live Binder instanceGeneration rotation ---"
  safe_clear_notes
  sleep 1

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test4_afterRealPmClearVerifyLiveInstanceGenerationChanged \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test5_afternoonScheduleQueryLocalReadAndWriteMutationsBlockedOnRealQwen \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  echo "--- Running REAL in-place upgrade via ./scripts/install.sh (adb install -r) + cold force-stop ---"
  ./scripts/emulator.sh verify-serial "$SERIAL"
  ./scripts/install.sh --serial "$SERIAL"
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
  sleep 1

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test6_verifyInPlaceUpgradePreservedUserDataAndSkippedOnboarding \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test7_captureAllPhase38EmulatorScreenshots \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  SCREENSHOT_P38_DIR="$SCREENSHOTS/phase3_8"
  mkdir -p "$SCREENSHOT_P38_DIR"
  adb -s "$SERIAL" pull /sdcard/Android/data/com.paos.phoneagent/files/p38_shots/. "$SCREENSHOT_P38_DIR/" || true
  ls -lh "$SCREENSHOT_P38_DIR" || true

  echo "--- Phase 3.8 Productization & Security E2E Logs ---"
  adb -s "$SERIAL" logcat -d -s PAOS_PHASE38_E2E:I || true

  echo ""
  echo "=== [Phase 3.8.1 Final MVP Security Acceptance: Full Real mTLS + pm clear + Replay E2E & Memory Privacy Closure] ==="
  P381_EXCHANGE="/sdcard/Android/data/com.paos.phoneagent/files"
  adb -s "$SERIAL" shell "rm -f $P381_EXCHANGE/p381_ready_for_pm_clear $P381_EXCHANGE/p381_pm_clear_done"
  (
    for _ in $(seq 1 120); do
      if adb -s "$SERIAL" shell "[ -f $P381_EXCHANGE/p381_ready_for_pm_clear ] && echo YES || echo NO" 2>/dev/null | grep -q YES; then
        echo "--- [Phase 3.8.1 Host Watcher] Running REAL 'adb shell pm clear com.paos.notes' while SAME PhoneGateway & mTLS server stay active! ---"
        safe_clear_notes
        sleep 1
        adb -s "$SERIAL" shell "printf 'PM_CLEAR_DONE' > $P381_EXCHANGE/p381_pm_clear_done"
        exit 0
      fi
      sleep 0.5
    done
    echo "ERROR: Phase 3.8.1 timed out waiting for the pm clear request." >&2
    exit 1
  ) &
  P381_WATCHER_PID=$!

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase381FinalAcceptanceE2eTest#test1_e2eRealMtlsRemoteWriteReplayThenPmClearRejectsOldOperation \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
  wait "$P381_WATCHER_PID"
  P381_WATCHER_PID=""

  run_instrument "$SERIAL" 1 \
    -e class com.paos.phoneagent.Phase381FinalAcceptanceE2eTest#test2_e2eRealAndroidMemoryHistoryReloadAndEditRevocationTrapCheck \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

  echo "--- Phase 3.8.1 Real mTLS + pm clear & Memory Privacy E2E Logs ---"
  adb -s "$SERIAL" logcat -d -s PAOS_PHASE381_MTLS_PMCLEAR:I PAOS_PHASE381_MEM_E2E:I || true

  adb -s "$SERIAL" shell rm -f /data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm || true
else
  echo "WARNING: Real model not found at $LOCAL_MODEL_HOST; Phase 3.7 through 3.8.1 were NOT run."
fi

echo ""
echo "=== [Phase 3.9 Autonomous Planning, Dynamic Replanning, Encrypted Checkpoint Recovery & Bilingual Plan Card UI] ==="
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent || true
sleep 1
run_instrument "$SERIAL" 2 \
  -e class com.paos.phoneagent.Phase39AutonomousAgentE2eTest \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

SCREENSHOT_P39_DIR="$SCREENSHOTS/phase3_9"
mkdir -p "$SCREENSHOT_P39_DIR"
adb -s "$SERIAL" pull /sdcard/Android/data/com.paos.phoneagent/files/p39_shots/. "$SCREENSHOT_P39_DIR/" || true
ls -lh "$SCREENSHOT_P39_DIR" || true
echo "--- Phase 3.9 Autonomous Agent E2E Logs ---"
adb -s "$SERIAL" logcat -d -s PAOS_PHASE39_E2E:I || true

echo ""
echo "=== [Phase 3.9.1] Room v4->v5 Migration, Encrypted Operation Ledger, Cross-Provider Trap & Real Force-Stop Crash Recovery ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test1_roomMigration4To5EncryptedLedgerAndDeletedCheckpointTombstone \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test2_realCrossProviderTrapAndInstanceGenerationBlockOnAndroid \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

# Real two-process crash-kill test: seed committed write + encrypted ledger + v2 checkpoint -> am force-stop -> cold-start recover!
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3a_seedRealCrashWindowBeforeForceStop \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo "  Simulating hard process death via adb shell am force-stop com.paos.phoneagent..."
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 3.9.2] Real Room Ledger Corruption Fail-Closed & Real PAOS Notes Identical-Args Independent Writes ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test4_phase392CorruptedLedgerRowFailClosedAndIdenticalArgsNotesInRealRoomDb \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Phase 3.10] Real PAOS Notes Excess Same-Step Duplicate Block & Multi-Turn Todo Follow-Up E2E ==="
run_instrument "$SERIAL" 1 \
  -e class com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test5_phase310ExcessSameStepDuplicateNotesBlockedAndMultiTurnTodoFollowUp \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner

echo ""
echo "=== [Privacy Check] Verify Private Note/Todo/Calendar/Chat/Proactive/Memory Bodies & API Keys Never Logged to Logcat ==="
LOGCAT_DUMP="$(adb -s "$SERIAL" logcat -d)"
for secret in \
  "Typed_via_real_Notes_Compose_UI" \
  "Created_via_Phone_Agent_UI" \
  "Created_by_Agent_via_real_Binder_after_UI_approval" \
  "PRIVATE_PHASE1_1_ISOLATION_TOKEN_6021" \
  "TODO_PRIVATE_SECRET_PHASE2_8841" \
  "PROJECT_ALPHA_BODY_MILESTONE_SHIP_V044_" \
  "PRIVATE_CHAT_BODY_SECRET_TOKEN_" \
  "P34_PRIVATE_IME_DRAFT" \
  "P383_PRIVATE_MEMORY_BODY" \
  "PROACTIVE_RULE_URGENT_TODO_" \
  "PROACTIVE_SECRET_INSTRUCTION_LOCAL_RULE_" \
  "DERIVED_NOTE_SUMMARY_SECRET_" \
  "LEGACY_UNKNOWN_ORIGIN_SECRET_" \
  "DO_NOT_SHOW_REASONING" \
  "sk-paos-keystore-verify-secret-42" \
  "sk-mock-local-e2e-key" \
  "sk-phase2-mock-key" \
  "sk-phase3-mock-key" \
  "sk-p32-test-key" \
  "sk-scen-a" \
  "sk-tri-app" \
  "sk-scen-d" \
  "sk-ram-only-draft-999" \
  "sk-p34-triapp-secret" \
  "sk-p34-enc-audit-secret-" \
  "sk-p35-zero-http-secret-" \
  "sk-p35-ai-secret-" \
  "PARTIAL_STREAM_RESIDUE_SECRET_" \
  "PRIVATE_MEM_CONTENT_EVENING_RUN_" \
  "PRIVATE_MEM_SUBJECT_" \
  "UNRELATED_COOKING_SECRET_9911_" \
  "PRIVATE_MEM_REVOCATION_TOKEN_" \
  "DEEP_WORK_MORNING_PREF_" \
  "FOREGROUND_ONLY_MEM_SECRET_7722_" \
  "sk-p36-forbidden-memory-key-1234567890" \
  "sk-p36-stream-rev-" \
  "sk-p36-zero-http-" \
  "sk-p36-scen-a-" \
  "sk-p36-scen-c-" \
  "sk-p36-bg-mem-" \
  "sk-phase37-offline-trap-key" \
  "sk-p37-tool-trap" \
  "sk-p37-hybrid-key" \
  "sk-p371-trap-secret-key" \
  "sk-p371-tool-trap" \
  "sk-p372-e2e-v1" \
  "sk-p372-e2e-v2" \
  "sk-p372-tool-trap" \
  "sk-p38-trap-key" \
  "sk-android-mem-381" \
  "ANDROID_HIST_MEM_381_" \
  "ANDROID_EDIT_V2_UNSEEN_381" \
  "P39_SECRET_CHECKPOINT_GOAL_" \
  "sk-p39-e2e-secret-" \
  "sk-p39-resume-e2e-" \
  "SECRET_P391_GOAL_" \
  "SECRET_OBJ_ID_" \
  "sk-p391-trap-b-" \
  "sk-crash-seed-" \
  "sk-crash-recover-key" \
  "sk-p310-e2e-key" \
  "OnlyOneAllowed_" \
  "BEGIN PRIVATE KEY"; do
  if grep -Fq "$secret" <<< "$LOGCAT_DUMP"; then
    echo "ERROR: A sensitive secret/body leaked into logcat!" >&2
    exit 1
  fi
done
echo "[PASS] Zero private note/todo/calendar/chat/proactive bodies, API keys, or private keys found in Logcat."

echo ""
echo "=== EXECUTED E2E CHECKS PASSED (including Phase 3.8.2, Phase 3.8.3, Phase 3.9, Phase 3.9.1, Phase 3.9.2 and Phase 3.10) ==="
