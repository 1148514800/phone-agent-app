#!/usr/bin/env bash
# Installs or upgrades the five core PAOS APKs in the required dependency order:
#   1. PAOS Phone Agent (com.paos.phoneagent) — defines AAP signature permission & Gateway host
#   2. PAOS Notes       (com.paos.notes)
#   3. PAOS Todo        (com.paos.todo)
#   4. PAOS Calendar    (com.paos.calendar)
#   5. PAOS Alarm       (com.paos.alarm)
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
ALARM_APK="$PAOS_PROJECT_ROOT/android/apps/alarm/build/outputs/apk/debug/alarm-debug.apk"

for apk in "$PHONE_AGENT_APK" "$NOTES_APK" "$TODO_APK" "$CALENDAR_APK" "$ALARM_APK"; do
  if [ ! -f "$apk" ]; then
    echo "ERROR: Missing APK: $apk (run ./scripts/build.sh or pass --build)" >&2
    exit 1
  fi
done

if [ -z "$SERIAL" ]; then
  ALL_LINES="$(adb devices | awk 'NR>1 && NF>=2')"
  DEVICES="$(printf '%s\n' "$ALL_LINES" | awk '$2=="device" {print $1}')"
  COUNT="$(printf '%s\n' "$DEVICES" | sed '/^$/d' | wc -l | tr -d ' ')"
  if [ "$COUNT" = "0" ]; then
    echo "ERROR: No authorized Android device or emulator found via adb." >&2
    if printf '%s\n' "$ALL_LINES" | grep -q "unauthorized"; then
      echo "HINT : A phone is connected in 'unauthorized' state. Unlock your phone and tap 'Allow USB debugging'." >&2
    elif printf '%s\n' "$ALL_LINES" | grep -q "offline"; then
      echo "HINT : A device is in 'offline' state. Reconnect USB cable or restart adb." >&2
    else
      echo "HINT : Connect a USB debugging-enabled Android phone or start the emulator with ./scripts/emulator.sh start." >&2
    fi
    exit 1
  elif [ "$COUNT" != "1" ]; then
    echo "ERROR: Multiple Android devices detected ($COUNT). Pass --serial <device-id>:" >&2
    adb devices -l | awk 'NR>1 && NF>0 {print "  " $0}' >&2
    exit 1
  fi
  SERIAL="$(printf '%s\n' "$DEVICES" | head -n 1)"
fi

install_one() {
  local label="$1"
  local apk="$2"
  echo "  -> Installing $label ..."
  local out rc
  set +e
  out="$(adb -s "$SERIAL" install -r "$apk" 2>&1)"
  rc=$?
  set -e
  echo "     $out"
  if [ "$rc" -ne 0 ] || ! echo "$out" | grep -q "Success"; then
    echo "ERROR: Failed to install $label ($apk) on $SERIAL." >&2
    if echo "$out" | grep -q "INSTALL_FAILED_UPDATE_INCOMPATIBLE"; then
      echo "HINT : Existing APK was signed with a different keystore. PAOS install.sh will NEVER auto-uninstall or clear your data." >&2
      echo "       Back up your data first if you intentionally want to switch signing keys." >&2
    fi
    exit 1
  fi
}

echo "=== Installing / Upgrading PAOS v0.5.5 Suite on $SERIAL ==="
echo "Order: Phone Agent -> Notes -> Todo -> Calendar -> Alarm (in-place adb install -r, preserves user data)"
echo ""
echo "=== Pre-install Versions ==="
for pkg in com.paos.phoneagent com.paos.notes com.paos.todo com.paos.calendar com.paos.alarm; do
  VER="$(adb -s "$SERIAL" shell dumpsys package "$pkg" 2>/dev/null | awk '/versionName=/{print $1; exit}')"
  CODE="$(adb -s "$SERIAL" shell dumpsys package "$pkg" 2>/dev/null | awk '/versionCode=/{print $1; exit}')"
  if [ -n "$VER" ]; then
    printf '  [PRE] %-22s %s (%s)\n' "$pkg" "$VER" "${CODE:-unknown}"
  else
    printf '  [PRE] %-22s (not installed)\n' "$pkg"
  fi
done
echo ""

install_one "PAOS Phone Agent" "$PHONE_AGENT_APK"
install_one "PAOS Notes" "$NOTES_APK"
install_one "PAOS Todo" "$TODO_APK"
install_one "PAOS Calendar" "$CALENDAR_APK"
install_one "PAOS Alarm" "$ALARM_APK"

echo ""
echo "=== Installed PAOS Packages ==="
for pkg in com.paos.phoneagent com.paos.notes com.paos.todo com.paos.calendar com.paos.alarm; do
  VER="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionName=/{print $1; exit}')"
  CODE="$(adb -s "$SERIAL" shell dumpsys package "$pkg" | awk '/versionCode=/{print $1; exit}')"
  printf '  [OK] %-22s %s (%s)\n' "$pkg" "${VER:-unknown}" "${CODE:-unknown}"
done

if [ "$DO_LAUNCH" = "1" ]; then
  echo ""
  echo "=== Launching PAOS Phone Agent ==="
  adb -s "$SERIAL" shell am start -W -n com.paos.phoneagent/.ui.MainActivity
fi
