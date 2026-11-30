# Personal Agent OS (PAOS) — macOS Project-Level Isolated Development Environment

This document records the exact, verified macOS development environment provisioned for PAOS Phase 0 under `PAOS_ENV_ROOT` (default: `<repo>/.dev-env/`), without `sudo`, without Homebrew global installs, and without touching user shell profiles (`~/.zshrc`, `~/.zprofile`, `~/.bashrc`) or system Java locations (`/Library/Java/JavaVirtualMachines`).

---

## 1. Verified Host Machine

| Property | Observed Value |
|---|---|
| Operating System | macOS 27.2.1 (Build `26B131`) |
| CPU Architecture | `arm64` (Apple Silicon — native ARM64 toolchain, zero Rosetta) |
| Memory | 16 GiB |
| Free Disk Space | 359 GiB available of 460 GiB |
| Emulator Hardware Acceleration | Apple Hypervisor Framework (`kern.hv_support = 1`) |
| Connected Physical Android Devices | None (verified on native ARM64 Android 35 Emulator) |
| System Base Tools Reused | `/usr/bin/git` (2.54.0), `/usr/bin/curl` (8.7.1), `/usr/bin/tar`, `/usr/bin/unzip`, `/usr/bin/shasum`, `/usr/bin/openssl` |

---

## 2. Pinned Toolchain & Dependency Versions (with Compatibility Rationale)

All toolchain versions are pinned in `scripts/env-versions.env` and `gradle/libs.versions.toml`:

| Component | Pinned Version | Install Path (under `PAOS_ENV_ROOT`) | Compatibility Rationale |
|---|---|---|---|
| **JDK** | Eclipse Temurin 17 LTS (`17.0.21.1+2`, macOS `aarch64`) | `.dev-env/jdk/Contents/Home` | Official LTS baseline required by AGP 8.7.x, Gradle 8.9, and Kotlin 2.0.21; SHA-256 verified. |
| **Gradle Wrapper** | `8.9` (`distributionSha256Sum` pinned) | `.dev-env/gradle/wrapper/dists` | Stable pairing for AGP 8.7.3 & Kotlin 2.0.21. |
| **Android Gradle Plugin (AGP)** | `8.7.3` | `.dev-env/gradle/caches` | Mature stable release supporting Android API 35, Gradle 8.9, and JDK 17. |
| **Kotlin / Compose / Serialization** | Kotlin `2.0.21`, KSP `2.0.21-1.0.28`, Compose BOM `2024.10.01`, Coroutines `1.9.0`, Serialization `1.7.3` | `.dev-env/gradle/caches` | Exact Kotlin + KSP version match required for Room 2.6.1 annotation processing. |
| **Room** | `2.6.1` | `.dev-env/gradle/caches` | Stable SQLite ORM with `withTransaction` atomic coroutine transactions. |
| **Android Command-line Tools** | `16111833` (`mac_arm64`, Android CLI 23.0.0) | `.dev-env/android-sdk/cmdline-tools/latest` | Native Apple Silicon binary; SHA-1 verified. |
| **Android Platform SDK** | `platforms;android-35` (compileSdk/targetSdk 35, minSdk 26) | `.dev-env/android-sdk/platforms/android-35` | Stable Android 15 SDK; API 26+ provides native `java.time`. |
| **Android Build Tools** | `35.0.0` (+ AGP default `34.0.0`) | `.dev-env/android-sdk/build-tools/` | Native macOS `aapt2`, `apksigner`, `d8`. |
| **Android Platform Tools** | `r37.0.3` (`adb 1.0.41`) | `.dev-env/android-sdk/platform-tools` | Official ADB client & daemon. |
| **Android Emulator** | `37.3.10.0` (build `16970787`, `darwin_aarch64`) | `.dev-env/android-sdk/emulator` | Native Apple Silicon HVF emulator. |
| **AVD System Image** | `system-images;android-35;google_apis;arm64-v8a` (rev 9) | `.dev-env/android-sdk/system-images/android-35/google_apis/arm64-v8a` | Native ARM64 image matching Apple Silicon host (boots in ~20s). |
| **Project AVD** | `paos_api35_arm64_v8a` (Pixel 6 profile, 3 GiB RAM) | `.dev-env/avd/paos_api35_arm64_v8a.avd` | Isolated from global AVDs via `ANDROID_AVD_HOME`. |
| **Dev Signing Keystores** | `paos-dev.jks` (first-party) & `paos-untrusted-test.jks` (negative security test) | `.dev-env/keystores/` | RSA-2048 PKCS12, generated locally with random passwords, gitignored, mode `0600`. |

---

## 3. Environment Variables and Directory Layout

All scripts source `scripts/env.sh`, which exports project-scoped variables strictly for the invoking process and its children:

- `PAOS_ENV_ROOT`: default `<repo>/.dev-env` (override via env var `PAOS_ENV_ROOT` or `./scripts/bootstrap.sh --env-root <path>`)
- `JAVA_HOME=$PAOS_ENV_ROOT/jdk/Contents/Home`
- `ANDROID_HOME=$PAOS_ENV_ROOT/android-sdk` (`ANDROID_SDK_ROOT` matches)
- `ANDROID_USER_HOME=$PAOS_ENV_ROOT/android-home`
- `ANDROID_EMULATOR_HOME=$PAOS_ENV_ROOT/android-home`
- `ANDROID_AVD_HOME=$PAOS_ENV_ROOT/avd`
- `GRADLE_USER_HOME=$PAOS_ENV_ROOT/gradle`
- `TMPDIR=$PAOS_ENV_ROOT/tmp`

