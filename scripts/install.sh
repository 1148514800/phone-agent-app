#!/usr/bin/env bash
# Installs or upgrades the 4 official PAOS APKs in the required dependency order:
#   1. PAOS Phone Agent (com.paos.phoneagent) — defines AAP signature permission & Gateway host
#   2. PAOS Notes       (com.paos.notes)
#   3. PAOS Todo        (com.paos.todo)
#   4. PAOS Calendar    (com.paos.calendar)
#
# Upgrade safety:
# - Uses `adb install -r` (in-place upgrade) and NEVER uninstalls or clears user data.
# - Existing notes, todos, calendar events, model configs, memories, tasks, and valid v2
#   permissions are preserved. Legacy remote grants lacking full v2 identity binding are
#   automatically invalidated (default-deny) until re-authorized.
#
# Usage:
#   ./scripts/install.sh [--serial <adb-serial>] [--build] [--launch]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

SERIAL=""
DO_BUILD=0
DO_LAUNCH=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --serial)
      SERIAL="${2:-}"
      shift 2
      ;;
    --build)
      DO_BUILD=1
      shift
      ;;
    --launch)
      DO_LAUNCH=1
      shift
      ;;
    -h|--help)
      sed -n '1,18p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

if [ "$DO_BUILD" = "1" ]; then
  ./scripts/build.sh
fi

PHONE_AGENT_APK="$PAOS_PROJECT_ROOT/android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk"
NOTES_APK="$PAOS_PROJECT_ROOT/android/apps/notes/build/outputs/apk/debug/notes-debug.apk"
TODO_APK="$PAOS_PROJECT_ROOT/android/apps/todo/build/outputs/apk/debug/todo-debug.apk"
CALENDAR_APK="$PAOS_PROJECT_ROOT/android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk"

for apk in "$PHONE_AGENT_APK" "$NOTES_APK" "$TODO_APK" "$CALENDAR_APK"; do
  if [ ! -f "$apk" ]; then
    echo "ERROR: Missing APK: $apk (run ./scripts/build.sh or pass --build)" >&2
    exit 1
  fi
done

if [ -z "$SERIAL" ]; then
  DEVICES="$(adb devices | awk 'NR>1 && $2=="device" {print $1}')"
  COUNT="$(printf '%s\n' "$DEVICES" | sed '/^$/d' | wc -l | tr -d ' ')"
  if [ "$COUNT" = "0" ]; then
    echo "ERROR: No connected Android device or emulator found via adb." >&2
    exit 1
  elif [ "$COUNT" != "1" ]; then
    echo "ERROR: Multiple Android devices detected ($COUNT). Pass --serial <device-id>." >&2
    printf '%s\n' "$DEVICES" >&2
    exit 1
  fi
  SERIAL="$(printf '%s\n' "$DEVICES" | head -n 1)"
fi

echo "=== Installing / Upgrading PAOS v0.4.8 Suite on $SERIAL ==="
echo "Order: Phone Agent -> Notes -> Todo -> Calendar (in-place adb install -r, preserves user data)"

adb -s "$SERIAL" install -r "$PHONE_AGENT_APK"
adb -s "$SERIAL" install -r "$NOTES_APK"
adb -s "$SERIAL" install -r "$TODO_APK"
adb -s "$SERIAL" install -r "$CALENDAR_APK"

echo ""
echo "=== Installed PAOS Packages ==="
for pkg in com.paos.phoneagent com.paos.notes com.paos.todo com.paos.calendar; do
  VER="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionName=/{print $1; exit}')"
  CODE="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionCode=/{print $1; exit}')"
  printf '  [OK] %-22s %s (%s)\n' "$pkg" "${VER:-unknown}" "${CODE:-unknown}"
done

if [ "$DO_LAUNCH" = "1" ]; then
  echo ""
  echo "=== Launching PAOS Phone Agent ==="
  adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
fi
