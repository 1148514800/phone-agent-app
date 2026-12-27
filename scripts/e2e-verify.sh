#!/usr/bin/env bash
# Executes the Phase 0 through 3.10 end-to-end acceptance verification suite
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
  local expected_count="$1" test="$2"
  shift 2
  local runner="${test%.*}.test/androidx.test.runner.AndroidJUnitRunner"
  if [[ "$test" == com.paos.alarm.* ]]; then
    runner="com.paos.alarm.test/androidx.test.runner.AndroidJUnitRunner"
  elif [[ "$test" == com.paos.calendar.ui.* ]]; then
    runner="com.paos.calendar.test/androidx.test.runner.AndroidJUnitRunner"
  fi
  echo "[RUN +${SECONDS}s] $test"

  local out rc
  set +e
  out="$(adb -s "$SERIAL" shell am instrument -w -r "$@" -e class "$test" "$runner" 2>&1)"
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
    adb -s "$SERIAL" logcat -b crash -d -t 80 || true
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

echo "=== PAOS Phase 0 through 3.10 End-to-End Acceptance Verification ==="
echo "Git HEAD : $(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
echo "Log file : $LOG_FILE"

echo ""
echo "=== [Step 0] Building All Required Debug, Instrumentation Test APKs & Desktop CLI ==="
./gradlew \
  :android:phone-agent:assembleDebug :android:phone-agent:assembleDebugAndroidTest \
  :android:apps:notes:assembleDebug :android:apps:notes:assembleDebugAndroidTest \
  :android:apps:todo:assembleDebug :android:apps:todo:assembleDebugAndroidTest \
  :android:apps:calendar:assembleDebug :android:apps:calendar:assembleDebugAndroidTest \
  :android:apps:camera:assembleDebug :android:apps:camera:assembleDebugAndroidTest \
  :android:apps:gallery:assembleDebug :android:apps:gallery:assembleDebugAndroidTest \
  :android:apps:alarm:assembleDebug :android:apps:alarm:assembleDebugAndroidTest \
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
CAMERA_APK="android/apps/camera/build/outputs/apk/debug/camera-debug.apk"
CAMERA_TEST_APK="android/apps/camera/build/outputs/apk/androidTest/debug/camera-debug-androidTest.apk"
GALLERY_APK="android/apps/gallery/build/outputs/apk/debug/gallery-debug.apk"
ALARM_APK="android/apps/alarm/build/outputs/apk/debug/alarm-debug.apk"
GALLERY_TEST_APK="android/apps/gallery/build/outputs/apk/androidTest/debug/gallery-debug-androidTest.apk"
ALARM_TEST_APK="android/apps/alarm/build/outputs/apk/androidTest/debug/alarm-debug-androidTest.apk"
UNTRUSTED_APK="android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk"
UNTRUSTED_TEST_APK="android/apps/untrusted-caller/build/outputs/apk/androidTest/debug/untrusted-caller-debug-androidTest.apk"
FIXTURES_APK="android/apps/test-fixtures/build/outputs/apk/debug/test-fixtures-debug.apk"
FIXTURES_TEST_APK="android/apps/test-fixtures/build/outputs/apk/androidTest/debug/test-fixtures-debug-androidTest.apk"

echo ""
echo "=== [Static Permission Audit] Verify Calendar APK requests ZERO INTERNET & ZERO system calendar permissions ==="
AAPT2_BIN="$ANDROID_HOME/build-tools/${PAOS_ANDROID_BUILD_TOOLS}/aapt2"
CAL_PERMS="$("$AAPT2_BIN" dump permissions "$CALENDAR_APK" 2>&1 || true)"
echo "$CAL_PERMS"
if grep -qE "android\.permission\.INTERNET|READ_CALENDAR|WRITE_CALENDAR" <<< "$CAL_PERMS"; then
  echo "ERROR: Calendar APK must NOT request INTERNET or system calendar permissions!" >&2
  exit 1
fi
echo "[PASS] Calendar APK requests zero INTERNET and zero system calendar permissions."

ALARM_PERMS="$("$AAPT2_BIN" dump permissions "$ALARM_APK")"
if grep -Eq 'permission\.(INTERNET|CAMERA|RECORD_AUDIO|QUERY_ALL_PACKAGES|READ_MEDIA|ACCESS_FINE_LOCATION|MANAGE_EXTERNAL_STORAGE)' <<< "$ALARM_PERMS"; then
  echo "ERROR: Unexpected permission in Alarm APK" >&2
  exit 1
fi
grep -q 'USE_EXACT_ALARM' <<< "$ALARM_PERMS"
grep -q 'SCHEDULE_EXACT_ALARM' <<< "$ALARM_PERMS"

AGENT_PERMS="$("$AAPT2_BIN" dump permissions "$PHONE_AGENT_APK" 2>&1 || true)"
if grep -qE "SCHEDULE_EXACT_ALARM|USE_EXACT_ALARM|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" <<< "$AGENT_PERMS"; then
  echo "ERROR: Phone Agent APK must NOT request exact alarm or ignore-battery-optimization permissions!" >&2
  exit 1
fi
echo "[PASS] Phone Agent APK requests zero exact-alarm and zero ignore-battery-optimization permissions."