---

## 4. Measured Disk Usage

Measured via `du -sh .dev-env .dev-env/*` after full bootstrap, build, unit tests, and emulator E2E verification:

| Directory | Actual Disk Usage | Contents |
|---|---:|---|
| `.dev-env/android-sdk` | **5.7 GiB** | cmdline-tools, platform-35, build-tools, platform-tools, emulator, ARM64 system image |
| `.dev-env/gradle` | **1.6 GiB** | Gradle 8.9 distribution, Maven/Google dependency caches, build cache |
| `.dev-env/avd` | **1.3 GiB** | `paos_api35_arm64_v8a.avd` virtual disk & config |
| `.dev-env/downloads` | **483 MiB** | Verified archives (Temurin JDK 17, cmdline-tools, Gradle 8.9) |
| `.dev-env/android-home` | **331 MiB** | Embedded Android CLI runtime & emulator preferences |
| `.dev-env/jdk` | **310 MiB** | Extracted Temurin JDK 17 (`Contents/Home`) |
| `.dev-env/tmp` | **145 MiB** | Project-scoped temporary files |
| `.dev-env/logs` | **92 KiB** | Bootstrap, emulator, and E2E verification logs |
| `.dev-env/keystores` | **12 KiB** | Local dev signing keystores & `signing.properties` |
| **Total (`.dev-env/`)** | **9.9 GiB** | Fully removable via `rm -rf .dev-env` |

---

## 5. Files Outside `PAOS_ENV_ROOT` & System Dependencies

Verified via `./scripts/doctor.sh` and `ls -ld ~/.android ~/.gradle`:

1. **`~/.gradle`**: **Does NOT exist** (100% isolated inside `.dev-env/gradle/`).
2. **`~/.android/` (`12 KiB` total)**:
   - `~/.android/adbkey` & `~/.android/adbkey.pub` (`2.4 KiB`): Created by `adb` daemon when starting the shared local ADB server on TCP port `5037`. Keeping ADB's host keypair here is intentional and avoids disrupting existing user ADB device authorizations across other projects.
   - `~/.android/analytics.settings` (`127 bytes`): Written by AGP 8.7.3's telemetry settings check (note: AGP 8.7.3 rejects setting both `ANDROID_USER_HOME` and `ANDROID_PREFS_ROOT` simultaneously, so `scripts/env.sh` sets `ANDROID_USER_HOME` only).
3. **`<repo>/local.properties`**: Generated locally by `scripts/bootstrap.sh` pointing `sdk.dir` to `$ANDROID_HOME`; gitignored.
4. **System Tools**: Relies only on built-in macOS `/usr/bin` utilities (`git`, `curl`, `tar`, `unzip`, `shasum`, `openssl`).

---

## 6. Observed Platform & Tooling Constraints

1. **Gradle 8.9 Native VFS File Watching on macOS 27.2.1 (Darwin 26)**:
   - Enabling Gradle's native FSEvents VFS watcher caused Gradle 8.9 daemons to stall indefinitely at build start on macOS 27.2.1.
   - Resolved cleanly by setting `org.gradle.vfs.watch=false` in `gradle.properties`. With this flag, builds complete in 1–37 seconds with full task caching.
2. **Android Command-line Tools rev `16111833` CLI Change**:
   - In rev `16111833`, `sdkmanager --licenses` is deprecated in favor of the bundled `android` CLI (`android --no-metrics sdk install`), which uses `/` path separators.
   - `scripts/bootstrap.sh` explicitly displays the Android SDK Terms URL (`https://developer.android.com/studio/terms`), requires either interactive confirmation or `--accept-licenses`, records consent, and invokes `android --no-metrics sdk install` cleanly.
3. **Headless Emulator GPU Rendering**:
   - `scripts/emulator.sh start --headless` launches with `-no-window -gpu swiftshader_indirect -no-audio -no-boot-anim -port 5560` (starting from port 5560 to avoid colliding with another project's default `emulator-5554`) and stops strictly the PAOS AVD serial via `adb -s <serial> emu kill`.

---

## 7. Initialization, Build, Test, and Safe Reset Procedures

### Initialize (Idempotent)

```bash
# Default location (.dev-env/)
./scripts/bootstrap.sh --accept-licenses

# Or custom directory
./scripts/bootstrap.sh --env-root /path/to/paos-env --accept-licenses

# Verify environment
./scripts/doctor.sh
```

### Build & Test

```bash
# Build Phone Agent APK, Notes APK, and Untrusted Caller test APK
./scripts/build.sh

# Run pure-JVM protocol/conformance tests + Android JVM unit tests
./scripts/test.sh --jvm-only

# Manage project-scoped emulator
./scripts/emulator.sh status
./scripts/emulator.sh start --headless
./scripts/emulator.sh stop

# Run full automated end-to-end emulator acceptance suite
./scripts/e2e-verify.sh
```

### Safe Cleanup & Rebuild

Because all project-scoped dependencies reside inside `PAOS_ENV_ROOT`:

```bash
# 1. Stop project emulator if running (never stops other projects' emulators)
./scripts/emulator.sh stop

# 2. Remove isolated environment and generated local.properties
rm -rf .dev-env local.properties .paos-env-root

# 3. Rebuild from scratch
./scripts/bootstrap.sh --accept-licenses
./scripts/build.sh
./scripts/test.sh --jvm-only
```
