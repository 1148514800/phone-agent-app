#!/usr/bin/env bash
# Real Cross-Version In-Place Upgrade Verification: v0.4.9 (code 19) -> v0.4.9.1 (code 20)
#
# Uses git worktree at baseline commit ac0ce2dd7ac8a498a49e75e35428b62a555c38ad to build
# the REAL v0.4.9 APK, installs it on the dedicated PAOS emulator, seeds real user data
# (Notes, Todo, Calendar, Encrypted Chat History, Long-Term Memory, Proactive Task,
# Permissions, and a legacy v4 autonomous checkpoint), performs an IN-PLACE upgrade via
# `./scripts/install.sh` to v0.4.9.1 (code 20), and verifies:
#   1. Zero crash & formal Room MIGRATION_4_5 succeeds cleanly.
#   2. All existing user data, chat history, memory, proactive tasks, and permissions survive.
#   3. Legacy v4 checkpoint is conservatively blocked from unsafe automatic resume!

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

BASELINE_COMMIT="ac0ce2dd7ac8a498a49e75e35428b62a555c38ad"
WORKTREE_DIR="$PAOS_ENV_ROOT/tmp-worktree-v049"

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

echo "=== 1. Creating temporary git worktree at v0.4.9 baseline ($BASELINE_COMMIT) ==="
cleanup
git worktree add --detach "$WORKTREE_DIR" "$BASELINE_COMMIT"

echo "=== 2. Building REAL v0.4.9 (versionCode=19) Phone Agent + Business APPs ==="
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

V049_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
V049_TEST_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
V049_NOTES_APK="$WORKTREE_DIR/android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
V049_TODO_APK="$WORKTREE_DIR/android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
V049_CALENDAR_APK="$WORKTREE_DIR/android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk"
if [ ! -f "$V049_APK" ]; then
  echo "ERROR: v0.4.9 APK missing at $V049_APK" >&2
  exit 1
fi

echo "=== 3. Installing clean v0.4.9 suite & seeding real user data + legacy v4 checkpoint ==="
adb -s "$SERIAL" uninstall com.paos.phoneagent >/dev/null 2>&1 || true
adb -s "$SERIAL" install -r -d "$V049_NOTES_APK"
adb -s "$SERIAL" install -r -d "$V049_TODO_APK"
adb -s "$SERIAL" install -r -d "$V049_CALENDAR_APK"
adb -s "$SERIAL" install -r -d "$V049_APK"
adb -s "$SERIAL" install -r -d "$V049_TEST_APK"
for pkg in com.paos.notes com.paos.todo com.paos.calendar; do
  adb -s "$SERIAL" shell pm clear "$pkg" >/dev/null 2>&1 || true
done

V049_VER="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionName=/{print $1; exit}')"
V049_CODE="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionCode=/{print $1; exit}')"
echo "  Installed baseline: $V049_VER ($V049_CODE)"
if [[ "$V049_VER" != *"0.4.9"* ]] || [[ "$V049_CODE" != *"versionCode=19"* ]]; then
  echo "ERROR: Expected baseline v0.4.9 / versionCode=19, got $V049_VER / $V049_CODE" >&2
  exit 1
fi

# Run Phase 3.9 E2E test 1 & test 2 on v0.4.9 to seed REAL Notes, Todo, Calendar, Chat History, Permissions, and a live v4 PARTIALLY_COMPLETED checkpoint!
SEED1_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase39AutonomousAgentE2eTest#test1_threeAppAutonomousPlanReplanAndComposeUiBilingualScreenshots" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$SEED1_OUT"
echo "$SEED1_OUT" | grep -q "OK (1 test)"

SEED2_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase39AutonomousAgentE2eTest#test2_encryptedCheckpointPersistenceMigrationAndSafeRecovery" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$SEED2_OUT"
echo "$SEED2_OUT" | grep -q "OK (1 test)"

echo "=== 4. Performing REAL IN-PLACE UPGRADE: v0.4.9 (code 19) -> v0.4.9.1 (code 20) ==="
./scripts/build.sh
./scripts/install.sh --serial "$SERIAL"
adb -s "$SERIAL" install -r "$PAOS_PROJECT_ROOT/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"

V0491_VER="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionName=/{print $1; exit}')"
V0491_CODE="$(adb -s "$SERIAL" shell dumpsys package com.paos.phoneagent | awk '/versionCode=/{print $1; exit}')"
echo "  Upgraded package: $V0491_VER ($V0491_CODE)"
if [[ "$V0491_VER" != *"0.4.9.1"* ]] || [[ "$V0491_CODE" != *"versionCode=20"* ]]; then
  echo "ERROR: Expected upgraded v0.4.9.1 / versionCode=20, got $V0491_VER / $V0491_CODE" >&2
  exit 1
fi

echo "=== 5. Launching upgraded v0.4.9.1 and verifying Room v4->v5 migration, data preservation & legacy v4 refusal ==="
adb -s "$SERIAL" shell am start -n com.paos.phoneagent/.ui.MainActivity >/dev/null
sleep 3
PID="$(adb -s "$SERIAL" shell pidof com.paos.phoneagent 2>/dev/null || true)"
if [ -z "$PID" ]; then
  echo "ERROR: Upgraded com.paos.phoneagent crashed on launch!" >&2
  exit 1
fi
echo "  Upgraded Phone Agent running cleanly (pid=$PID)."

# Run post-upgrade verification tests on the REAL upgraded state
VERIFY1_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#verifyLiveUpgradedFromV049State" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$VERIFY1_OUT"
echo "$VERIFY1_OUT" | grep -q "OK (1 test)"

VERIFY2_OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class "com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest#test1_roomMigration4To5EncryptedLedgerAndDeletedCheckpointTombstone" \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$VERIFY2_OUT"
echo "$VERIFY2_OUT" | grep -q "OK (1 test)"

echo "=== Cross-Version In-Place Upgrade Verification (v0.4.9 -> v0.4.9.1): PASSED ==="
