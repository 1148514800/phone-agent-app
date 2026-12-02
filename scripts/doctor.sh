#!/usr/bin/env bash
# Diagnoses PAOS project-scoped macOS environment, paths, versions, disk usage, and devices.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

FAILURES=0

ok()   { printf '[OK]   %s\n' "$*"; }
warn() { printf '[WARN] %s\n' "$*"; }
err()  { printf '[FAIL] %s\n' "$*"; FAILURES=$((FAILURES + 1)); }

echo "=== PAOS Environment Doctor ==="
echo "Project Root        : $PAOS_PROJECT_ROOT"
echo "PAOS_ENV_ROOT       : $PAOS_ENV_ROOT"
echo "macOS Version       : $(sw_vers -productVersion) ($(sw_vers -buildVersion))"
echo "CPU Architecture    : $PAOS_HOST_ARCH (Target AVD ABI: $PAOS_AVD_ABI)"
echo "HVF Acceleration    : $(sysctl -n kern.hv_support 2>/dev/null || echo unknown)"
echo "Memory              : $(( $(sysctl -n hw.memsize) / 1024 / 1024 / 1024 )) GiB"
echo "Disk Free (root)    : $(df -h "$PAOS_PROJECT_ROOT" | awk 'NR==2 {print $4 " free of " $2}')"
if [ -d "$PAOS_ENV_ROOT" ]; then
  echo "Env Disk Usage      : $(du -sh "$PAOS_ENV_ROOT" 2>/dev/null | awk '{print $1}')"
fi
echo ""

echo "=== Isolated Paths ==="
echo "JAVA_HOME           : $JAVA_HOME"
echo "ANDROID_HOME        : $ANDROID_HOME"
echo "ANDROID_USER_HOME   : $ANDROID_USER_HOME"
echo "ANDROID_AVD_HOME    : $ANDROID_AVD_HOME"
echo "GRADLE_USER_HOME    : $GRADLE_USER_HOME"
echo "TMPDIR              : $TMPDIR"
echo ""

echo "=== Tool Checks ==="
if [ -x "$JAVA_HOME/bin/java" ]; then
  JAVA_ACTUAL="$(command -v java)"
  JAVA_VER="$("$JAVA_HOME/bin/java" -version 2>&1 | head -n 1)"
  if [ "$JAVA_ACTUAL" = "$JAVA_HOME/bin/java" ]; then
    ok "java ($JAVA_ACTUAL): $JAVA_VER"
  else
    warn "java resolves to $JAVA_ACTUAL instead of $JAVA_HOME/bin/java"
  fi
else
  err "Project JDK missing at $JAVA_HOME/bin/java (run ./scripts/bootstrap.sh)"
fi

for bin_name in sdkmanager avdmanager adb emulator; do
  bin_path="$(command -v "$bin_name" 2>/dev/null || true)"
  if [ -n "$bin_path" ] && [[ "$bin_path" == "$PAOS_ENV_ROOT"* ]]; then
    ok "$bin_name: $bin_path"
  elif [ -n "$bin_path" ]; then
    warn "$bin_name found outside PAOS_ENV_ROOT: $bin_path"
  else
    err "$bin_name not found in PATH"
  fi
done

if [ -x "$ANDROID_HOME/platform-tools/adb" ]; then
  echo "       adb version: $("$ANDROID_HOME/platform-tools/adb" version | head -n 1)"
fi
if [ -x "$ANDROID_HOME/emulator/emulator" ]; then
  echo "       emulator   : $("$ANDROID_HOME/emulator/emulator" -version 2>/dev/null | head -n 1)"
fi

echo ""
echo "=== SDK Packages & Config ==="
for rel in \
  "platforms/android-${PAOS_ANDROID_COMPILE_SDK}" \
  "build-tools/${PAOS_ANDROID_BUILD_TOOLS}" \
  "platform-tools" \
  "emulator"; do
  if [ -e "$ANDROID_HOME/$rel" ]; then
    ok "SDK $rel present"
  else
    err "SDK $rel missing"
  fi
