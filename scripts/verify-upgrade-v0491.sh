#!/usr/bin/env bash
# Real Cross-Version In-Place Upgrade Verification: v0.4.9.1 (code 20) -> v0.4.9.2 (code 21)
#
# Uses git worktree at baseline commit d6fc6c3606056de931db114db42e279016d0d191 to build
# the REAL v0.4.9.1 APK, installs it on the dedicated PAOS emulator, seeds real user data
# (Notes, Todo, Calendar, Encrypted Chat History, Operation Ledger, and v2 Checkpoint),
# performs an IN-PLACE upgrade via `./scripts/install.sh` to v0.4.9.2 (code 21), and verifies:
#   1. Zero crash & seamless Room v5 compatibility (no data loss, no schema breakage).
#   2. All existing user data, encrypted conversations, Notes, Todo, Calendar, and operation ledger survive.
#   3. Real corrupted ledger fail-closed & identical-args Notes Room DB checks pass post-upgrade.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

BASELINE_COMMIT="d6fc6c3606056de931db114db42e279016d0d191"
WORKTREE_DIR="$PAOS_ENV_ROOT/tmp-worktree-v0491"

SERIAL="$("$SCRIPT_DIR/emulator.sh" serial 2>/dev/null || true)"
if [ -z "$SERIAL" ]; then
  echo "ERROR: Dedicated PAOS emulator ($PAOS_AVD_NAME) is not running." >&2
  echo "Start it via: ./scripts/emulator.sh start --headless" >&2
  exit 1
fi

cleanup() {
  if [ -d "$WORKTREE_DIR" ]; then
    git -C "$PAOS_PROJECT_ROOT" worktree remove --force "$WORKTREE_DIR" >/dev/null 2>&1 || rm -rf "$WORKTREE_DIR"
  fi
}
trap cleanup EXIT

echo "=== 1. Creating temporary git worktree at v0.4.9.1 baseline ($BASELINE_COMMIT) ==="
cleanup
git worktree add --detach "$WORKTREE_DIR" "$BASELINE_COMMIT"

echo "=== 2. Building REAL v0.4.9.1 (versionCode=20) Phone Agent + Business APPs ==="
(
  cd "$WORKTREE_DIR"
  ./gradlew \
    :android:apps:notes:assembleDebug \
    :android:apps:todo:assembleDebug \
    :android:apps:calendar:assembleDebug \
    :android:phone-agent:assembleDebug \
    :android:phone-agent:assembleDebugAndroidTest \
    --console=plain
)

V0491_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
V0491_TEST_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
V0491_NOTES_APK="$WORKTREE_DIR/android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
V0491_TODO_APK="$WORKTREE_DIR/android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
V0491_CALENDAR_APK="$WORKTREE_DIR/android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk"

echo "=== 3. Installing clean v0.4.9.1 suite & seeding real user data + v2 checkpoint + operation ledger ==="
adb -s "$SERIAL" uninstall com.paos.phoneagent >/dev/null 2>&1 || true
adb -s "$SERIAL" install -r -d "$V0491_NOTES_APK"
adb -s "$SERIAL" install -r -d "$V0491_TODO_APK"
adb -s "$SERIAL" install -r -d "$V0491_CALENDAR_APK"
adb -s "$SERIAL" install -r -d "$V0491_APK"
adb -s "$SERIAL" install -r -d "$V0491_TEST_APK"
for pkg in com.paos.notes com.paos.todo com.paos.calendar; do
  adb -s "$SERIAL" shell pm clear "$pkg" >/dev/null 2>&1 || true
done

PRE_VER="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionName=/{print $1; exit}')"
PRE_CODE="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionCode=/{print $1; exit}')"
echo "  Installed baseline: $PRE_VER ($PRE_CODE)"
if [[ "$PRE_VER" != *"0.4.9.1"* ]] || [[ "$PRE_CODE" != *"versionCode=20"* ]]; then
  echo "ERROR: Expected baseline v0.4.9.1 / versionCode=20, got $PRE_VER / $PRE_CODE" >&2
  exit 1
fi

# Seed real Notes, Todo, Calendar, encrypted chat history, and encrypted v5 operation ledger + v2 checkpoint on v0.4.9.1!
SEED1_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase39AutonomousAgentE2eTest#test1_threeAppAutonomousPlanReplanAndComposeUiBilingualScreenshots" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$SEED1_OUT"
echo "$SEED1_OUT" | grep -q "OK (1 test)"

SEED2_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3a_seedRealCrashWindowBeforeForceStop" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$SEED2_OUT"
echo "$SEED2_OUT" | grep -q "OK (1 test)"

echo "=== 4. Performing REAL IN-PLACE UPGRADE: v0.4.9.1 (code 20) -> v0.4.9.2 (code 21) ==="
./scripts/build.sh
./gradlew :android:phone-agent:assembleDebugAndroidTest --console=plain
./scripts/install.sh --serial "$SERIAL"
adb -s "$SERIAL" install -r "$PAOS_PROJECT_ROOT/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"

POST_VER="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionName=/{print $1; exit}')"
POST_CODE="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionCode=/{print $1; exit}')"
echo "  Upgraded package: $POST_VER ($POST_CODE)"
if [[ "$POST_VER" != *"0.4.9.2"* ]] || [[ "$POST_CODE" != *"versionCode=21"* ]]; then
  echo "ERROR: Expected upgraded v0.4.9.2 / versionCode=21, got $POST_VER / $POST_CODE" >&2
  exit 1
fi

echo "=== 5. Launching upgraded v0.4.9.2 & verifying zero-duplicate recovery across the upgrade boundary + Phase 3.9.2 checks ==="
adb -s "$SERIAL" shell am start -n com.paos.phoneagent/.ui.MainActivity >/dev/null
sleep 3
PID="$(adb -s "$SERIAL" shell pidof com.paos.phoneagent 2>/dev/null || true)"
if [ -z "$PID" ]; then
  echo "ERROR: Upgraded com.paos.phoneagent crashed on launch!" >&2
  exit 1
fi
echo "  Upgraded Phone Agent running cleanly (pid=$PID)."

# Recover the REAL v2 checkpoint & operation ledger seeded on v0.4.9.1 AFTER upgrading in-place to v0.4.9.2!
VERIFY1_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$VERIFY1_OUT"
echo "$VERIFY1_OUT" | grep -q "OK (1 test)"

VERIFY2_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test4_phase392CorruptedLedgerRowFailClosedAndIdenticalArgsNotesInRealRoomDb" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$VERIFY2_OUT"
echo "$VERIFY2_OUT" | grep -q "OK (1 test)"

echo "=== Cross-Version In-Place Upgrade Verification (v0.4.9.1 -> v0.4.9.2): PASSED ==="
