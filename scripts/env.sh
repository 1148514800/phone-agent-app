#!/usr/bin/env bash
# Project-scoped environment loader for Personal Agent OS (PAOS)
# Usage: source scripts/env.sh [optional_env_root]
# Does NOT modify user shell profiles (~/.zshrc, ~/.zprofile, ~/.bashrc).

if [ -n "${BASH_SOURCE[0]:-}" ]; then
  _PAOS_THIS_FILE="${BASH_SOURCE[0]}"
elif [ -n "${ZSH_VERSION:-}" ]; then
  eval '_PAOS_THIS_FILE="${(%):-%x}"'
else
  _PAOS_THIS_FILE="$0"
fi

_PAOS_SCRIPT_DIR="$(cd "$(dirname "$_PAOS_THIS_FILE")" && pwd)"
export PAOS_PROJECT_ROOT="$(cd "$_PAOS_SCRIPT_DIR/.." && pwd)"

# Load pinned toolchain versions
# shellcheck source=scripts/env-versions.env
source "$_PAOS_SCRIPT_DIR/env-versions.env"

# Resolve PAOS_ENV_ROOT (env var > local pointer file > default .dev-env)
# Note: Do not read positional $1 here because sourcing scripts/env.sh from another script
# inherits the caller's positional parameters (e.g., --jvm-only, start, status).
if [ -z "${PAOS_ENV_ROOT:-}" ]; then
  if [ -f "$PAOS_PROJECT_ROOT/.paos-env-root" ]; then
    PAOS_ENV_ROOT="$(cat "$PAOS_PROJECT_ROOT/.paos-env-root")"
  else
    PAOS_ENV_ROOT="$PAOS_PROJECT_ROOT/.dev-env"
  fi
fi

# Normalize to absolute path if parent exists
case "$PAOS_ENV_ROOT" in
  /*) ;;
  *) PAOS_ENV_ROOT="$PAOS_PROJECT_ROOT/$PAOS_ENV_ROOT" ;;
esac
export PAOS_ENV_ROOT

# Deterministic per-env hash prevents same-name AVD collisions across different checkouts/projects
_PAOS_ENV_HASH="$(printf '%s' "$PAOS_ENV_ROOT" | shasum -a 256 | awk '{print substr($1,1,8)}')"
export PAOS_ENV_HASH="$_PAOS_ENV_HASH"

# Host CPU architecture
_PAOS_HOST_ARCH="$(uname -m)"
export PAOS_HOST_ARCH="$_PAOS_HOST_ARCH"
if [ "$_PAOS_HOST_ARCH" = "arm64" ]; then
  export PAOS_AVD_ABI="arm64-v8a"
else
  export PAOS_AVD_ABI="x86_64"
fi
export PAOS_AVD_NAME="${PAOS_AVD_NAME_PREFIX}_${PAOS_AVD_ABI//-/_}_${PAOS_ENV_HASH}"
export PAOS_AVD_PATH="$PAOS_ENV_ROOT/avd/${PAOS_AVD_NAME}.avd"
export PAOS_SYSTEM_IMAGE="system-images;android-${PAOS_ANDROID_AVD_API};${PAOS_ANDROID_AVD_TAG};${PAOS_AVD_ABI}"

# Isolated tool directories
export JAVA_HOME="$PAOS_ENV_ROOT/jdk/Contents/Home"
export ANDROID_HOME="$PAOS_ENV_ROOT/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_USER_HOME="$PAOS_ENV_ROOT/android-home"
export ANDROID_EMULATOR_HOME="$PAOS_ENV_ROOT/android-home"
export ANDROID_AVD_HOME="$PAOS_ENV_ROOT/avd"
export GRADLE_USER_HOME="$PAOS_ENV_ROOT/gradle"
export TMPDIR="$PAOS_ENV_ROOT/tmp"
export PAOS_DOWNLOADS_DIR="$PAOS_ENV_ROOT/downloads"
export PAOS_KEYSTORE_DIR="$PAOS_ENV_ROOT/keystores"
export PAOS_SIGNING_PROPS="$PAOS_KEYSTORE_DIR/signing.properties"
export PAOS_LOGS_DIR="$PAOS_ENV_ROOT/logs"

# Ensure TMPDIR exists when env is sourced after bootstrap
if [ -d "$PAOS_ENV_ROOT" ]; then
  mkdir -p "$TMPDIR" 2>/dev/null || true
fi

# Prepend isolated tool binaries to PATH without duplicating entries
_paos_prepend_path() {
  local dir="$1"
  case ":$PATH:" in
    *":$dir:"*) ;;
    *) PATH="$dir:$PATH" ;;
  esac
}

_paos_prepend_path "$ANDROID_HOME/emulator"
_paos_prepend_path "$ANDROID_HOME/platform-tools"
_paos_prepend_path "$ANDROID_HOME/cmdline-tools/latest/bin"
_paos_prepend_path "$JAVA_HOME/bin"
export PATH

unset _PAOS_THIS_FILE _PAOS_SCRIPT_DIR _PAOS_HOST_ARCH _PAOS_ENV_HASH
unset -f _paos_prepend_path