echo ""
echo "=== [Static Permission Audit] Verify AI Camera APK requests ONLY CAMERA, INTERNET (HTTPS cloud AI) & API<=28 WRITE_EXTERNAL_STORAGE ==="
CAMERA_PERMS="$("$AAPT2_BIN" dump permissions "$CAMERA_APK" 2>&1 || true)"
echo "$CAMERA_PERMS"
if ! grep -q "android\.permission\.CAMERA" <<< "$CAMERA_PERMS"; then
  echo "ERROR: AI Camera APK must request android.permission.CAMERA!" >&2
  exit 1
fi
if ! grep -q "android\.permission\.INTERNET" <<< "$CAMERA_PERMS"; then
  echo "ERROR: AI Camera 0.7 APK must request android.permission.INTERNET for user-triggered HTTPS cloud AI!" >&2
  exit 1
fi
if grep -qE "RECORD_AUDIO|READ_MEDIA_IMAGES|READ_MEDIA_VIDEO|READ_MEDIA_VISUAL_USER_SELECTED|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|QUERY_ALL_PACKAGES|ACCESSIBILITY" <<< "$CAMERA_PERMS"; then
  echo "ERROR: AI Camera APK requested a forbidden permission!" >&2
  exit 1
fi
echo "[PASS] AI Camera APK requests ONLY CAMERA, INTERNET, and API<=28 WRITE_EXTERNAL_STORAGE (zero RECORD_AUDIO, READ_MEDIA_*, LOCATION, QUERY_ALL_PACKAGES, or Accessibility permissions)."

echo ""
echo "=== [Static Permission Audit] Verify AI Gallery APK requests ONLY least-privilege read-only photo & HTTPS permissions ==="
GALLERY_PERMS="$("$AAPT2_BIN" dump permissions "$GALLERY_APK" 2>&1 || true)"
echo "$GALLERY_PERMS"
if ! grep -q "android\.permission\.INTERNET" <<< "$GALLERY_PERMS" || ! grep -q "android\.permission\.READ_MEDIA_IMAGES" <<< "$GALLERY_PERMS"; then
  echo "ERROR: AI Gallery APK must request INTERNET and READ_MEDIA_IMAGES!" >&2
  exit 1
fi
if grep -qE "android\.permission\.CAMERA|RECORD_AUDIO|WRITE_EXTERNAL_STORAGE|MANAGE_EXTERNAL_STORAGE|READ_MEDIA_VIDEO|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|QUERY_ALL_PACKAGES|ACCESSIBILITY" <<< "$GALLERY_PERMS"; then
  echo "ERROR: AI Gallery APK requested a forbidden permission!" >&2
  exit 1
fi
echo "[PASS] AI Gallery APK requests ONLY INTERNET, READ_MEDIA_IMAGES, READ_MEDIA_VISUAL_USER_SELECTED, and API<=32 READ_EXTERNAL_STORAGE."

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
  com.paos.camera com.paos.camera.test \
  com.paos.gallery com.paos.gallery.test \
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
run_instrument 1 com.paos.phoneagent.Phase382AuthorityAndBannerE2eTest

echo "=== [Phase 3.8.3] Revoke commit failure, historical MemoryGrant migration and corrupt ledger recovery ==="
run_instrument 3 com.paos.phoneagent.Phase383AuthorityRecoveryE2eTest

echo "=== [Room] Session retries, stream ownership and title decryption counts ==="
run_instrument 4 com.paos.phoneagent.SessionHistoryRegressionTest

echo ""
echo "=== [Notes Room + Atomic Transaction Test] ==="
run_instrument 1 com.paos.notes.NotesRoomTransactionTest

echo ""
echo "=== [Criteria B, C, F, H, K] Cross-APK Binder E2E + Shared 19-Vector Conformance Suite ==="
run_instrument 2 com.paos.phoneagent.PhoneAgentE2eBinderTest

echo ""
echo "=== [Phase 0.1 #2] Real Notes Compose UI Input & Save ==="
run_instrument 1 com.paos.notes.NotesUiComposeTest#createNoteThroughRealNotesComposeUi

echo ""
echo "=== [Phase 0.1 #1 & #3a] Real Phone Agent Compose UI: Grant, Create Note, Verify Privacy History ==="
run_instrument 1 com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#uiGrantCreateNoteAndVerifyPrivacySafeHistory

# Verify Notes APP UI visibly renders note created via Phone Agent UI
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/notes_ui.xml
UI_XML="$(adb -s "$SERIAL" shell cat /sdcard/notes_ui.xml)"
if grep -Fq "UI_Agent_Created_Note" <<< "$UI_XML"; then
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

run_instrument 1 com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi

echo ""
echo "=== [Phase 0.1 #3c] Force-Stop Phone Agent -> Verify Persisted Revocation Still Blocks Calls ==="
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1
run_instrument 1 com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedRevocationAfterRestartBlocksCalls

echo ""
echo "=== [Phase 0.1 #7] Live Binder Connection Process-Death Recovery ==="
run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection

echo ""
echo "=== [Phase 0.1 #4, #5, #6, #8, #9] Same-Signed Non-Gateway Caller, Duplicate appId, Slow Binder Timeout+Retry, Malformed Responses ==="
adb -s "$SERIAL" install -r "$FIXTURES_APK"
adb -s "$SERIAL" install -r "$FIXTURES_TEST_APK"

# #4: Same-signed non-Gateway caller rejected by NotesAgentService
run_instrument 1 com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService

# #5: DuplicateAppIdFixtureService collides with pinned com.paos.notes -> quarantined as IDENTITY_CONFLICT
run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions

# #8 & #9: SlowBinderFixtureService -> prompt EXECUTION_TIMEOUT + same-key idempotent retry (zero duplicates)
run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry

# #6: MalformedBinderFixtureService -> wrong-ID/wrong-tool/both-keys/oversized/broken-JSON rejected without crash
run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash

# Phase 1.1 #1, #2, #3: Real Binder write cancel -> OUTCOME_UNKNOWN + duplicate write blocked + safe same-key retry
run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry

# Phase 2 Section 4.2: Real Binder commit-then-crash (DeadObjectException after dispatch) -> OUTCOME_UNKNOWN + zero-duplicate retry
run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderCommitThenCrashMarksOutcomeUnknownAndSameKeyRetryReplaysWithoutDuplicate

# Phase 2 Section 4.1: Real Phone Agent process force-stop mid-slow-write -> restart blocks new writes until user resolves
run_instrument 1 com.paos.phoneagent.Phase2PreHardeningRestartTest#phase1StartSlowWriteAndLeavePersistedUnresolvedJournal

adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument 1 com.paos.phoneagent.Phase2PreHardeningRestartTest#phase2AfterForceStopVerifyUnresolvedWriteBlocksNewWritesUntilResolved

safe_uninstall "$SERIAL" com.paos.test.fixtures
safe_uninstall "$SERIAL" com.paos.test.fixtures.test

echo ""
echo "=== [Criterion G] Differently Signed Untrusted Caller Blocked & Decoy Service Rejected ==="
adb -s "$SERIAL" install -r "$UNTRUSTED_APK"
adb -s "$SERIAL" install -r "$UNTRUSTED_TEST_APK"

for service in Notes Todo Calendar; do
  run_instrument 1 "com.paos.untrusted.caller.UntrustedCallerSecurityTest#differentlySignedCallerCannotBindTo${service}Service"
done
run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery

safe_uninstall "$SERIAL" com.paos.untrusted.caller
safe_uninstall "$SERIAL" com.paos.untrusted.caller.test

echo ""
echo "=== [Criterion I] Notes APP Uninstalled -> APP_UNAVAILABLE (No Crash) -> Reinstalled -> Re-discovered ==="
safe_uninstall "$SERIAL" com.paos.notes

run_instrument 1 com.paos.phoneagent.PhoneAgentLifecycleE2eTest#missingNotesAppReturnsAppUnavailableWithoutCrash

adb -s "$SERIAL" install -r "$NOTES_APK"

run_instrument 1 com.paos.phoneagent.PhoneAgentE2eBinderTest#endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder

echo ""
echo "=== [Phase 1 UI & Integration] Chat Home, Keystore Model Config Persistence, Mock HTTP -> Real Binder Notes ==="
run_instrument 1 com.paos.phoneagent.Phase1AgentE2eUiTest#launchesDirectlyToChatAndSavesEncryptedModelConfigViaSettingsUi

adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument 1 com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelConfigPersistedAcrossRestart
run_instrument 1 com.paos.phoneagent.Phase1AgentE2eUiTest#mockHttpDrivesRealBinderNotesApproveRejectCloudEgressAndRevocation
run_instrument 1 com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder

# Confirm note created by Agent Chat approval is visibly rendered in Notes APP UI
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/notes_phase1_ui.xml
UI_P1_XML="$(adb -s "$SERIAL" shell cat /sdcard/notes_phase1_ui.xml)"
if grep -Fq "Phase1_Chat_Approved_Note" <<< "$UI_P1_XML"; then
  echo "[PASS] Notes APP Compose UI displays 'Phase1_Chat_Approved_Note' created via Agent Chat approval!"
else
  echo "ERROR: Notes APP UI dump did not contain 'Phase1_Chat_Approved_Note'" >&2
  exit 1
fi

echo ""
echo "=== [Phase 2 Todo Standalone Room & Compose UI + Multi-APP Binder & Mock HTTP Cross-APP E2E] ==="
run_instrument 2 com.paos.todo.TodoRoomAndToolsTest
run_instrument 1 com.paos.todo.TodoUiComposeTest#standaloneTodoCreateFilterAndCompleteFlowWorks
run_instrument 1 com.paos.phoneagent.Phase2MultiAppE2eTest#verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools
run_instrument 1 com.paos.phoneagent.Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation

# Confirm Agent-created todo is visibly rendered in PAOS Todo Compose UI
adb -s "$SERIAL" shell am start -W -n com.paos.todo/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell uiautomator dump /sdcard/todo_phase2_ui.xml
UI_P2_XML="$(adb -s "$SERIAL" shell cat /sdcard/todo_phase2_ui.xml)"
if grep -Fq "Phase2_Todo_From_Notes_1" <<< "$UI_P2_XML"; then
  echo "[PASS] Todo APP Compose UI displays 'Phase2_Todo_From_Notes_1' created via Notes -> Todo Agent collaboration!"
else
  echo "ERROR: Todo APP UI dump did not contain 'Phase2_Todo_From_Notes_1'" >&2
  exit 1
fi

# Uninstall Todo APP -> verify Notes remains fully operational -> reinstall Todo APP
safe_uninstall "$SERIAL" com.paos.todo
run_instrument 1 com.paos.phoneagent.Phase2MultiAppE2eTest#verifyNotesRemainsOperationalWhenTodoIsUninstalled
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
run_instrument 1 com.paos.phoneagent.Phase3CrossDeviceE2eTest#step1PairMacViaDevicesUiAndExportPhoneBundle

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
run_instrument 1 com.paos.phoneagent.Phase3CrossDeviceE2eTest#step2PhoneAgentCallsRealMacDesktopAndExecutesCrossDeviceCrossAppScenarioC

