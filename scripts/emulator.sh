#!/usr/bin/env bash
# Manages the PAOS project-scoped Android Emulator AVD without affecting other projects' emulators.
# Verifies BOTH unique per-env AVD name AND exact filesystem AVD path (`emu avd path`) to prevent
# cross-project emulator misidentification.
# Usage: scripts/emulator.sh <create|start|status|stop|serial|verify-serial> [--headless]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

mkdir -p "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME" "$PAOS_LOGS_DIR"

STATE_FILE="$ANDROID_AVD_HOME/${PAOS_AVD_NAME}.state"
EMU_LOG="$PAOS_LOGS_DIR/emulator-${PAOS_AVD_NAME}.log"

normalize_path() {
  local p="${1%/}"
  if [ -d "$p" ]; then
    (cd "$p" && pwd -P)
  else
    printf '%s\n' "$p"
  fi
}

is_paos_dedicated_serial() {
  local serial="$1"
  [[ "$serial" == emulator-* ]] || return 1

  local state
  state="$(adb -s "$serial" get-state 2>/dev/null | tr -d '\r' || true)"
  [ "$state" = "device" ] || return 1

  local is_qemu
  is_qemu="$(adb -s "$serial" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r' || true)"
  [ "$is_qemu" = "1" ] || return 1

  local avd_name avd_path expected_path norm_actual
  avd_name="$(adb -s "$serial" emu avd name 2>/dev/null | head -n 1 | tr -d '\r' || true)"
  [ "$avd_name" = "$PAOS_AVD_NAME" ] || return 1

  avd_path="$(adb -s "$serial" emu avd path 2>/dev/null | head -n 1 | tr -d '\r' || true)"
  [ -n "$avd_path" ] || return 1

  expected_path="$(normalize_path "$PAOS_AVD_PATH")"
  norm_actual="$(normalize_path "$avd_path")"
  [ "$norm_actual" = "$expected_path" ]
}

find_paos_serial() {
  local serial state _
  while read -r serial state _; do
    [ "$state" = "device" ] || continue
    if is_paos_dedicated_serial "$serial"; then
      echo "$serial"
      return 0
    fi
  done < <(adb devices 2>/dev/null | tail -n +2)
  return 1
}

cmd_create() {
  if [ -d "$PAOS_AVD_PATH" ]; then
    echo "AVD '$PAOS_AVD_NAME' already exists at $PAOS_AVD_PATH"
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
    --path "$PAOS_AVD_PATH"

  local cfg="$PAOS_AVD_PATH/config.ini"
  if [ -f "$cfg" ]; then
    grep -q '^hw.keyboard=' "$cfg" || echo "hw.keyboard=yes" >> "$cfg"
    grep -q '^hw.ramSize=' "$cfg" || echo "hw.ramSize=4096" >> "$cfg"
  fi
  echo "AVD '$PAOS_AVD_NAME' created successfully at $PAOS_AVD_PATH."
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

  local port=5560
  while lsof -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; do
    port=$((port + 2))
  done

  local emu_args=(
    -avd "$PAOS_AVD_NAME"
    -port "$port"
    -memory 6144
    -no-snapshot-save
    -no-boot-anim
    -no-audio
    -gpu swiftshader_indirect
  )
  if [ "$headless" = "1" ]; then
    emu_args+=(-no-window)
  fi
  # Work around macOS HVF Apple Silicon M4/M5 exposing ARMv9 SME flags in /proc/cpuinfo
  # while trapping `rdsvl` (SIGILL) inside guest Linux (XNNPACK / LiteRT-LM CPU init).
  if [ "$(uname -s)" = "Darwin" ] && [ "$(uname -m)" = "arm64" ]; then
    emu_args+=(-qemu -append "arm64.nosme")
  fi

  echo "Starting PAOS emulator '$PAOS_AVD_NAME' on port $port (log: $EMU_LOG)..."
  nohup "$ANDROID_HOME/emulator/emulator" "${emu_args[@]}" >"$EMU_LOG" 2>&1 &
  local pid=$!
  local serial="emulator-$port"
  printf 'PID=%s\nSERIAL=%s\nPORT=%s\nAVD=%s\nAVD_PATH=%s\n' "$pid" "$serial" "$port" "$PAOS_AVD_NAME" "$PAOS_AVD_PATH" > "$STATE_FILE"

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
      if adb -s "$serial" shell pm path android >/dev/null 2>&1 && is_paos_dedicated_serial "$serial"; then
        echo "PAOS emulator ready & verified: $serial (PID=$pid, AVD=$PAOS_AVD_NAME)"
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
  echo "AVD Path        : $PAOS_AVD_PATH"
  if [ -d "$PAOS_AVD_PATH" ]; then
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

cmd_verify_serial() {
  local target="${1:-}"
  [ -n "$target" ] || { echo "ERROR: verify-serial requires a device serial" >&2; exit 2; }
  if is_paos_dedicated_serial "$target"; then
    echo "VERIFIED PAOS dedicated test emulator: $target ($PAOS_AVD_NAME @ $PAOS_AVD_PATH)"
    return 0
  else
    echo "ERROR: Device '$target' is NOT the verified PAOS project emulator ($PAOS_AVD_NAME @ $PAOS_AVD_PATH). Refusing destructive test operations." >&2
    return 1
  fi
}

case "${1:-}" in
  create)        shift; cmd_create "$@" ;;
  start)         shift; cmd_start "$@" ;;
  status)        shift; cmd_status "$@" ;;
  stop)          shift; cmd_stop "$@" ;;
  serial)        shift; cmd_serial "$@" ;;
  verify-serial) shift; cmd_verify_serial "$@" ;;
  *)
    echo "Usage: scripts/emulator.sh <create|start|status|stop|serial|verify-serial> [--headless]" >&2
    exit 2
    ;;
esac
