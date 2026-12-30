#!/usr/bin/env bash
# Builds the eight PAOS APKs using the isolated project environment and Gradle Wrapper.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

[ -x "./gradlew" ] || { echo "ERROR: ./gradlew not found." >&2; exit 1; }
[ -f "$PAOS_SIGNING_PROPS" ] || { echo "ERROR: Signing config missing at $PAOS_SIGNING_PROPS. Run ./scripts/bootstrap.sh first." >&2; exit 1; }

# Pre-build signing verification: fail-closed if keystore cert != signing.properties,
# and fail with exit 2 when PAOS_EXPECTED_CERT_SHA256 is set and mismatches (cross-signed).
python3 -B "$SCRIPT_DIR/verify_signing.py" \
  --reference-manifest windows072=docs/evidence/phone-agent-0.7.2/signing-compatibility.json \
  --reference-manifest mac080=docs/evidence/paos-0.8.0/verification.json \
  --reference-manifest mac081=docs/evidence/paos-0.8.1/verification.json \
  --signing-props "$PAOS_SIGNING_PROPS" ${PAOS_EXPECTED_CERT_SHA256:+--expected-cert "$PAOS_EXPECTED_CERT_SHA256" --strict-upgrade}

echo "=== Building PAOS Official APKs (Phone Agent v0.8.3, Notes v0.1.4, Todo v0.1.3, Calendar v0.1.4, AI Camera v0.8.1, AI Gallery v0.5.1, Alarm v0.1.2, Expense v0.1.3), Desktop CLI & Security Test APK ==="
echo "JAVA_HOME        : $JAVA_HOME"
echo "ANDROID_HOME     : $ANDROID_HOME"
echo "GRADLE_USER_HOME : $GRADLE_USER_HOME"

./gradlew \
  :android:phone-agent:assembleDebug \
  :android:apps:notes:assembleDebug \
  :android:apps:todo:assembleDebug \
  :android:apps:calendar:assembleDebug \
  :android:apps:alarm:assembleDebug \
  :android:apps:camera:assembleDebug \
  :android:apps:gallery:assembleDebug \
  :android:apps:expense:assembleDebug \
  :android:apps:untrusted-caller:assembleDebug \
  :desktop-cli:installDist \
  --console=plain "$@"

PHONE_AGENT_APK="$PAOS_PROJECT_ROOT/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
NOTES_APK="$PAOS_PROJECT_ROOT/android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
TODO_APK="$PAOS_PROJECT_ROOT/android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
CALENDAR_APK="$PAOS_PROJECT_ROOT/android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk"
ALARM_APK="$PAOS_PROJECT_ROOT/android/apps/alarm/build/outputs/apk/debug/alarm-debug.apk"
CAMERA_APK="$PAOS_PROJECT_ROOT/android/apps/camera/build/outputs/apk/debug/camera-debug.apk"
GALLERY_APK="$PAOS_PROJECT_ROOT/android/apps/gallery/build/outputs/apk/debug/gallery-debug.apk"
EXPENSE_APK="$PAOS_PROJECT_ROOT/android/apps/expense/build/outputs/apk/debug/expense-debug.apk"
UNTRUSTED_APK="$PAOS_PROJECT_ROOT/android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk"
DESKTOP_CLI_BIN="$PAOS_PROJECT_ROOT/desktop-cli/build/install/desktop-cli/bin/desktop-cli"

echo ""
echo "=== Built Official APKs ==="
for apk in "$PHONE_AGENT_APK" "$NOTES_APK" "$TODO_APK" "$CALENDAR_APK" "$ALARM_APK" "$CAMERA_APK" "$GALLERY_APK" "$EXPENSE_APK"; do
  if [ -f "$apk" ]; then
    SIZE="$(du -h "$apk" | awk '{print $1}')"
    printf '  [OK] %s (%s)\n' "$apk" "$SIZE"
  else
    printf '  [MISSING] %s\n' "$apk" >&2
    exit 1
  fi
done
echo "=== Built Desktop Gateway & Mac CLI Distribution ==="
if [ -x "$DESKTOP_CLI_BIN" ]; then
  printf '  [OK] %s\n' "$DESKTOP_CLI_BIN"
else
  printf '  [MISSING] %s\n' "$DESKTOP_CLI_BIN" >&2
  exit 1
fi
echo "=== Built Security Test APK ==="
if [ -f "$UNTRUSTED_APK" ]; then
  SIZE="$(du -h "$UNTRUSTED_APK" | awk '{print $1}')"
  printf '  [OK] %s (%s)\n' "$UNTRUSTED_APK" "$SIZE"
else
  printf '  [MISSING] %s\n' "$UNTRUSTED_APK" >&2
  exit 1
fi

python3 -B "$SCRIPT_DIR/verify_signing.py" --signing-props "$PAOS_SIGNING_PROPS" --strict-upgrade --suite \
  "$PHONE_AGENT_APK" "$NOTES_APK" "$TODO_APK" "$CALENDAR_APK" "$CAMERA_APK" "$GALLERY_APK" "$ALARM_APK" "$EXPENSE_APK"
