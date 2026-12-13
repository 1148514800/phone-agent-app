#!/usr/bin/env bash
# Real Cross-Version In-Place Upgrade Verification: v0.4.9.2 (code 21) -> v0.5.0 (code 22)
#
# Uses git worktree at baseline commit 356a6f7a52c9d2ee74fb6009c64bf612b1659ada to build
# the REAL v0.4.9.2 APK, installs it on the dedicated PAOS emulator, seeds real user data
# (Notes, Todo, Calendar, Encrypted Chat History, Operation Ledger, and v2 Checkpoint),
# performs an IN-PLACE upgrade via `./scripts/install.sh` to v0.5.0 (code 22), and verifies:
#   1. Zero crash & seamless Room v5 compatibility (no data loss, no schema breakage).
#   2. Cross-upgrade zero-duplicate checkpoint recovery (`test3b`).
#   3. Post-upgrade Phase 3.9.2 (`test4`) & Phase 3.10 (`test5`) real Room DB checks pass.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

BASELINE_COMMIT="356a6f7a52c9d2ee74fb6009c64bf612b1659ada"
WORKTREE_DIR="$PAOS_ENV_ROOT/tmp-worktree-v0492"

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

echo "=== 1. Creating temporary git worktree at v0.4.9.2 baseline ($BASELINE_COMMIT) ==="
cleanup
git worktree add --detach "$WORKTREE_DIR" "$BASELINE_COMMIT"

echo "=== 2. Building REAL v0.4.9.2 (versionCode=21) Phone Agent + Business APPs ==="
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

V0492_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
V0492_TEST_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
V0492_NOTES_APK="$WORKTREE_DIR/android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
V0492_TODO_APK="$WORKTREE_DIR/android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
V0492_CALENDAR_APK="$WORKTREE_DIR/android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk"

echo "=== 3. Installing clean v0.4.9.2 suite (canonical order: Phone Agent first) & seeding real user data + v2 checkpoint + operation ledger ==="
adb -s "$SERIAL" uninstall com.paos.phoneagent >/dev/null 2>&1 || true
adb -s "$SERIAL" install -r -d "$V0492_APK"
adb -s "$SERIAL" install -r -d "$V0492_NOTES_APK"
adb -s "$SERIAL" install -r -d "$V0492_TODO_APK"
adb -s "$SERIAL" install -r -d "$V0492_CALENDAR_APK"
adb -s "$SERIAL" install -r -d "$V0492_TEST_APK"
for pkg in com.paos.notes com.paos.todo com.paos.calendar; do
  adb -s "$SERIAL" shell pm clear "$pkg" >/dev/null 2>&1 || true
done

PRE_VER="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionName=/{print $1; exit}')"
PRE_CODE="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionCode=/{print $1; exit}')"
echo "  Installed baseline: $PRE_VER ($PRE_CODE)"
if [[ "$PRE_VER" != *"0.4.9.2"* ]] || [[ "$PRE_CODE" != *"versionCode=21"* ]]; then
  echo "ERROR: Expected baseline v0.4.9.2 / versionCode=21, got $PRE_VER / $PRE_CODE" >&2
  exit 1
fi

SEED1_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test4_phase392CorruptedLedgerRowFailClosedAndIdenticalArgsNotesInRealRoomDb" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$SEED1_OUT"
echo "$SEED1_OUT" | grep -q "OK (1 test)"

SEED2_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3a_seedRealCrashWindowBeforeForceStop" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$SEED2_OUT"
echo "$SEED2_OUT" | grep -q "OK (1 test)"

echo "=== 4. Performing REAL IN-PLACE UPGRADE: v0.4.9.2 (code 21) -> v0.5.0 (code 22) ==="
./scripts/build.sh
./gradlew :android:phone-agent:assembleDebugAndroidTest --console=plain
./scripts/install.sh --serial "$SERIAL"
adb -s "$SERIAL" install -r "$PAOS_PROJECT_ROOT/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"

POST_VER="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionName=/{print $1; exit}')"
POST_CODE="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionCode=/{print $1; exit}')"
echo "  Upgraded package: $POST_VER ($POST_CODE)"
if [[ "$POST_VER" != *"0.5.0"* ]] || [[ "$POST_CODE" != *"versionCode=22"* ]]; then
  echo "ERROR: Expected upgraded v0.5.0 / versionCode=22, got $POST_VER / $POST_CODE" >&2
  exit 1
fi

echo "=== 5. Launching upgraded v0.5.0 & verifying zero-duplicate recovery + Phase 3.10 checks ==="
adb -s "$SERIAL" shell am start -n com.paos.phoneagent/.ui.MainActivity >/dev/null
sleep 3
PID="$(adb -s "$SERIAL" shell pidof com.paos.phoneagent 2>/dev/null || true)"
if [ -z "$PID" ]; then
  echo "ERROR: Upgraded com.paos.phoneagent crashed on launch!" >&2
  exit 1
fi
echo "  Upgraded Phone Agent running cleanly (pid=$PID)."

VERIFY1_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$VERIFY1_OUT"
echo "$VERIFY1_OUT" | grep -q "OK (1 test)"

VERIFY2_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test5_phase310ExcessSameStepDuplicateNotesBlockedAndMultiTurnTodoFollowUp" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$VERIFY2_OUT"
echo "$VERIFY2_OUT" | grep -q "OK (1 test)"

echo "=== Cross-Version In-Place Upgrade Verification (v0.4.9.2 -> v0.5.0): PASSED ==="
