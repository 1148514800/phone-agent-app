#!/usr/bin/env bash
# Shared by verify-upgrade-v*.sh. Only the dedicated test AVD may be reset.
set -euo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/env.sh"
cd "$PAOS_PROJECT_ROOT"

device() {
  ./scripts/emulator.sh verify-serial "$SERIAL" </dev/null >/dev/null || return 1
  adb -s "$SERIAL" "$@"
}

cleanup_upgrade() {
  if [[ -n "${STAGED_MODEL:-}" ]]; then
    device shell rm -f "$STAGED_MODEL" || true
  fi
  if [[ "${STOP_EMULATOR:-0}" == 1 ]]; then
    ./scripts/emulator.sh stop || true
  fi
  rm -rf -- "$UPGRADE_TMP"
}

# Build a pinned release from its source tree without touching the user's checkout.
build_suite() {
  local dir="$1" commit="$2"
  if [[ -n "$commit" ]]; then
    mkdir "$dir"
    git archive "$commit" -- . ':(exclude)docs' | tar -xf - -C "$dir"
  fi
  (cd "$dir" && ./gradlew --console=plain :android:apps:{notes,todo,calendar}:assembleDebug \
    :android:phone-agent:assembleDebug :android:phone-agent:assembleDebugAndroidTest)
}

install_test_apk() {
  device install -r -d "$1/android/phone-agent/build/outputs/apk/androidTest/debug/phone-agent-debug-androidTest.apk"
}

check_version() {
  local info
  info="$(device shell dumpsys package com.paos.phoneagent | tr -d '\r')"
  echo "$info" | awk '/versionName=|versionCode=/{print $1}'
  if ! awk -v name="versionName=$1" -v code="versionCode=$2" '
    $1 == name { n=1 } $1 == code { c=1 } END { exit !(n && c) }
  ' <<< "$info"; then
    echo "ERROR: Expected Phone Agent v$1 (code $2)." >&2
    return 1
  fi
}

# Historical pairs use two pinned commits. The latest pair tests the working tree.
prepare_upgrade() {
  local old_version="$1" old_code="$2" old_commit="$3" target_commit="${6:-}"
  TARGET_VERSION="$4"
  TARGET_CODE="$5"
  SERIAL="$(./scripts/emulator.sh serial)" || {
    echo "Start the PAOS emulator via ./scripts/emulator.sh start --headless" >&2
    return 1
  }
  ./scripts/emulator.sh verify-serial "$SERIAL"
  UPGRADE_TMP="$(mktemp -d "$TMPDIR/upgrade.XXXXXXXX")"
  trap cleanup_upgrade EXIT
  local old="$UPGRADE_TMP/baseline" app
  TARGET_DIR="$PAOS_PROJECT_ROOT"
  if [[ -n "$target_commit" ]]; then TARGET_DIR="$UPGRADE_TMP/target"; fi
  echo "=== Building v$old_version -> v$TARGET_VERSION ==="
  build_suite "$old" "$old_commit"
  build_suite "$TARGET_DIR" "$target_commit"

  # Only reset before installing the baseline. Preserve all seeded data across the upgrade.
  local installed
  installed="$(device shell pm list packages com.paos.phoneagent | tr -d '\r')"
  for app in com.paos.phoneagent.test com.paos.phoneagent; do
    if grep -Fxq "package:$app" <<< "$installed"; then device uninstall "$app"; fi
  done
  device install -r -d "$old/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
  for app in notes todo calendar; do
    device install -r -d "$old/android/apps/$app/build/outputs/apk/debug/$app-debug.apk"
    device shell pm clear "com.paos.$app" | tr -d '\r' | grep -Fx Success
  done
  install_test_apk "$old"
  check_version "$old_version" "$old_code"
}

upgrade_in_place() {
  ./scripts/emulator.sh verify-serial "$SERIAL"
  "$TARGET_DIR/scripts/install.sh" --serial "$SERIAL"
  install_test_apk "$TARGET_DIR"
  check_version "$TARGET_VERSION" "$TARGET_CODE"
  device shell am start -W -n com.paos.phoneagent/.ui.MainActivity
  sleep 3
  device shell pidof com.paos.phoneagent
}

upgrade_test() {
  local out
  echo "[RUN] $1"
  out="$(device shell am instrument -w -r -e class "com.paos.phoneagent.$1" \
    com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner 2>&1)" || { echo "$out"; return 1; }
  out="${out//$'\r'/}"
  echo "$out"
  grep -Fxq 'OK (1 test)' <<< "$out"
  grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$out"
  [[ "$(grep -Fxc 'INSTRUMENTATION_STATUS_CODE: 0' <<< "$out")" == 1 ]]
}
