#!/usr/bin/env bash
# Runs pure-JVM protocol/conformance tests, Android JVM unit tests,
# and (ONLY when the dedicated PAOS project emulator is online) Android integration tests.
# Never automatically targets personal devices or other projects' emulators.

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

echo "=== 1. Running Pure-JVM Protocol, Agent Runtime, Network mTLS & Desktop Gateway/CLI Tests ==="
./gradlew \
  :android:protocol-core:test \
  :android:memory-core:test \
  :android:agent-core:test \
  :android:model-openai-compatible:test \
  :network-core:test \
  :transport-https:test \
  :desktop-gateway:test \
  :desktop-cli:test \
  --console=plain

echo ""
echo "=== 2. Running Android Module Unit Tests ==="
./gradlew \
  :android:agent-sdk:testDebugUnitTest \
  :android:app-locale:testDebugUnitTest \
  :android:transport-binder:testDebugUnitTest \
  :android:phone-gateway:testDebugUnitTest \
  :android:apps:notes:testDebugUnitTest \
  :android:apps:todo:testDebugUnitTest \
  :android:apps:calendar:testDebugUnitTest \
  :android:phone-agent:testDebugUnitTest \
  --console=plain

if [ "$RUN_ANDROID_TESTS" = "no" ]; then
  echo ""
  echo "Skipping Android instrumented tests (--jvm-only)."
  exit 0
fi

PAOS_SERIAL="$("$SCRIPT_DIR/emulator.sh" serial 2>/dev/null || true)"
if [ -z "$PAOS_SERIAL" ]; then
  if [ "$RUN_ANDROID_TESTS" = "yes" ]; then
    echo "ERROR: --with-android requested, but dedicated PAOS project emulator ($PAOS_AVD_NAME) is not running." >&2
    echo "Start it via: ./scripts/emulator.sh start --headless" >&2
    exit 1
  else
    echo ""
    echo "=== 3. Android Instrumented Tests: SKIPPED (dedicated PAOS emulator '$PAOS_AVD_NAME' not running) ==="
    echo "Note: Non-project devices/emulators are intentionally ignored."
    echo "Start project emulator via: ./scripts/emulator.sh start --headless"
    exit 0
  fi
fi

echo ""
echo "=== 3. Running Android Instrumented Integration Tests on Verified PAOS Emulator ($PAOS_SERIAL) ==="
"$SCRIPT_DIR/emulator.sh" verify-serial "$PAOS_SERIAL"
ANDROID_SERIAL="$PAOS_SERIAL" ./gradlew \
  :android:apps:notes:connectedDebugAndroidTest \
  :android:apps:todo:connectedDebugAndroidTest \
  :android:apps:calendar:connectedDebugAndroidTest \
  :android:phone-agent:connectedDebugAndroidTest \
  --console=plain