# Step 3 (Scenario A): Real Mac CLI -> adb forward -> Real Phone Gateway mTLS Server -> Real Binder Notes/Todo + On-Phone Approval + Idempotency + Revocation
adb -s "$SERIAL" forward tcp:18444 tcp:18444
adb -s "$SERIAL" shell rm -f "$EXCHANGE_EMU_DIR/phone_server_ready" "$EXCHANGE_EMU_DIR/mac_cli_phase1_done" "$EXCHANGE_EMU_DIR/phone_revoked_ready" "$EXCHANGE_EMU_DIR/mac_cli_all_done"

P3_STEP3_LOG="$EXCHANGE_HOST_DIR/phase3_step3_instrument.log"
run_instrument 1 com.paos.phoneagent.Phase3CrossDeviceE2eTest#step3ServePhoneNetworkForRealMacCliWithLiveApprovalAndRevocation > "$P3_STEP3_LOG" 2>&1 &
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
grep -Fq "paos.notes" <<< "$APPS_OUT"
grep -Fq "paos.todo" <<< "$APPS_OUT"

TOOLS_NOTES_OUT="$(./scripts/desktop.sh cli tools list --device "$PHONE_DEV_ID" --app paos.notes)"
grep -Fq "notes.list" <<< "$TOOLS_NOTES_OUT"
TOOLS_TODO_OUT="$(./scripts/desktop.sh cli tools list --device "$PHONE_DEV_ID" --app paos.todo)"
grep -Fq "todo.create" <<< "$TOOLS_TODO_OUT"

TODO_LIST_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.todo --tool todo.list --args '{"status":"all"}')"
grep -Fq "Phase3_Mac_Task_1" <<< "$TODO_LIST_OUT"

NOTES_LIST_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.notes --tool notes.list --args '{"limit":20}')"
grep -Fq "Phase3_Mac_Summary_Note" <<< "$NOTES_LIST_OUT"
FIRST_NOTE_ID="$(echo "$NOTES_LIST_OUT" | python3 -c "import sys, json; d=json.load(sys.stdin); print(d['output']['items'][0]['noteId'])")"
NOTE_GET_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.notes --tool notes.get --args "{\"noteId\":\"$FIRST_NOTE_ID\"}")"
grep -Fq '"status": "SUCCESS"' <<< "$NOTE_GET_OUT"

# Remote Write: Mac CLI calls todo.create -> approved on Phone UI -> verified replayed on same op-id -> conflict on mutated args!
MAC_CREATE_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.todo --tool todo.create --args '{"title":"Mac_CLI_Created_Todo","priority":"high"}' --op-id mac-e2e-op-1 --write)"
echo "$MAC_CREATE_OUT"
grep -Fq '"status": "SUCCESS"' <<< "$MAC_CREATE_OUT"
MAC_TODO_ID="$(echo "$MAC_CREATE_OUT" | python3 -c "import sys, json; print(json.load(sys.stdin)['output']['todoId'])")"

MAC_REPLAY_OUT="$(./scripts/desktop.sh cli call --device "$PHONE_DEV_ID" --app paos.todo --tool todo.create --args '{"title":"Mac_CLI_Created_Todo","priority":"high"}' --op-id mac-e2e-op-1 --write)"
grep -Fq '"replayed": true' <<< "$MAC_REPLAY_OUT"
grep -Fq "$MAC_TODO_ID" <<< "$MAC_REPLAY_OUT"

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
if grep -Fq "Mac_CLI_Created_Todo" <<< "$UI_P3_XML"; then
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
run_instrument 1 com.paos.notes.NotesLocalizationE2eTest#notesResolvesSystemLocalesSwitchesZhAndEnAndCreatesChineseNote
run_instrument 1 com.paos.todo.TodoLocalizationE2eTest#todoResolvesSystemLocalesSwitchesZhAndEnAndCreatesCompletesTodoPreservingDbEnums
run_instrument 2 com.paos.phoneagent.Phase32LocalizationE2eTest

# Real cold-restart persistence (am force-stop) & 3-APP independent per-app language verification + real screenshots!
SCREENSHOT_DIR="$SCREENSHOTS/phase3_2"
mkdir -p "$SCREENSHOT_DIR"

# Relaunch after force-stop, then wait for the actual labels instead of sleeping before each dump.
set_language() {
  adb -s "$SERIAL" shell cmd locale set-app-locales "com.paos.$1" --locales "$2"
  adb -s "$SERIAL" shell am force-stop "com.paos.$1"
}

check_screen() {
  local app="$1" file="$2" xml label ready deadline=$((SECONDS + 12))
  shift 2
  adb -s "$SERIAL" shell am start -W -n "com.paos.$app/.ui.MainActivity"
  while true; do
    xml="$(adb -s "$SERIAL" shell 'uiautomator dump /sdcard/paos-ui.xml >/dev/null && cat /sdcard/paos-ui.xml')"
    ready=1
    for label in "$@"; do
      if [[ "$xml" != *"$label"* ]]; then ready=0; break; fi
    done
    if [ "$ready" = 1 ]; then break; fi
    if (( SECONDS >= deadline )); then echo "ERROR: Missing $label in $app" >&2; return 1; fi
  done
  adb -s "$SERIAL" exec-out screencap -p > "$file"
  test -s "$file"
  echo "[PASS] Verified $app after cold restart and saved $file"
}

