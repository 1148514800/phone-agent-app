#!/usr/bin/env bash
# Executes the complete Phase 0 + Phase 0.1 end-to-end acceptance verification suite
# strictly on the verified project-scoped PAOS Android emulator.
#
# Safety guarantees:
# - Auto-builds ALL required debug and androidTest APKs before running.
# - Refuses to run any `adb uninstall` on any device that fails `emulator.sh verify-serial`.
# - Strictly verifies BOTH instrumentation success status AND exact expected test count.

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

# Safe uninstall helper: refuses unless target is verified PAOS dedicated emulator
safe_uninstall() {
  local serial="$1"
  local pkg="$2"
  ./scripts/emulator.sh verify-serial "$serial" >/dev/null
  adb -s "$serial" uninstall "$pkg" >/dev/null 2>&1 || true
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
  if echo "$out" | grep -qE "FAILURES!!!|Process crashed|INSTRUMENTATION_FAILED|shortMsg=Process crashed|Tests run: 0|INSTRUMENTATION_CODE: 0"; then
    echo "ERROR: Instrumentation reported failure, crash, or zero tests!" >&2
    return 1
  fi

  local expected_ok
  if [ "$expected_count" = "1" ]; then
    expected_ok="OK (1 test)"
  else
    expected_ok="OK (${expected_count} tests)"
  fi

  if ! echo "$out" | grep -Fq "$expected_ok"; then
    echo "ERROR: Expected exact instrumentation summary '$expected_ok' not found!" >&2
    return 1
  fi
  echo "[PASS] Verified exact instrumentation summary: $expected_ok"
}

echo "=== PAOS Phase 0 + 0.1 + 1 + 1.1 + 2 End-to-End Acceptance Verification ==="
echo "Git HEAD : $(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
echo "Log file : $LOG_FILE"

echo ""
echo "=== [Step 0] Building All Required Debug & Instrumentation Test APKs ==="
./gradlew \
  :android:phone-agent:assembleDebug :android:phone-agent:assembleDebugAndroidTest \
  :android:apps:notes:assembleDebug :android:apps:notes:assembleDebugAndroidTest \
  :android:apps:todo:assembleDebug :android:apps:todo:assembleDebugAndroidTest \
  :android:apps:untrusted-caller:assembleDebug :android:apps:untrusted-caller:assembleDebugAndroidTest \
  :android:apps:test-fixtures:assembleDebug :android:apps:test-fixtures:assembleDebugAndroidTest \
  --console=plain

PHONE_AGENT_APK="android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
PHONE_AGENT_TEST_APK="android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
NOTES_APK="android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
NOTES_TEST_APK="android/apps/notes/build/outputs/apk/androidTest/debug/notes-debug-androidTest.apk"
TODO_APK="android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
TODO_TEST_APK="android/apps/todo/build/outputs/apk/androidTest/debug/todo-debug-androidTest.apk"
UNTRUSTED_APK="android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk"
UNTRUSTED_TEST_APK="android/apps/untrusted-caller/build/outputs/apk/androidTest/debug/untrusted-caller-debug-androidTest.apk"
FIXTURES_APK="android/apps/test-fixtures/build/outputs/apk/debug/test-fixtures-debug.apk"
FIXTURES_TEST_APK="android/apps/test-fixtures/build/outputs/apk/androidTest/debug/test-fixtures-debug-androidTest.apk"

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
  com.paos.phoneagent com.paos.phoneagent.test \
  com.paos.untrusted.caller com.paos.untrusted.caller.test \
  com.paos.test.fixtures com.paos.test.fixtures.test; do
  safe_uninstall "$SERIAL" "$pkg"
done

echo ""
echo "=== [Criterion A & Phase 2 B] Independent 3-APK Install Order & Launch (Separate Processes/UIDs) ==="
adb -s "$SERIAL" install -r "$PHONE_AGENT_APK"
adb -s "$SERIAL" install -r "$NOTES_APK"
adb -s "$SERIAL" install -r "$TODO_APK"
adb -s "$SERIAL" install -r "$PHONE_AGENT_TEST_APK"
adb -s "$SERIAL" install -r "$NOTES_TEST_APK"
adb -s "$SERIAL" install -r "$TODO_TEST_APK"

adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
adb -s "$SERIAL" shell am start -W -n com.paos.notes/.ui.MainActivity
adb -s "$SERIAL" shell am start -W -n com.paos.todo/.ui.MainActivity
sleep 2
adb -s "$SERIAL" shell ps -A | grep com.paos
AGENT_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/(userId|appId)=/ {print $1; exit}')"
NOTES_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.notes | awk '/(userId|appId)=/ {print $1; exit}')"
TODO_UID="$(adb -s "$SERIAL" shell dumpsys package com.paos.todo | awk '/(userId|appId)=/ {print $1; exit}')"
echo "Phone Agent UID: $AGENT_UID | Notes UID: $NOTES_UID | Todo UID: $TODO_UID"
[ -n "$AGENT_UID" ] && [ -n "$NOTES_UID" ] && [ -n "$TODO_UID" ] && [ "$AGENT_UID" != "$NOTES_UID" ] && [ "$AGENT_UID" != "$TODO_UID" ] && [ "$NOTES_UID" != "$TODO_UID" ]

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

run_instrument "$SERIAL" 2 \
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
run_instrument "$SERIAL" 1 \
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
echo "=== [Privacy Check] Verify Private Note/Todo Bodies & API Keys Never Logged to Logcat ==="
LOGCAT_DUMP="$(adb -s "$SERIAL" logcat -d || true)"
for secret in \
  "Typed_via_real_Notes_Compose_UI" \
  "Created_via_Phone_Agent_UI" \
  "Created_by_Agent_via_real_Binder_after_UI_approval" \
  "PRIVATE_PHASE1_1_ISOLATION_TOKEN_6021" \
  "TODO_PRIVATE_SECRET_PHASE2_8841" \
  "sk-paos-keystore-verify-secret-42" \
  "sk-mock-local-e2e-key" \
  "sk-phase2-mock-key"; do
  if echo "$LOGCAT_DUMP" | grep -Fq "$secret"; then
    echo "ERROR: Sensitive secret/body '$secret' leaked into logcat!" >&2
    exit 1
  fi
done
echo "[PASS] Zero private note/todo bodies or API keys found in Logcat."

echo ""
echo "=== ALL PHASE 0 + PHASE 0.1 + PHASE 1 + PHASE 1.1 + PHASE 2 E2E VERIFICATION CHECKS PASSED ==="
