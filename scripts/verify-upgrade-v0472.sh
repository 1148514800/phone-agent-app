#!/usr/bin/env bash
# Phase 3.8.1 Section 7 — REAL Cross-Version Upgrade Verification (v0.4.7.2 -> v0.4.8.1)
#
# Safety guarantees:
# - Runs strictly on the verified project-scoped PAOS Android emulator (never on physical devices).
# - Checks out actual historical commit 325610342e00829b01052f2333a08cb200972f7f (v0.4.7.2)
#   into a temporary git worktree under $PAOS_ENV_ROOT and builds genuine v0.4.7.2 APKs signed
#   with the exact same project signing key.
# - Seeds real Notes, Todo, Calendar, Cloud Config + AndroidKeyStore API key, Local Model,
#   encrypted Chat History, encrypted Memories, Proactive Tasks, APP grants, paired remote device
#   with genuine legacy v1 remote grants, and zh-CN locale ON v0.4.7.2.
# - Upgrades IN-PLACE via ./scripts/install.sh (adb install -r) to v0.4.8.1 WITHOUT uninstalling
#   and WITHOUT pm clear.
# - Verifies all valid user data/settings survive while insecure legacy v1 remote grants are
#   rejected (default-deny) and onboarding is NOT re-triggered.
# - Always removes the temporary git worktree on exit.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"
mkdir -p "$PAOS_LOGS_DIR"
LOG_FILE="$PAOS_LOGS_DIR/upgrade-v0472-to-v0481-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG_FILE") 2>&1

V0472_COMMIT="325610342e00829b01052f2333a08cb200972f7f"
WORKTREE_DIR="$PAOS_ENV_ROOT/tmp-worktree-v0472"
KEEP_EMULATOR=0
for arg in "$@"; do
  [ "$arg" = "--keep-emulator" ] && KEEP_EMULATOR=1
done