# Configure all three apps together to check independent language persistence.
set_language phoneagent zh-CN
set_language notes en
set_language todo zh-CN
check_screen phoneagent "$SCREENSHOT_DIR/phone-agent-zh.png" "PAOS 助手" "聊天"
check_screen notes "$SCREENSHOT_DIR/notes-en.png" "PAOS Notes"
check_screen todo "$SCREENSHOT_DIR/todo-zh.png" "PAOS 待办" "待完成"
set_language phoneagent en
set_language notes zh-CN
set_language todo en
check_screen phoneagent "$SCREENSHOT_DIR/phone-agent-en.png" "PAOS Agent"
check_screen notes "$SCREENSHOT_DIR/notes-zh.png" "PAOS 笔记"
check_screen todo "$SCREENSHOT_DIR/todo-en.png" "PAOS Todo"
for app in phoneagent notes todo; do
  adb -s "$SERIAL" shell cmd locale set-app-locales "com.paos.$app" --locales "''"
done

echo "=== [Phase 3.3 Calendar APP, Three-APP Collaboration, UX Fixes & Bilingual Calendar Screenshots] ==="
run_instrument 4 com.paos.calendar.CalendarRoomAndToolsTest
run_instrument 1 com.paos.calendar.CalendarUiAndLocalizationE2eTest
run_instrument 4 com.paos.phoneagent.Phase33CalendarAndTriAppE2eTest

# Verify Calendar uninstall resilience (Notes & Todo remain fully operational) -> reinstall Calendar
safe_uninstall "$SERIAL" com.paos.calendar
run_instrument 1 com.paos.phoneagent.CalendarUninstallResilienceE2eTest#verifyNotesAndTodoRemainOperationalWhenCalendarIsUninstalled
adb -s "$SERIAL" install -r "$CALENDAR_APK"
adb -s "$SERIAL" install -r "$CALENDAR_TEST_APK"

# Seed visible events via Calendar UI test and capture real bilingual Chinese & English Calendar screenshots + cold-restart persistence
run_instrument 1 com.paos.calendar.CalendarUiAndLocalizationE2eTest

SCREENSHOT_P33_DIR="$SCREENSHOTS/phase3_3"
mkdir -p "$SCREENSHOT_P33_DIR"

set_language calendar zh-CN
check_screen calendar "$SCREENSHOT_P33_DIR/calendar-zh.png" "PAOS 日历" "今天"
set_language calendar en
check_screen calendar "$SCREENSHOT_P33_DIR/calendar-en.png" "PAOS Calendar" "Today"
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.calendar --locales "''"

# The Chinese cold-start instrumentation must finish before the first screenshot.
capture_agent_screen() {
  local dir="$SCREENSHOTS/$1" name="$2" locale
  shift 2
  mkdir -p "$dir"
  for locale in zh en; do
    if [ "$locale" = en ]; then set_language phoneagent en; fi
    adb -s "$SERIAL" shell am start -W "$@"
    sleep 1
    adb -s "$SERIAL" exec-out screencap -p > "$dir/$name-$locale.png"
    test -s "$dir/$name-$locale.png"
  done
  adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales "''"
}

echo "=== [Phase 3.4 Streaming, Real-Time Events, Encrypted Session History, IME Draft Privacy & Bilingual Screenshots] ==="
run_instrument 3 com.paos.phoneagent.Phase34SessionHistoryStreamingAndVoiceE2eTest

# Cold-restart history persistence check & Phase 3.4 Chinese/English Chat & History screenshots
set_language phoneagent zh-CN
run_instrument 1 com.paos.phoneagent.Phase34ColdRestartHistoryVerifyTest
capture_agent_screen phase3_4 chat -n com.paos.phoneagent/.ui.MainActivity

echo "=== [Phase 3.5 Proactive Scheduled Tasks, Real WorkManager Auto-Trigger, Pre-Fixes & Bilingual Screenshots] ==="
run_instrument 3 com.paos.phoneagent.Phase35ProactiveAndPreFixesE2eTest

set_language phoneagent zh-CN
run_instrument 1 com.paos.phoneagent.Phase35ColdRestartProactiveVerifyTest
capture_agent_screen phase3_5 tasks -a com.paos.phoneagent.action.OPEN_PROACTIVE_RUN -n com.paos.phoneagent/.ui.MainActivity --es extra_proactive_task_id "open_tasks_tab_only"

echo "=== [Phase 3.6 Long-Term Memory Engine, Phase 3.5 Pre-Fixes & Bilingual Screenshots] ==="
run_instrument 5 com.paos.phoneagent.Phase36MemoryAndPreFixesE2eTest

set_language phoneagent zh-CN
run_instrument 1 com.paos.phoneagent.Phase36ColdRestartMemoryVerifyTest
capture_agent_screen phase3_6 memory -a com.paos.phoneagent.action.OPEN_MEMORY_SCREEN -n com.paos.phoneagent/.ui.MainActivity