done

if [ -e "$ANDROID_HOME/licenses/android-sdk-license" ] || [ -e "$ANDROID_HOME/.paos-android-sdk-license-consent" ]; then
  ok "SDK license acceptance recorded"
else
  err "SDK license acceptance missing"
fi

SYSIMG_DIR="$ANDROID_HOME/system-images/android-${PAOS_ANDROID_AVD_API}/${PAOS_ANDROID_AVD_TAG}/${PAOS_AVD_ABI}"
if [ -d "$SYSIMG_DIR" ]; then
  ok "System image present: $PAOS_SYSTEM_IMAGE"
else
  warn "System image missing: $PAOS_SYSTEM_IMAGE (emulator requires it)"
fi

if [ -f "$PAOS_PROJECT_ROOT/local.properties" ]; then
  ok "local.properties: $(grep '^sdk.dir=' "$PAOS_PROJECT_ROOT/local.properties" || echo missing sdk.dir)"
else
  err "local.properties missing"
fi

if [ -f "$PAOS_SIGNING_PROPS" ]; then
  ok "Project dev signing.properties present at $PAOS_SIGNING_PROPS"
else
  err "Signing config missing at $PAOS_SIGNING_PROPS"
fi

if [ -x "$PAOS_PROJECT_ROOT/gradlew" ]; then
  ok "Gradle wrapper present: $PAOS_PROJECT_ROOT/gradlew"
else
  warn "Gradle wrapper not yet initialized at $PAOS_PROJECT_ROOT/gradlew"
fi

echo ""
echo "=== Home Directory Isolation Check ==="
for home_dir in "$HOME/.android" "$HOME/.gradle"; do
  if [ -e "$home_dir" ]; then
    warn "Detected $home_dir (note: check whether pre-existing or created by tools)"
  else
    ok "$home_dir does not exist (clean isolation)"
  fi
done

echo ""
echo "=== Desktop Gateway Isolation Check ==="
DESKTOP_DIR="$PAOS_ENV_ROOT/desktop"
if [ -d "$DESKTOP_DIR" ]; then
  ok "Desktop runtime directory isolated under $DESKTOP_DIR"
  if [ -f "$DESKTOP_DIR/identity/device-keystore.p12" ]; then
    P12_PERM="$(stat -f '%Lp' "$DESKTOP_DIR/identity/device-keystore.p12" 2>/dev/null || echo unknown)"
    if [ "$P12_PERM" = "600" ]; then
      ok "Desktop PKCS#12 keystore file permissions: 0600"
    else
      warn "Desktop PKCS#12 keystore permissions are $P12_PERM (expected 600)"
    fi
  fi
else
  ok "Desktop runtime directory will be initialized under $DESKTOP_DIR on first start"
fi
if [ -x "$PAOS_PROJECT_ROOT/scripts/desktop.sh" ]; then
  ok "Desktop management script present: $PAOS_PROJECT_ROOT/scripts/desktop.sh"
else
  err "Desktop management script missing at $PAOS_PROJECT_ROOT/scripts/desktop.sh"
fi

echo ""
echo "=== Emulator & Connected Devices ==="
if [ -d "$PAOS_AVD_PATH" ]; then
  ok "Project AVD '$PAOS_AVD_NAME' exists at $PAOS_AVD_PATH"
else
  warn "Project AVD '$PAOS_AVD_NAME' not created yet (run ./scripts/emulator.sh create)"
fi

if command -v adb >/dev/null 2>&1; then
  adb devices -l || true
fi

echo ""
if [ "$FAILURES" -eq 0 ]; then
  echo "Doctor summary: ALL REQUIRED CHECKS PASSED."
  exit 0
else
  echo "Doctor summary: $FAILURES check(s) failed."
  exit 1
fi
