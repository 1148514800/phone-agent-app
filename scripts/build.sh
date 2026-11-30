#!/usr/bin/env bash
# Builds Phone Agent APK and Notes APK using the isolated project environment and Gradle Wrapper.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

[ -x "./gradlew" ] || { echo "ERROR: ./gradlew not found." >&2; exit 1; }
[ -f "$PAOS_SIGNING_PROPS" ] || { echo "ERROR: Signing config missing at $PAOS_SIGNING_PROPS. Run ./scripts/bootstrap.sh first." >&2; exit 1; }

echo "=== Building PAOS Phase 0 APKs ==="
echo "JAVA_HOME        : $JAVA_HOME"
echo "ANDROID_HOME     : $ANDROID_HOME"
echo "GRADLE_USER_HOME : $GRADLE_USER_HOME"

./gradlew \
  :android:phone-agent:assembleDebug \
  :android:apps:notes:assembleDebug \
  :android:apps:untrusted-caller:assembleDebug \
  --console=plain "$@"

PHONE_AGENT_APK="$PAOS_PROJECT_ROOT/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
NOTES_APK="$PAOS_PROJECT_ROOT/android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
UNTRUSTED_APK="$PAOS_PROJECT_ROOT/android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk"

echo ""
echo "=== Built APKs ==="
for apk in "$PHONE_AGENT_APK" "$NOTES_APK" "$UNTRUSTED_APK"; do
  if [ -f "$apk" ]; then
    SIZE="$(du -h "$apk" | awk '{print $1}')"
    printf '  [OK] %s (%s)\n' "$apk" "$SIZE"
  else
    printf '  [MISSING] %s\n' "$apk" >&2
    exit 1
  fi
done