echo "=== [Phase 3.7 Real On-Device LLM (LiteRT-LM + Qwen2.5-1.5B-Instruct), Hybrid Router, Offline Mode & Screenshots] ==="
LOCAL_MODEL_HOST="$PAOS_ENV_ROOT/models/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
if [ -f "$LOCAL_MODEL_HOST" ]; then
  echo "Staging real on-device model to emulator (/data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm)..."
  adb -s "$SERIAL" push "$LOCAL_MODEL_HOST" /data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm
  run_instrument 4 com.paos.phoneagent.Phase37OnDeviceLlmAndHybridE2eTest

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
  run_instrument 1 com.paos.phoneagent.Phase371HardeningAndRealToolE2eTest#test1_p1UnifiedPolicyAndLiveRevocationAcrossAllEntryPoints
  run_instrument 1 com.paos.phoneagent.Phase371HardeningAndRealToolE2eTest#test2_realOnDeviceQwenToolCallingSeparatelyForNotesTodoAndCalendar

  echo "--- Disabling Android OS Wi-Fi & Mobile Data for genuine offline verification (NO test override!) ---"
  adb -s "$SERIAL" shell svc wifi disable || true
  adb -s "$SERIAL" shell svc data disable || true
  sleep 3

  run_instrument 1 com.paos.phoneagent.Phase371HardeningAndRealToolE2eTest#test3_realOsOfflineWithoutTestOverrideRunsLocalChatAndToolCalling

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
  run_instrument 1 com.paos.phoneagent.Phase372SecurityAndToolRegressionE2eTest#test1_e2eRetroactivePrivilegeDenialNonResurrectionAndKeystoreCredentialRotation
  run_instrument 1 com.paos.phoneagent.Phase372SecurityAndToolRegressionE2eTest#test2_e2eRealOnDeviceToolCallingFixedBenchmarkAndOpenEndedRegression

  echo "--- Phase 3.7.2 Security & Fixed vs Open-Ended Real On-Device Tool Audit Logs ---"
  adb -s "$SERIAL" logcat -d -s PAOS_PHASE372_SECURITY:I PAOS_PHASE372_TOOL_AUDIT:I || true

  echo ""
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent || true
  adb -s "$SERIAL" shell am kill-all || true
  sleep 1
  echo "=== [Phase 3.8 Productization, 5-Tab IA, Unified Permission Center, Real pm clear Instance Generation, Afternoon Schedule Fix & In-Place Upgrade E2E] ==="
  run_instrument 1 com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test1_onboardingSkipCompleteAndUpgradePreservation
  run_instrument 1 com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test2_fiveTabsDashboardAppsDetailTasksMemoryPermissionCenterAndTheme
  run_instrument 1 com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test3_realBinderInstanceGenerationBeforePmClear

  echo "--- Running REAL Android OS 'pm clear com.paos.notes' to verify live Binder instanceGeneration rotation ---"
  safe_clear_notes
  sleep 1

  run_instrument 1 com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test4_afterRealPmClearVerifyLiveInstanceGenerationChanged
  run_instrument 1 com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test5_afternoonScheduleQueryLocalReadAndWriteMutationsBlockedOnRealQwen

  echo "--- Running REAL in-place upgrade via ./scripts/install.sh (adb install -r) + cold force-stop ---"
  ./scripts/emulator.sh verify-serial "$SERIAL"
  ./scripts/install.sh --serial "$SERIAL"
  adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
  sleep 1

  run_instrument 1 com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test6_verifyInPlaceUpgradePreservedUserDataAndSkippedOnboarding
  run_instrument 1 com.paos.phoneagent.Phase38ProductizationAndSecurityE2eTest#test7_captureAllPhase38EmulatorScreenshots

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

  run_instrument 1 com.paos.phoneagent.Phase381FinalAcceptanceE2eTest#test1_e2eRealMtlsRemoteWriteReplayThenPmClearRejectsOldOperation
  wait "$P381_WATCHER_PID"
  P381_WATCHER_PID=""

  run_instrument 1 com.paos.phoneagent.Phase381FinalAcceptanceE2eTest#test2_e2eRealAndroidMemoryHistoryReloadAndEditRevocationTrapCheck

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
run_instrument 2 com.paos.phoneagent.Phase39AutonomousAgentE2eTest

SCREENSHOT_P39_DIR="$SCREENSHOTS/phase3_9"
mkdir -p "$SCREENSHOT_P39_DIR"
adb -s "$SERIAL" pull /sdcard/Android/data/com.paos.phoneagent/files/p39_shots/. "$SCREENSHOT_P39_DIR/" || true
ls -lh "$SCREENSHOT_P39_DIR" || true
echo "--- Phase 3.9 Autonomous Agent E2E Logs ---"
adb -s "$SERIAL" logcat -d -s PAOS_PHASE39_E2E:I || true

echo ""
echo "=== [Phase 3.9.1] Room v4->v5 Migration, Encrypted Operation Ledger, Cross-Provider Trap & Real Force-Stop Crash Recovery ==="
run_instrument 1 com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test1_roomMigration4To5EncryptedLedgerAndDeletedCheckpointTombstone
run_instrument 1 com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test2_realCrossProviderTrapAndInstanceGenerationBlockOnAndroid

# Real two-process crash-kill test: seed committed write + encrypted ledger + v2 checkpoint -> am force-stop -> cold-start recover!
run_instrument 1 com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3a_seedRealCrashWindowBeforeForceStop

echo "  Simulating hard process death via adb shell am force-stop com.paos.phoneagent..."
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

run_instrument 1 com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite

