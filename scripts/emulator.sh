#!/usr/bin/env bash
# Manages the PAOS project-scoped Android Emulator AVD without affecting other projects' emulators.
# Usage: scripts/emulator.sh <create|start|status|stop|serial> [--headless]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

mkdir -p "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME" "$PAOS_LOGS_DIR"

STATE_FILE="$ANDROID_AVD_HOME/${PAOS_AVD_NAME}.state"
EMU_LOG="$PAOS_LOGS_DIR/emulator-${PAOS_AVD_NAME}.log"

find_paos_serial() {
  local serial avd_name
  while read -r serial state _; do
    [ "$state" = "device" ] || continue
    [[ "$serial" == emulator-* ]] || continue
    avd_name="$(adb -s "$serial" emu avd name 2>/dev/null | head -n 1 | tr -d '\r')"
    if [ "$avd_name" = "$PAOS_AVD_NAME" ]; then
      echo "$serial"
      return 0
    fi
  done < <(adb devices 2>/dev/null | tail -n +2)
  return 1
}

cmd_create() {
  if [ -d "$ANDROID_AVD_HOME/${PAOS_AVD_NAME}.avd" ]; then
    echo "AVD '$PAOS_AVD_NAME' already exists at $ANDROID_AVD_HOME/${PAOS_AVD_NAME}.avd"
    return 0
  fi

  local sysimg_dir="$ANDROID_HOME/system-images/android-${PAOS_ANDROID_AVD_API}/${PAOS_ANDROID_AVD_TAG}/${PAOS_AVD_ABI}"
  if [ ! -d "$sysimg_dir" ]; then
    echo "ERROR: System image '$PAOS_SYSTEM_IMAGE' is not installed. Run ./scripts/bootstrap.sh first." >&2
    exit 1
  fi

  echo "Creating project AVD '$PAOS_AVD_NAME' ($PAOS_SYSTEM_IMAGE, device=$PAOS_ANDROID_AVD_DEVICE)..."
  echo "no" | avdmanager create avd \
    --name "$PAOS_AVD_NAME" \
    --package "$PAOS_SYSTEM_IMAGE" \
    --device "$PAOS_ANDROID_AVD_DEVICE" \
    --path "$ANDROID_AVD_HOME/${PAOS_AVD_NAME}.avd"

  # Ensure reasonable RAM & hardware keyboard config
  local cfg="$ANDROID_AVD_HOME/${PAOS_AVD_NAME}.avd/config.ini"
  if [ -f "$cfg" ]; then
    grep -q '^hw.keyboard=' "$cfg" || echo "hw.keyboard=yes" >> "$cfg"
    grep -q '^hw.ramSize=' "$cfg" || echo "hw.ramSize=3072" >> "$cfg"
  fi
  echo "AVD '$PAOS_AVD_NAME' created successfully."
}

cmd_start() {
  local headless=0
  for arg in "$@"; do
    case "$arg" in
      --headless) headless=1 ;;
    esac
  done

  cmd_create

  local existing=""
  if existing="$(find_paos_serial 2>/dev/null)"; then
    echo "PAOS emulator '$PAOS_AVD_NAME' is already running on $existing."
    return 0
  fi

  # Pick an available even emulator console port in 5560..5580 so we don't collide with default 5554
  local port=5560
  while lsof -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; do
    port=$((port + 2))
  done

  local emu_args=(
    -avd "$PAOS_AVD_NAME"
    -port "$port"
    -no-snapshot-save
    -no-boot-anim
    -no-audio
    -gpu swiftshader_indirect
  )
  if [ "$headless" = "1" ]; then
    emu_args+=(-no-window)
  fi

  echo "Starting PAOS emulator '$PAOS_AVD_NAME' on port $port (log: $EMU_LOG)..."
  nohup "$ANDROID_HOME/emulator/emulator" "${emu_args[@]}" >"$EMU_LOG" 2>&1 &
  local pid=$!
  local serial="emulator-$port"
  printf 'PID=%s\nSERIAL=%s\nPORT=%s\nAVD=%s\n' "$pid" "$serial" "$port" "$PAOS_AVD_NAME" > "$STATE_FILE"

  echo "Waiting for $serial to boot (timeout 180s)..."
  local deadline=$(( $(date +%s) + 180 ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if ! kill -0 "$pid" 2>/dev/null; then
      echo "ERROR: Emulator process exited prematurely. Last 40 log lines:" >&2
      tail -n 40 "$EMU_LOG" >&2 || true
      rm -f "$STATE_FILE"
      exit 1
    fi
    local boot_completed
    boot_completed="$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
    if [ "$boot_completed" = "1" ]; then
      # Wait briefly for package manager to be ready
      if adb -s "$serial" shell pm path android >/dev/null 2>&1; then
        echo "PAOS emulator ready: $serial (PID=$pid)"
        return 0
      fi
    fi
    sleep 2
  done

  echo "ERROR: Timed out waiting for $serial to complete boot. Log: $EMU_LOG" >&2
  exit 1
}

cmd_status() {
  echo "AVD Name        : $PAOS_AVD_NAME"
  echo "AVD Home        : $ANDROID_AVD_HOME"
  if [ -d "$ANDROID_AVD_HOME/${PAOS_AVD_NAME}.avd" ]; then
    echo "AVD Created     : yes"
  else
    echo "AVD Created     : no"
  fi
  local serial=""
  if serial="$(find_paos_serial 2>/dev/null)"; then
    local boot_state
    boot_state="$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || echo unknown)"
    echo "Running         : yes ($serial, sys.boot_completed=$boot_state)"
  else
    echo "Running         : no"
  fi
  if [ -f "$STATE_FILE" ]; then
    echo "State File      : $STATE_FILE"
    sed 's/^/  /' "$STATE_FILE"
  fi
}

cmd_stop() {
  local serial=""
  if serial="$(find_paos_serial 2>/dev/null)"; then
    echo "Stopping PAOS emulator $serial ($PAOS_AVD_NAME)..."
    adb -s "$serial" emu kill || true
    # Wait up to 20s for graceful shutdown
    local i=0
    while [ "$i" -lt 20 ]; do
      if ! find_paos_serial >/dev/null 2>&1; then
        break
      fi
      sleep 1
      i=$((i + 1))
    done
  fi

  if [ -f "$STATE_FILE" ]; then
    local saved_pid=""
    saved_pid="$(awk -F= '/^PID=/{print $2}' "$STATE_FILE" || true)"
    if [ -n "$saved_pid" ] && kill -0 "$saved_pid" 2>/dev/null; then
      # Double-check the PID actually belongs to our AVD before signalling
      if ps -p "$saved_pid" -o args= 2>/dev/null | grep -Fq "$PAOS_AVD_NAME"; then
        echo "Sending SIGTERM to PAOS emulator PID $saved_pid..."
        kill "$saved_pid" 2>/dev/null || true
      fi
    fi
    rm -f "$STATE_FILE"
  fi
  echo "PAOS emulator '$PAOS_AVD_NAME' stopped (other emulators untouched)."
}

cmd_serial() {
  find_paos_serial
}

case "${1:-}" in
  create) shift; cmd_create "$@" ;;
  start)  shift; cmd_start "$@" ;;
  status) shift; cmd_status "$@" ;;
  stop)   shift; cmd_stop "$@" ;;
  serial) shift; cmd_serial "$@" ;;
  *)
    echo "Usage: scripts/emulator.sh <create|start|status|stop|serial> [--headless]" >&2
    exit 2
    ;;
esac
