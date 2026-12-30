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

# A single task graph lets Gradle run independent JVM and Android unit tests concurrently.
echo "=== JVM and Android module unit tests ==="
./gradlew --console=plain \
  :android:{protocol-core,memory-core,agent-core,model-openai-compatible}:test \
  :{network-core,transport-https,desktop-gateway,desktop-cli}:test \
  :android:{agent-sdk,app-locale,transport-binder,phone-gateway,apps:notes,apps:todo,apps:calendar,apps:camera,apps:gallery,apps:expense,apps:alarm,phone-agent}:testDebugUnitTest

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
  :android:apps:alarm:connectedDebugAndroidTest \
  :android:apps:camera:connectedDebugAndroidTest \
  :android:apps:gallery:connectedDebugAndroidTest \
  :android:apps:expense:connectedDebugAndroidTest \
  :android:phone-agent:connectedDebugAndroidTest \
  --console=plain