cleanup() {
  if [ -d "$WORKTREE_DIR" ]; then
    git -C "$PAOS_PROJECT_ROOT" worktree remove --force "$WORKTREE_DIR" >/dev/null 2>&1 || rm -rf "$WORKTREE_DIR"
  fi
  if [ -n "${SERIAL:-}" ]; then
    adb -s "$SERIAL" shell rm -f /data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm >/dev/null 2>&1 || true
  fi
  if [ "$KEEP_EMULATOR" != "1" ]; then
    ./scripts/emulator.sh stop >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

echo "=== PAOS Phase 3.8.1 REAL Cross-Version Upgrade Verification: v0.4.7.2 -> v0.4.8.1 ==="
echo "Old commit : $V0472_COMMIT"
echo "New HEAD   : $(git rev-parse --short HEAD)"
echo "Log file   : $LOG_FILE"

echo ""
echo "=== [1/6] Building genuine v0.4.7.2 APKs from git worktree ==="
rm -rf "$WORKTREE_DIR"
git worktree add --detach "$WORKTREE_DIR" "$V0472_COMMIT"
cp -f "$PAOS_PROJECT_ROOT/.paos-env-root" "$WORKTREE_DIR/.paos-env-root" 2>/dev/null || true

(
  cd "$WORKTREE_DIR"
  PAOS_SIGNING_PROPS="$PAOS_ENV_ROOT/keystores/signing.properties" ./gradlew \
    :android:phone-agent:assembleDebug :android:phone-agent:assembleDebugAndroidTest \
    :android:apps:notes:assembleDebug \
    :android:apps:todo:assembleDebug \
    :android:apps:calendar:assembleDebug \
    --console=plain
)

OLD_AGENT_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
OLD_AGENT_TEST_APK="$WORKTREE_DIR/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
OLD_NOTES_APK="$WORKTREE_DIR/android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
OLD_TODO_APK="$WORKTREE_DIR/android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
OLD_CAL_APK="$WORKTREE_DIR/android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk"

echo ""
echo "=== [2/6] Building current v0.4.8.1 APKs + AndroidTest APK ==="
./gradlew \
  :android:phone-agent:assembleDebug :android:phone-agent:assembleDebugAndroidTest \
  :android:apps:notes:assembleDebug \
  :android:apps:todo:assembleDebug \
  :android:apps:calendar:assembleDebug \
  --console=plain

NEW_AGENT_TEST_APK="$PAOS_PROJECT_ROOT/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"

echo ""
echo "=== [3/6] Starting PAOS Emulator & Installing Genuine v0.4.7.2 Suite ==="
./scripts/emulator.sh start --headless
SERIAL="$(./scripts/emulator.sh serial)"
./scripts/emulator.sh verify-serial "$SERIAL"

adb -s "$SERIAL" shell settings put global window_animation_scale 0 || true
adb -s "$SERIAL" shell settings put global transition_animation_scale 0 || true
adb -s "$SERIAL" shell settings put global animator_duration_scale 0 || true
adb -s "$SERIAL" logcat -c || true

for pkg in com.paos.notes com.paos.todo com.paos.calendar com.paos.phoneagent com.paos.phoneagent.test; do
  adb -s "$SERIAL" uninstall "$pkg" >/dev/null 2>&1 || true
done

adb -s "$SERIAL" install -r "$OLD_AGENT_APK"
adb -s "$SERIAL" install -r "$OLD_NOTES_APK"
adb -s "$SERIAL" install -r "$OLD_TODO_APK"
adb -s "$SERIAL" install -r "$OLD_CAL_APK"
adb -s "$SERIAL" install -r "$OLD_AGENT_TEST_APK"

echo "--- Installed v0.4.7.2 Versions (BEFORE Upgrade) ---"
for pkg in com.paos.phoneagent com.paos.notes com.paos.todo com.paos.calendar; do
  VER="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionName=/{print $1; exit}')"
  CODE="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionCode=/{print $1; exit}')"
  printf '  [OLD] %-22s %s (%s)\n' "$pkg" "$VER" "$CODE"
done

LOCAL_MODEL_HOST="$PAOS_ENV_ROOT/models/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
if [ ! -f "$LOCAL_MODEL_HOST" ]; then
  echo "ERROR: Required local model missing at $LOCAL_MODEL_HOST" >&2
  exit 1
fi
adb -s "$SERIAL" push "$LOCAL_MODEL_HOST" /data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm

echo ""
echo "=== [4/6] Seeding Real Data on v0.4.7.2 (Notes, Todo, Calendar, Cloud Config, Local Model, Chat History, Memories, Proactive Tasks, Legacy v1 Remote Grants, zh-CN Locale) ==="
# Run v0.4.7.2's own instrumentation tests to genuinely populate v0.4.7.2 databases & preferences!
# 1. Seed real Notes, Todo, Calendar + encrypted chat history + APP permissions on v0.4.7.2
adb -s "$SERIAL" shell am instrument -w \
  -e class com.paos.phoneagent.Phase34SessionHistoryStreamingAndVoiceE2eTest#test1StrictTriAppJointPlanningOverRealSseStreamingVerifiesToolOutputsAndDatabases \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner | tee /dev/stderr | grep -Fq "OK (1 test)"

# 2. Seed real proactive scheduled tasks & run history on v0.4.7.2
adb -s "$SERIAL" shell am instrument -w \
  -e class com.paos.phoneagent.Phase35ProactiveAndPreFixesE2eTest#test2RealWorkManagerAutoTriggerLocalRuleZeroModelAndEncryptedSqliteAudit \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner | tee /dev/stderr | grep -Fq "OK (1 test)"

# 3. Seed real encrypted long-term memories on v0.4.7.2
adb -s "$SERIAL" shell am instrument -w \
  -e class com.paos.phoneagent.Phase36MemoryAndPreFixesE2eTest#test2MemoryCrudEncryptionAuditSecretRejectionConflictUpdateAndLocalZeroHttpQuery \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner | tee /dev/stderr | grep -Fq "OK (1 test)"

# 4. Seed real imported Qwen2.5-1.5B-Instruct local model + Cloud config with real AndroidKeyStore API key on v0.4.7.2!
adb -s "$SERIAL" shell am instrument -w \
  -e class com.paos.phoneagent.Phase372SecurityAndToolRegressionE2eTest#test1_e2eRetroactivePrivilegeDenialNonResurrectionAndKeystoreCredentialRotation \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner | tee /dev/stderr | grep -Fq "OK (1 test)"

# 5. Seed real OS per-app zh-CN locale & a genuine v0.4.7.2 legacy v1 paired peer + legacy v1 remote grant!
adb -s "$SERIAL" shell cmd locale set-app-locales com.paos.phoneagent --locales zh-CN
adb -s "$SERIAL" shell "run-as com.paos.phoneagent mkdir -p shared_prefs"
cat <<'EOF' | adb -s "$SERIAL" shell "run-as com.paos.phoneagent tee shared_prefs/paos_trusted_devices.xml >/dev/null"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="peers_json">{&quot;peers&quot;:[{&quot;deviceId&quot;:&quot;mac-legacy-v0472&quot;,&quot;deviceName&quot;:&quot;LegacyMacV0472&quot;,&quot;deviceType&quot;:&quot;MAC_DESKTOP&quot;,&quot;certSha256&quot;:&quot;aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&quot;,&quot;certPem&quot;:&quot;-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----&quot;,&quot;endpointUrl&quot;:&quot;https://127.0.0.1:18443&quot;}]}</string>
</map>
EOF
cat <<'EOF' | adb -s "$SERIAL" shell "run-as com.paos.phoneagent tee shared_prefs/paos_device_permissions.xml >/dev/null"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="snapshot_json">{&quot;toolGrants&quot;:[&quot;mac-legacy-v0472|paos.notes|notes.list&quot;],&quot;egressGrants&quot;:[],&quot;boundToolGrants&quot;:[{&quot;peerDeviceId&quot;:&quot;mac-legacy-v0472&quot;,&quot;appId&quot;:&quot;paos.notes&quot;,&quot;toolName&quot;:&quot;notes.list&quot;,&quot;peerCertSha256&quot;:&quot;aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&quot;,&quot;grantSchemaVersion&quot;:1}],&quot;boundEgressGrants&quot;:[]}</string>
</map>
EOF

adb -s "$SERIAL" shell am force-stop com.paos.phoneagent
sleep 1

echo ""
echo "=== [5/6] Performing REAL In-Place Cross-Version Upgrade (v0.4.7.2 -> v0.4.8.1) via ./scripts/install.sh (NO uninstall, NO pm clear) ==="
./scripts/install.sh --serial "$SERIAL" --launch
adb -s "$SERIAL" install -r "$NEW_AGENT_TEST_APK"
sleep 3

echo "--- Installed v0.4.8.1 Versions (AFTER Upgrade) ---"
for pkg in com.paos.phoneagent com.paos.notes com.paos.todo com.paos.calendar; do
  VER="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionName=/{print $1; exit}')"
  CODE="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionCode=/{print $1; exit}')"
  printf '  [NEW] %-22s %s (%s)\n' "$pkg" "$VER" "$CODE"
done

echo ""
echo "=== [6/6] Running Post-Upgrade Data, Security & Legacy-Grant Rejection Verification ==="
OUT="$(adb -s "$SERIAL" shell am instrument -w -r \
  -e class com.paos.phoneagent.Phase381FinalAcceptanceE2eTest#test3_verifyPostUpgradeFromV0472PreservesDataAndRejectsLegacyGrants \
  com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)"
echo "$OUT"
if ! echo "$OUT" | grep -Fq "OK (1 test)"; then
  echo "ERROR: Post-upgrade verification FAILED!" >&2
  exit 1
fi

echo "--- Post-Upgrade Audit Log ---"
adb -s "$SERIAL" logcat -d -s PAOS_PHASE381_UPGRADE_V0472:I || true

echo ""
echo "=== [PASS] REAL Cross-Version Upgrade v0.4.7.2 -> v0.4.8.1 VERIFIED! ==="