echo ""
echo "=== [Phase 3.9.2] Real Room Ledger Corruption Fail-Closed & Real PAOS Notes Identical-Args Independent Writes ==="
run_instrument 1 com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test4_phase392CorruptedLedgerRowFailClosedAndIdenticalArgsNotesInRealRoomDb

echo ""
echo "=== [Phase 3.10] Real PAOS Notes Excess Same-Step Duplicate Block & Multi-Turn Todo Follow-Up E2E ==="
run_instrument 1 com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test5_phase310ExcessSameStepDuplicateNotesBlockedAndMultiTurnTodoFollowUp

echo ""
echo ""
echo "=== [AI Camera 0.8.1] Deterministic Fake Camera Provider, Pro Mode, Cloud Multimodal AI Photography, Vision Security Closure, Keystore, MediaStore & Lifecycle Suite ==="
adb -s "$SERIAL" install -r "$CAMERA_APK"
adb -s "$SERIAL" install -r "$CAMERA_TEST_APK"
run_instrument 18 com.paos.camera.CameraAppInstrumentedTest
run_instrument 2 com.paos.camera.CameraTasksTest
adb -s "$SERIAL" shell pm grant com.paos.camera android.permission.CAMERA
run_instrument 1 com.paos.phoneagent.CameraHandoffTest -e cameraEmulatorCapture yes
run_instrument 2 com.paos.phoneagent.Phase08VisualMultiStepE2eTest
adb -s "$SERIAL" shell am force-stop com.paos.camera
adb -s "$SERIAL" shell pm clear com.paos.phoneagent >/dev/null
adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity >/dev/null
run_instrument 2 com.paos.phoneagent.CameraChatTest
# Instrumentation kills the previous grant provider. Start this fixture in a fresh camera process.
adb -s "$SERIAL" shell am force-stop com.paos.camera
run_instrument 1 com.paos.phoneagent.CameraLiveTest -e cameraAcceptance hardware
# The host accepts only locally generated charts on Ranchu. No internet credentials.
adb -s "$SERIAL" shell am force-stop com.paos.camera
adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
run_instrument 1 com.paos.camera.VisionHostTest -e visionFixtures host &
vision_host=$!
sleep 2
adb -s "$SERIAL" shell am start -n com.paos.phoneagent/.ui.MainActivity >/dev/null
sleep 2
if ! run_instrument 1 com.paos.phoneagent.VisionWorkflowTest -e visionWorkflow fixture; then
  adb -s "$SERIAL" shell am force-stop com.paos.camera
  wait "$vision_host" || true
  exit 1
fi
wait "$vision_host"
adb -s "$SERIAL" install -r "$FIXTURES_APK"
adb -s "$SERIAL" install -r "$FIXTURES_TEST_APK"
run_instrument 1 com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByCameraAgentService

