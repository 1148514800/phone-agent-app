#!/usr/bin/env bash
# Idempotent project-scoped macOS environment bootstrapper for PAOS Phase 0.
# Installs JDK 17, Android Command-line Tools, SDK platforms, build-tools, platform-tools,
# emulator, architecture-matched system image, and local dev signing keystores strictly
# inside PAOS_ENV_ROOT (default: <repo>/.dev-env).
#
# Never uses sudo, never installs via Homebrew, never touches ~/.zshrc or system JDK paths.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

CUSTOM_ENV_ROOT=""
ACCEPT_LICENSES="${PAOS_ACCEPT_ANDROID_LICENSES:-0}"
SKIP_EMULATOR_IMAGE=0

usage() {
  cat <<EOF
Usage: scripts/bootstrap.sh [options]

Options:
  --env-root <dir>     Set PAOS_ENV_ROOT (default: \$PAOS_ENV_ROOT or <repo>/.dev-env)
  --accept-licenses    Explicitly accept Android SDK licenses after displaying license notice
  --skip-system-image  Skip downloading the Android emulator system image (smaller install)
  -h, --help           Show this help message
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --env-root)
      shift
      [ $# -gt 0 ] || { echo "ERROR: --env-root requires a path argument" >&2; exit 2; }
      CUSTOM_ENV_ROOT="$1"
      ;;
    --accept-licenses)
      ACCEPT_LICENSES=1
      ;;
    --skip-system-image)
      SKIP_EMULATOR_IMAGE=1
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "ERROR: Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

if [ -n "$CUSTOM_ENV_ROOT" ]; then
  export PAOS_ENV_ROOT="$CUSTOM_ENV_ROOT"
fi

# Load project environment
_PAOS_ENV_SKIP_ARG=1
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"
unset _PAOS_ENV_SKIP_ARG

# Create isolated directory layout (never deletes existing dirs)
mkdir -p \
  "$PAOS_ENV_ROOT/jdk" \
  "$PAOS_ENV_ROOT/android-sdk" \
  "$PAOS_ENV_ROOT/android-home" \
  "$PAOS_ENV_ROOT/avd" \
  "$PAOS_ENV_ROOT/gradle" \
  "$PAOS_ENV_ROOT/downloads" \
  "$PAOS_ENV_ROOT/keystores" \
  "$PAOS_ENV_ROOT/tmp" \
  "$PAOS_ENV_ROOT/logs"

LOG_FILE="$PAOS_LOGS_DIR/bootstrap-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG_FILE") 2>&1

log() {
  printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"
}

fail() {
  log "ERROR: $*"
  log "See full log at: $LOG_FILE"
  exit 1
}

