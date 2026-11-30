#!/usr/bin/env bash
# Runs pure-JVM protocol/conformance tests, Android JVM unit tests,
# and (when an Android device/emulator is online) Android instrumented integration tests.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

RUN_ANDROID_TESTS="auto"
for arg in "$@"; do
  case "$arg" in
    --jvm-only) RUN_ANDROID_TESTS="no" ;;
    --with-android) RUN_ANDROID_TESTS="yes" ;;
  esac
done

echo "=== 1. Running Pure-JVM Protocol & Conformance Tests ==="
./gradlew :android:protocol-core:test --console=plain

echo ""
echo "=== 2. Running Android Module Unit Tests ==="
./gradlew \
  :android:agent-sdk:testDebugUnitTest \
  :android:transport-binder:testDebugUnitTest \
  :android:phone-gateway:testDebugUnitTest \
  :android:apps:notes:testDebugUnitTest \
  :android:phone-agent:testDebugUnitTest \
  --console=plain

if [ "$RUN_ANDROID_TESTS" = "no" ]; then
  echo ""
  echo "Skipping Android instrumented tests (--jvm-only)."
  exit 0
fi

ONLINE_DEVICES="$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}')"
if [ -z "$ONLINE_DEVICES" ]; then
  if [ "$RUN_ANDROID_TESTS" = "yes" ]; then
    echo "ERROR: --with-android requested, but no online Android emulator/device found." >&2
    exit 1
  else
    echo ""
    echo "=== 3. Android Instrumented Tests: SKIPPED (no online emulator/device) ==="
    echo "Start project emulator via: ./scripts/emulator.sh start"
    exit 0
  fi
fi

echo ""
echo "=== 3. Running Android Instrumented Integration Tests ==="
echo "Online device(s): $ONLINE_DEVICES"
./gradlew \
  :android:apps:notes:connectedDebugAndroidTest \
  :android:phone-agent:connectedDebugAndroidTest \
  --console=plain