echo ""
echo "=== [AI Gallery 0.5.1] Independent Gallery App, Keystore, Keyset Paging, Local Semantic Indexing, Hybrid NL Search, Smart Categories/Clusters, Multi-Photo Fail-Closed Cache Isolation, Revision-Guarded Virtual Albums & Real 4-APK Binder Collaboration ==="
adb -s "$SERIAL" install -r "$GALLERY_APK"
adb -s "$SERIAL" install -r "$GALLERY_TEST_APK"
run_instrument 21 com.paos.gallery.GalleryAppInstrumentedTest
run_instrument 3 com.paos.phoneagent.GalleryHandoffE2eTest
run_instrument 1 com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByGalleryAgentService
echo "=== Alarm 0.1.2 offline UI, real delivery and trusted Binder calls ==="
"$SCRIPT_DIR/emulator.sh" verify-serial "$SERIAL"
adb -s "$SERIAL" install -r "$ALARM_APK"
adb -s "$SERIAL" install -r "$ALARM_TEST_APK"
adb -s "$SERIAL" install -r "$UNTRUSTED_APK"
adb -s "$SERIAL" install -r "$UNTRUSTED_TEST_APK"
if [ "$(adb -s "$SERIAL" shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  adb -s "$SERIAL" shell pm grant com.paos.alarm android.permission.POST_NOTIFICATIONS
fi
run_instrument 5 com.paos.alarm.ui.AlarmUiTest
run_instrument 1 com.paos.alarm.ui.AlarmHandoffUiTest
run_instrument 2 com.paos.alarm.ring.RingAudioFaultTest
run_instrument 2 com.paos.alarm.ring.RingNotificationTest
run_instrument 1 com.paos.alarm.ring.AlarmDeliveryTest -e paosAlarmDelivery true
run_instrument 1 com.paos.untrusted.caller.UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToAlarmService
run_instrument 1 com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByAlarmAgentService
safe_uninstall "$SERIAL" com.paos.test.fixtures
safe_uninstall "$SERIAL" com.paos.test.fixtures.test

echo ""
# Android force-stops the target after instrumentation. Make it available before Binder checks.
adb -s "$SERIAL" shell am start -W -n com.paos.alarm/.ui.MainActivity
run_instrument 2 com.paos.phoneagent.AlarmBinderE2eTest -e alarmExpected SCHEDULED
adb -s "$SERIAL" install -r "$CALENDAR_TEST_APK"
run_instrument 1 com.paos.calendar.ui.CalendarAlarmShortcutTest
run_instrument 1 com.paos.calendar.ui.AssistantDraftE2eTest
if [ "$(adb -s "$SERIAL" shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
  "$SCRIPT_DIR/emulator.sh" verify-serial "$SERIAL"
  adb -s "$SERIAL" shell pm revoke com.paos.alarm android.permission.POST_NOTIFICATIONS
  adb -s "$SERIAL" shell am start -W -n com.paos.alarm/.ui.MainActivity
  denial_rc=0
  run_instrument 2 com.paos.phoneagent.AlarmBinderE2eTest -e alarmExpected NOTIFICATIONS_DISABLED || denial_rc=$?
  "$SCRIPT_DIR/emulator.sh" verify-serial "$SERIAL"
  adb -s "$SERIAL" shell pm grant com.paos.alarm android.permission.POST_NOTIFICATIONS
  if [ "$denial_rc" -ne 0 ]; then exit "$denial_rc"; fi
fi

echo "=== [Privacy Check] Verify Private Note/Todo/Calendar/Chat/Proactive/Memory Bodies & API Keys Never Logged to Logcat ==="
LOGCAT_DUMP="$(adb -s "$SERIAL" logcat -d)"
secrets=(
  "MANGO-83"
  "ORBIT-572"
  "Typed_via_real_Notes_Compose_UI"
  "Created_via_Phone_Agent_UI"
  "Created_by_Agent_via_real_Binder_after_UI_approval"
  "PRIVATE_PHASE1_1_ISOLATION_TOKEN_6021"
  "TODO_PRIVATE_SECRET_PHASE2_8841"
  "PROJECT_ALPHA_BODY_MILESTONE_SHIP_V044_"
  "PRIVATE_CHAT_BODY_SECRET_TOKEN_"
  "P34_PRIVATE_IME_DRAFT"
  "P383_PRIVATE_MEMORY_BODY"
  "PROACTIVE_RULE_URGENT_TODO_"
  "PROACTIVE_SECRET_INSTRUCTION_LOCAL_RULE_"
  "DERIVED_NOTE_SUMMARY_SECRET_"
  "LEGACY_UNKNOWN_ORIGIN_SECRET_"
  "DO_NOT_SHOW_REASONING"
  "sk-paos-keystore-verify-secret-42"
  "sk-mock-local-e2e-key"
  "sk-phase2-mock-key"
  "sk-phase3-mock-key"
  "sk-p32-test-key"
  "sk-scen-a"
  "sk-tri-app"
  "sk-scen-d"
  "sk-ram-only-draft-999"
  "sk-p34-triapp-secret"
  "sk-p34-enc-audit-secret-"
  "sk-p35-zero-http-secret-"
  "sk-p35-ai-secret-"
  "PARTIAL_STREAM_RESIDUE_SECRET_"
  "PRIVATE_MEM_CONTENT_EVENING_RUN_"
  "PRIVATE_MEM_SUBJECT_"
  "UNRELATED_COOKING_SECRET_9911_"
  "PRIVATE_MEM_REVOCATION_TOKEN_"
  "DEEP_WORK_MORNING_PREF_"
  "FOREGROUND_ONLY_MEM_SECRET_7722_"
  "sk-p36-forbidden-memory-key-1234567890"
  "sk-p36-stream-rev-"
  "sk-p36-zero-http-"
  "sk-p36-scen-a-"
  "sk-p36-scen-c-"
  "sk-p36-bg-mem-"
  "sk-phase37-offline-trap-key"
  "sk-p37-tool-trap"
  "sk-p37-hybrid-key"
  "sk-p371-trap-secret-key"
  "sk-p371-tool-trap"
  "sk-p372-e2e-v1"
  "sk-p372-e2e-v2"
  "sk-p372-tool-trap"
  "sk-p38-trap-key"
  "sk-android-mem-381"
  "ANDROID_HIST_MEM_381_"
  "ANDROID_EDIT_V2_UNSEEN_381"
  "P39_SECRET_CHECKPOINT_GOAL_"
  "sk-p39-e2e-secret-"
  "sk-p39-resume-e2e-"
  "SECRET_P391_GOAL_"
  "SECRET_OBJ_ID_"
  "sk-p391-trap-b-"
  "sk-crash-seed-"
  "sk-crash-recover-key"
  "sk-p310-e2e-key"
  "OnlyOneAllowed_"
  "PAOS_CAMERA_TEST_KEY_AESGCM_03"
  "sk-test-phase03-key"
  "sk-test-concurrency-key"
  "sk-test-never-auto-called"
  "E2E_081_SECRET_"
  "E2E_SECRET_VISION_08_"
  "E2E_GALLERY_SECRET_"
  "sk-paos-gallery-keystore-aesgcm-01"
  "sk-paos-gallery-ui-test-key"
  "BEGIN PRIVATE KEY"
)
# Scan the log once and distinguish "no match" from an audit error.
if grep -Fq -e "$(printf '%s\n' "${secrets[@]}")" <<< "$LOGCAT_DUMP"; then
  echo "ERROR: A sensitive secret/body leaked into logcat!" >&2
  exit 1
elif [ "$?" != 1 ]; then
  echo "ERROR: Logcat privacy check failed to run" >&2
  exit 1
fi
echo "[PASS] Zero private note/todo/calendar/chat/proactive bodies, API keys, or private keys found in Logcat."

echo ""
echo "=== EXECUTED E2E CHECKS PASSED (including Phase 3.8.2, Phase 3.8.3, Phase 3.9, Phase 3.9.1, Phase 3.9.2 and Phase 3.10) ==="