# Persist custom PAOS_ENV_ROOT pointer locally (gitignored) if non-default
if [ "$PAOS_ENV_ROOT" != "$PROJECT_ROOT/.dev-env" ]; then
  printf '%s\n' "$PAOS_ENV_ROOT" > "$PROJECT_ROOT/.paos-env-root"
  log "Saved local PAOS_ENV_ROOT pointer to $PROJECT_ROOT/.paos-env-root (gitignored)"

  # Ensure any custom env directory located inside the Git worktree can never be accidentally staged
  case "$PAOS_ENV_ROOT" in
    "$PROJECT_ROOT"/*)
      REL_ENV_DIR="${PAOS_ENV_ROOT#"$PROJECT_ROOT/"}"
      if [ -d "$PROJECT_ROOT/.git/info" ] && ! git -C "$PROJECT_ROOT" check-ignore -q "$PAOS_ENV_ROOT" 2>/dev/null; then
        EXCLUDE_FILE="$PROJECT_ROOT/.git/info/exclude"
        if ! grep -Fqx "/${REL_ENV_DIR}/" "$EXCLUDE_FILE" 2>/dev/null; then
          printf '\n# Auto-excluded custom PAOS_ENV_ROOT\n/%s/\n' "$REL_ENV_DIR" >> "$EXCLUDE_FILE"
          log "Added /${REL_ENV_DIR}/ to .git/info/exclude to prevent accidental Git tracking"
        fi
      fi
      ;;
  esac
fi

log "=== PAOS Phase 0 Environment Bootstrap ==="
log "Project root : $PROJECT_ROOT"
log "Env root     : $PAOS_ENV_ROOT"
log "Log file     : $LOG_FILE"

# 1. Host system checks
OS_NAME="$(uname -s)"
[ "$OS_NAME" = "Darwin" ] || fail "This bootstrap script targets macOS (Darwin); detected $OS_NAME."

MACOS_VER="$(sw_vers -productVersion)"
MEM_BYTES="$(sysctl -n hw.memsize)"
MEM_GB="$((MEM_BYTES / 1024 / 1024 / 1024))"
AVAIL_KB="$(df -k "$PAOS_ENV_ROOT" | awk 'NR==2 {print $4}')"
AVAIL_GB="$((AVAIL_KB / 1024 / 1024))"
HV_SUPPORT="$(sysctl -n kern.hv_support 2>/dev/null || echo 0)"

log "macOS version: $MACOS_VER"
log "CPU arch     : $PAOS_HOST_ARCH (AVD ABI: $PAOS_AVD_ABI)"
log "Memory       : ${MEM_GB} GiB"
log "Disk avail   : ${AVAIL_GB} GiB"
log "HVF support  : $HV_SUPPORT"

if [ "$AVAIL_GB" -lt 10 ]; then
  fail "Insufficient disk space (${AVAIL_GB} GiB available; at least 10 GiB recommended for JDK, Android SDK, and AVD)."
fi

for tool in git curl tar unzip shasum; do
  command -v "$tool" >/dev/null 2>&1 || fail "Required macOS base tool missing: $tool"
done

# Select arch-specific downloads
if [ "$PAOS_HOST_ARCH" = "arm64" ]; then
  JDK_FILENAME="$PAOS_JDK_ARM64_FILENAME"
  JDK_URL="$PAOS_JDK_ARM64_URL"
  JDK_SHA256="$PAOS_JDK_ARM64_SHA256"
  CMDLINE_FILENAME="$PAOS_CMDLINE_TOOLS_ARM64_FILENAME"
  CMDLINE_URL="$PAOS_CMDLINE_TOOLS_ARM64_URL"
  CMDLINE_SHA1="$PAOS_CMDLINE_TOOLS_ARM64_SHA1"
else
  JDK_FILENAME="$PAOS_JDK_X64_FILENAME"
  JDK_URL="$PAOS_JDK_X64_URL"
  JDK_SHA256="$PAOS_JDK_X64_SHA256"
  CMDLINE_FILENAME="$PAOS_CMDLINE_TOOLS_X64_FILENAME"
  CMDLINE_URL="$PAOS_CMDLINE_TOOLS_X64_URL"
  CMDLINE_SHA1="$PAOS_CMDLINE_TOOLS_X64_SHA1"
fi

download_and_verify() {
  local url="$1"
  local dest="$2"
  local algo="$3"   # sha256 or sha1
  local expected="$4"
  local label="$5"

  verify_checksum() {
    local file="$1"
    local actual=""
    if [ "$algo" = "sha256" ]; then
      actual="$(shasum -a 256 "$file" | awk '{print $1}')"
    else
      actual="$(shasum -a 1 "$file" | awk '{print $1}')"
    fi
    [ "$actual" = "$expected" ]
  }

  if [ -f "$dest" ]; then
    if verify_checksum "$dest"; then
      log "[$label] Cached download verified ($algo): $dest"
      return 0
    else
      log "[$label] Cached file checksum mismatch; moving aside and re-downloading..."
      mv "$dest" "${dest}.corrupt.$(date +%s)"
    fi
  fi

  log "[$label] Downloading from $url"
  local tmp_file="${dest}.part"
  if ! curl -fL --retry 3 --retry-delay 2 --connect-timeout 20 -o "$tmp_file" "$url"; then
    rm -f "$tmp_file"
    fail "[$label] Download failed from $url. Check network connectivity or proxy settings and re-run scripts/bootstrap.sh."
  fi

  if ! verify_checksum "$tmp_file"; then
    rm -f "$tmp_file"
    fail "[$label] Checksum verification failed ($algo expected $expected). Recovery: re-run scripts/bootstrap.sh or verify upstream release."
  fi

  mv "$tmp_file" "$dest"
  log "[$label] Download verified ($algo=$expected)"
}

# 2. Install project-scoped Temurin JDK 17
JDK_MARKER="$PAOS_ENV_ROOT/jdk/.paos-jdk-version"
if [ -x "$JAVA_HOME/bin/java" ] && [ -f "$JDK_MARKER" ] && [ "$(cat "$JDK_MARKER")" = "$PAOS_JDK_VERSION" ]; then
  log "[JDK] Already installed: $PAOS_JDK_VERSION at $JAVA_HOME"
else
  JDK_ARCHIVE="$PAOS_DOWNLOADS_DIR/$JDK_FILENAME"
  download_and_verify "$JDK_URL" "$JDK_ARCHIVE" "sha256" "$JDK_SHA256" "JDK $PAOS_JDK_VERSION"

  log "[JDK] Extracting into $PAOS_ENV_ROOT/jdk ..."
  STAGE_DIR="$TMPDIR/jdk-stage-$$"
  rm -rf "$STAGE_DIR"
  mkdir -p "$STAGE_DIR"
  tar -xzf "$JDK_ARCHIVE" -C "$STAGE_DIR"

  EXTRACTED_JDK="$(find "$STAGE_DIR" -maxdepth 2 -type d -name "Contents" | head -n 1)"
  [ -n "$EXTRACTED_JDK" ] || fail "[JDK] Unexpected archive structure; Contents/Home not found."
  JDK_TOP="$(dirname "$EXTRACTED_JDK")"

  # Only replace inside our project-scoped jdk directory
  if [ -d "$PAOS_ENV_ROOT/jdk/Contents" ]; then
    mv "$PAOS_ENV_ROOT/jdk/Contents" "$PAOS_ENV_ROOT/jdk/Contents.prev.$(date +%s)"
  fi
  mv "$JDK_TOP/Contents" "$PAOS_ENV_ROOT/jdk/Contents"
  rm -rf "$STAGE_DIR"
  printf '%s\n' "$PAOS_JDK_VERSION" > "$JDK_MARKER"
  log "[JDK] Installed successfully: $("$JAVA_HOME/bin/java" -version 2>&1 | tr '\n' ' ')"
fi

# 3. Install Android Command-line Tools
CMDLINE_MARKER="$ANDROID_HOME/cmdline-tools/latest/.paos-cmdline-rev"
SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ -x "$SDKMANAGER" ] && [ -f "$CMDLINE_MARKER" ] && [ "$(cat "$CMDLINE_MARKER")" = "$PAOS_CMDLINE_TOOLS_REV" ]; then
  log "[Android cmdline-tools] Already installed: rev $PAOS_CMDLINE_TOOLS_REV"
else
  CMDLINE_ARCHIVE="$PAOS_DOWNLOADS_DIR/$CMDLINE_FILENAME"
  download_and_verify "$CMDLINE_URL" "$CMDLINE_ARCHIVE" "sha1" "$CMDLINE_SHA1" "Android cmdline-tools $PAOS_CMDLINE_TOOLS_REV"

  log "[Android cmdline-tools] Extracting into $ANDROID_HOME/cmdline-tools/latest ..."
  STAGE_DIR="$TMPDIR/cmdline-stage-$$"
  rm -rf "$STAGE_DIR"
  mkdir -p "$STAGE_DIR" "$ANDROID_HOME/cmdline-tools"
  unzip -q "$CMDLINE_ARCHIVE" -d "$STAGE_DIR"

  [ -d "$STAGE_DIR/cmdline-tools" ] || fail "[Android cmdline-tools] Expected cmdline-tools directory inside zip."
  if [ -d "$ANDROID_HOME/cmdline-tools/latest" ]; then
    mv "$ANDROID_HOME/cmdline-tools/latest" "$ANDROID_HOME/cmdline-tools/latest.prev.$(date +%s)"
  fi
  mv "$STAGE_DIR/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -rf "$STAGE_DIR"
  printf '%s\n' "$PAOS_CMDLINE_TOOLS_REV" > "$CMDLINE_MARKER"
  log "[Android cmdline-tools] Installed successfully."
fi

# 4. Handle Android SDK Licenses explicitly (never silently bypass)
LICENSES_DIR="$ANDROID_HOME/licenses"
LICENSE_CONSENT_FILE="$ANDROID_HOME/.paos-android-sdk-license-consent"
check_licenses_present() {
  [ -f "$LICENSES_DIR/android-sdk-license" ] || [ -f "$LICENSE_CONSENT_FILE" ]
}

if check_licenses_present; then
  log "[Android SDK Licenses] Prior license acceptance recorded."
else
  log "[Android SDK Licenses] Installing Android SDK packages requires accepting the Android SDK License Agreement:"
  log "  https://developer.android.com/studio/terms"
  if [ "$ACCEPT_LICENSES" = "1" ]; then
    log "[Android SDK Licenses] Explicit acceptance flag (--accept-licenses / PAOS_ACCEPT_ANDROID_LICENSES=1) provided."
  elif [ -t 0 ]; then
    printf "Do you accept the Android SDK License Agreement at https://developer.android.com/studio/terms ? [y/N]: "
    read -r reply
    case "$reply" in
      y|Y|yes|YES) ACCEPT_LICENSES=1 ;;
      *) fail "Android SDK license agreement was not accepted. Installation aborted without installing SDK packages." ;;
    esac
  else
    fail "Android SDK licenses have not been accepted yet and stdin is non-interactive. Review https://developer.android.com/studio/terms and re-run with: scripts/bootstrap.sh --accept-licenses"
  fi

  # Run sdkmanager --licenses when supported (cmdline-tools <= 19); newer Android CLI handles licenses during install
  set +o pipefail
  yes | "$SDKMANAGER" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true
  set -o pipefail

  printf 'accepted_at=%s\nterms_url=https://developer.android.com/studio/terms\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$LICENSE_CONSENT_FILE"
  log "[Android SDK Licenses] License acceptance recorded at $LICENSE_CONSENT_FILE"
fi

# 5. Install required Android SDK packages
SDK_PACKAGES=(
  "platform-tools"
  "platforms;android-${PAOS_ANDROID_COMPILE_SDK}"
  "build-tools;${PAOS_ANDROID_BUILD_TOOLS}"
  "emulator"
)
if [ "$SKIP_EMULATOR_IMAGE" != "1" ]; then
  SDK_PACKAGES+=("$PAOS_SYSTEM_IMAGE")
fi

log "[Android SDK] Ensuring required packages are installed:"
for pkg in "${SDK_PACKAGES[@]}"; do
  log "  - $pkg"
done

# Check what is missing (support both ';' and '/' separators used by sdkmanager / android CLI)
INSTALLED_LIST="$("$SDKMANAGER" --sdk_root="$ANDROID_HOME" --list_installed 2>/dev/null || true)"
MISSING_PACKAGES=()
for pkg in "${SDK_PACKAGES[@]}"; do
  pkg_slash="$(printf '%s' "$pkg" | tr ';' '/')"
  if ! printf '%s\n' "$INSTALLED_LIST" | grep -Fq "$pkg" && ! printf '%s\n' "$INSTALLED_LIST" | grep -Fq "$pkg_slash"; then
    MISSING_PACKAGES+=("$pkg")
  fi
done

if [ "${#MISSING_PACKAGES[@]}" -eq 0 ]; then
  log "[Android SDK] All required SDK packages are already installed."
else
  log "[Android SDK] Installing ${#MISSING_PACKAGES[@]} package(s): ${MISSING_PACKAGES[*]}"
  ANDROID_CLI="$ANDROID_HOME/cmdline-tools/latest/bin/android"
  if [ -x "$ANDROID_CLI" ]; then
    # Use native Android CLI with --no-metrics; convert ';' to '/' for package paths
    CLI_PACKAGES=()
    for pkg in "${MISSING_PACKAGES[@]}"; do
      CLI_PACKAGES+=("$(printf '%s' "$pkg" | tr ';' '/')")
    done
    "$ANDROID_CLI" --no-metrics --sdk="$ANDROID_HOME" sdk install "${CLI_PACKAGES[@]}" \
      || fail "android sdk install failed. Check network/disk space and retry."
  else
    set +o pipefail
    yes | "$SDKMANAGER" --sdk_root="$ANDROID_HOME" --install "${MISSING_PACKAGES[@]}"
    SDK_RC=${PIPESTATUS[1]}
    set -o pipefail
    [ "$SDK_RC" -eq 0 ] || fail "sdkmanager failed to install packages (exit $SDK_RC). Check network/disk space and retry."
  fi
  log "[Android SDK] Package installation complete."
fi

# 6. Write gitignored local.properties pointing to isolated Android SDK
LOCAL_PROPS="$PROJECT_ROOT/local.properties"
cat > "$LOCAL_PROPS" <<EOF
# Auto-generated by scripts/bootstrap.sh (gitignored)
sdk.dir=$ANDROID_HOME
EOF
log "[local.properties] Updated $LOCAL_PROPS -> sdk.dir=$ANDROID_HOME"

# 7. Generate project-scoped local development keystores (never committed to Git)
PAOS_DEV_KEYSTORE="$PAOS_KEYSTORE_DIR/paos-dev.jks"
PAOS_UNTRUSTED_KEYSTORE="$PAOS_KEYSTORE_DIR/paos-untrusted-test.jks"

generate_random_pw() {
  openssl rand -hex 16
}

if [ -f "$PAOS_DEV_KEYSTORE" ] && [ -f "$PAOS_UNTRUSTED_KEYSTORE" ] && [ -f "$PAOS_SIGNING_PROPS" ]; then
  log "[Keystores] Project development keystores already exist in $PAOS_KEYSTORE_DIR"
else
  DEV_PW="$(generate_random_pw)"
  UNTRUSTED_PW="$(generate_random_pw)"

  if [ ! -f "$PAOS_DEV_KEYSTORE" ]; then
    log "[Keystores] Generating unified first-party dev keystore: $PAOS_DEV_KEYSTORE"
    "$JAVA_HOME/bin/keytool" -genkeypair \
      -keystore "$PAOS_DEV_KEYSTORE" \
      -storetype PKCS12 \
      -storepass "$DEV_PW" \
      -keypass "$DEV_PW" \
      -alias "paos-dev" \
      -keyalg RSA \
      -keysize 2048 \
      -validity 3650 \
      -dname "CN=PAOS Dev FirstParty, OU=Engineering, O=Personal Agent OS, L=Local, S=Local, C=US"
  fi

  if [ ! -f "$PAOS_UNTRUSTED_KEYSTORE" ]; then
    log "[Keystores] Generating separate untrusted test keystore (for negative security tests): $PAOS_UNTRUSTED_KEYSTORE"
    "$JAVA_HOME/bin/keytool" -genkeypair \
      -keystore "$PAOS_UNTRUSTED_KEYSTORE" \
      -storetype PKCS12 \
      -storepass "$UNTRUSTED_PW" \
      -keypass "$UNTRUSTED_PW" \
      -alias "paos-untrusted" \
      -keyalg RSA \
      -keysize 2048 \
      -validity 3650 \
      -dname "CN=PAOS Untrusted Caller, OU=SecurityTest, O=External, L=Local, S=Local, C=US"
  fi

  # Extract SHA-256 certificate digest of the first-party dev signing key for build-time pinning
  DEV_CERT_SHA256="$("$JAVA_HOME/bin/keytool" -list -v -keystore "$PAOS_DEV_KEYSTORE" -storepass "$DEV_PW" -alias "paos-dev" \
    | awk '/SHA256:/ {gsub(/:/, "", $2); print tolower($2); exit}')"

  umask 077
  cat > "$PAOS_SIGNING_PROPS" <<EOF
# Auto-generated by scripts/bootstrap.sh — DO NOT COMMIT TO GIT
paos.storeFile=$PAOS_DEV_KEYSTORE
paos.storePassword=$DEV_PW
paos.keyAlias=paos-dev
paos.keyPassword=$DEV_PW
paos.certSha256=$DEV_CERT_SHA256
paos.untrusted.storeFile=$PAOS_UNTRUSTED_KEYSTORE
paos.untrusted.storePassword=$UNTRUSTED_PW
paos.untrusted.keyAlias=paos-untrusted
paos.untrusted.keyPassword=$UNTRUSTED_PW
EOF
  chmod 600 "$PAOS_SIGNING_PROPS" "$PAOS_DEV_KEYSTORE" "$PAOS_UNTRUSTED_KEYSTORE"
  log "[Keystores] Generated keystores and signing.properties (SHA-256 pinned: ${DEV_CERT_SHA256:0:16}...)"
fi

log "=== Bootstrap Complete ==="
log "Next steps:"
log "  1. Check environment : ./scripts/doctor.sh"
log "  2. Build APKs        : ./scripts/build.sh"
log "  3. Run tests         : ./scripts/test.sh"
log "  4. Manage emulator   : ./scripts/emulator.sh status"
