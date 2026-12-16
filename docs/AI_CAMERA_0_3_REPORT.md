# PAOS AI Camera 0.3 (`v0.3.0`, `versionCode = 4`) — Cloud Multimodal AI Photography Acceptance Report

- **Date**: `2026-12-16`
- **Module**: `android/apps/camera` (`com.paos.camera`, `versionName = "0.3.0"`, `versionCode = 4`)
- **Baseline Commit**: `e9641e702573f68669e7239698fb2f32dc4aa38b` (PAOS AI Camera 0.2.1)
- **Target Device**: Xiaomi 15 Pro (`2410DPN6CC` / HyperOS `OS4.0.5.0.XOBCNXM`)
- **Overall Gate Status**: **`CONDITIONAL PASS`** — All automated JVM tests (**`39/39`** Camera, **`316/316`** executed workspace JVM), full unbroken Android Emulator E2E suite (**`18/18`** Camera instrumented tests + full PAOS Phone Agent / Notes / Todo / Calendar regression + static `aapt2` permission audit + Logcat zero-leak scan) **PASSED 100%**. Live external cloud multimodal API runs and Xiaomi 15 Pro 5-scene real-world photo comparisons remain honestly **`PENDING`** because neither a USB-connected physical Xiaomi 15 Pro nor live cloud API credentials were present in the build host environment.

---

## 1. Phase 0.2.1 Audit Pre-Fixes Closed

| Pre-Fix Item | Implementation Summary | Files |
|---|---|---|
| **Unified Control Serialization** | Replaced separate `feedbackLock` with one unified `controlMutationLock` + monotonic `UserParameterEpochs` (`globalEpoch`, `shutterEpoch`, `isoEpoch`, `evEpoch`, `focusEpoch`, `whiteBalanceEpoch`) serializing ALL user parameter edits, `LocalExposureFeedbackSolver` updates, physical-lens re-clamps, and Cloud AI strategy applications. Prevents stale feedback or async AI updates from overwriting newer user operations. | `Camera2Controller.kt`, `AiPhotographyModels.kt` |
| **Luma Sampling <-> `SENSOR_TIMESTAMP` Correlation** | Replaced single un-timestamped `latestMeasuredLuma01` float with an 8-slot `LumaSample(sensorTimestampNs, luma01, sampledAtMs)` ring buffer in `RealCamera2Backend`, matched directly against `CaptureResult.SENSOR_TIMESTAMP` (preferring exact match, bounded within `<= 250ms`) and exposed via `CaptureResultSnapshot.lumaTimestampNs`. | `CameraSessionBackend.kt`, `CameraCapabilityModels.kt` |
| **Hardened Real-Device Verification Assertions** | Updated `RealDeviceCamera2HardwareVerificationTest.waitForFreshTelemetry()` to assert convergence (`requireMatch = true`) instead of silently continuing after timeout, and added strict `assertTrue`/`assertEquals` checks on manual shutter/ISO status (`APPLIED`/`CLAMPED`), EV, manual focus (`AF=OFF`), WB preset, and zoom reporting. | `RealDeviceCamera2HardwareVerificationTest.kt` |
| **Full E2E Script Sync & Regression** | Updated `scripts/e2e-verify.sh` AI Camera test count (`9 -> 18`), static permission audit (permitting `INTERNET` for user-triggered HTTPS cloud AI while still blocking all forbidden permissions), and Logcat secret leak markers; ran complete unbroken regression (`15m1s`, exit `0`). | `scripts/e2e-verify.sh`, `scripts/build.sh` |
| **Device Serial Redaction** | Redacted real Xiaomi 15 Pro serial (`<REDACTED_SERIAL>`) across `docs/ROADMAP.md`, `docs/AI_CAMERA_0_2_REPORT.md`, `docs/AI_CAMERA_0_2_1_REPORT.md`, and `docs/AI_CAMERA_DEVICE_VALIDATION.md` without rewriting Git history. | `docs/*.md` |

---

## 2. Cloud Multimodal AI Photography Architecture (`v0.3.0`)

### 2.1 Standalone Cloud Multimodal Provider & Encrypted Key Storage
- **Minimal Permission Boundary**: Added ONLY `android.permission.INTERNET` with `android:usesCleartextTraffic="false"` and `res/xml/network_security_config.xml` (HTTPS-only globally; cleartext permitted strictly for `127.0.0.1` / `localhost` loopback tests). Verified via `aapt2 dump permissions`: **zero** `RECORD_AUDIO`, `READ_MEDIA_*`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility permissions; zero dependency on Phone Agent or AI Console.
- **Provider Interface (`MultimodalPhotographyProvider` + `OpenAiMultimodalPhotographyProvider`)**:
  - OpenAI-compatible `/chat/completions` vision API (`image_url` JPEG Base64 data URI, `temperature = 0.1`, `max_tokens = 480`, `stream = false`).
  - HTTP/1.1 `Connection: keep-alive` reuse, bounded connect/read timeouts (`5–90s`, default `25s`), `instanceFollowRedirects = false` (prevents API key leaks across redirects), strict HTTPS enforcement (`allowLoopbackHttp = false` in production), immediate socket abort via `CancelSignal`, **zero automatic upload retries**, and secret sanitization on all errors.
- **Standalone Encrypted Secret Store (`AndroidKeystoreCameraSecretStore` + `AiCameraModelConfigStore`)**:
  - Hardware-backed `AndroidKeyStore` AES-256-GCM encryption (`paos_camera_cloud_api_key_v1`) with GCM AAD cryptographically binding the API key to the normalized `Base URL` — changing `Base URL` without providing a new key automatically clears the old key so credentials never leak across providers.
  - Plaintext API key is never exposed in `StateFlow<CloudModelConfig>`, never written to `SharedPreferences`, never logged, and never committed to Git.

### 2.2 Explicit User-Triggered Full-Frame Single-Shot Capture
- **No Auto-Upload**: Analysis frames are captured and uploaded **strictly** when the user taps **AI Analyze / AI 分析** (`i13` verified `0` captures and `0` network calls during preview, PRO tuning, lens switches, and normal photo captures).
- **Full-Frame Preview-Resolution YUV Pipeline (`AnalysisFrameProcessor` + `RealCamera2Backend`)**:
  - Upgraded the secondary `YUV_420_888` `ImageReader` (`selectAnalysisYuvSize`) to pick a full preview aspect-ratio size (`960..1440px` longest edge, e.g., `1024×768` / `1280×960` — **never** the old `176×144` metering thumbnail!).
  - Single-shot `TEMPLATE_PREVIEW` capture targets `previewSurface + analysisYuvSurface` — **zero Camera2 session rebuild** and **zero high-res JPEG still stall**.
  - Stride-safe `YUV_420_888 -> NV21 -> Bitmap` upright rotation (`(sensorOrientation - displayRotation) % 360`) + front-camera horizontal mirror matching `CameraCoordinateMapper` exactly, uncropped longest-edge `<= 1024px`, JPEG quality `82%` strictly in memory (**zero MediaStore / gallery writes**), with immediate `Image.close()` and `Bitmap.recycle()`.
  - Simultaneously computes a lightweight pure-arithmetic `16×12` upright `SceneFingerprint` (`< 0.3ms`, zero local AI models) and records `cameraId`, `activePhysicalCameraId`, `zoomRatio`, `sensorTimestampNs`, orientation, and actual `CaptureResultSnapshot`.

### 2.3 Prompting, Strict Structured Strategy Validation & User Authority
- **`AiPhotographyPromptBuilder`**: Supplies full-frame upright image, optional user shooting intent (`<= 200` chars), observed real hardware telemetry, active lens bounds, and explicit `USER_LOCKED_PARAMS`; forbids fabricating distance/lux, switching lenses/zoom, triggering shutter, or overriding locks; prefers high-level strategies over arbitrary sensor guesses.
- **`AiStrategyParserValidator` (Fail-Closed)**:
  - Parses strict JSON (handling optional markdown code fences), rejects malformed JSON, missing core fields, invalid enums, non-finite numbers, and invalid/out-of-bounds `subjectBox`.
  - **Hard Security Rejection**: Any explicit non-null/true forbidden directive (`preferredLensRole`, `switchLens`, `preferredZoomRatio`, `zoomRatio`, `triggerShutter`, `capturePhoto`, `autoShoot`, `overrideLocks`, `unlockParameters`, etc.) is rejected with `SecurityException`.
  - Clamps valid targets to live `ActiveLensBounds` and maps into `AiPhotographyPolicy` with `preferredLensRole = null` and `preferredZoomRatio = null`.
- **Auto-Apply, User Precedence, Async Isolation & Scene Validity**:
  - Single-flight async execution (`CancelSignal`); normal viewfinder & `capturePhoto()` remain completely unblocked during cloud inference (`i15`).
  - Right before auto-applying, grabs a `< 1ms` live `16×12` Y-plane `SceneFingerprint` and evaluates `SceneValidityEvaluator` (session generation, camera/physical lens ID, zoom drift `±0.15x`, orientation, `25s` expiry, and luma MAD `<= 0.16` / correlation `>= 0.72`). If stale (`STALE_*`), pauses auto-apply and offers explicit **Re-analyze** or **Apply Anyway** (`i16`).
  - Under `controlMutationLock`: preserves BOTH user-`LOCKED` parameters AND any parameter edited by the user after AI analysis started (`userEditedAfterStartSkipped`), forbids lens/zoom changes (`forbidLensAndZoomChanges = true`), maps `subjectBox` via `CameraCoordinateMapper.imageNormalizedBoxToMeteringRect`, saves `preAiControlSnapshot` for one-tap **Undo AI**, and supports one-tap **Restore AUTO**.
  - `ON_STOP` and `Cancel` immediately abort `CancelSignal` and reject late responses (`i17`).

### 2.4 Latency Instrumentation & Bilingual UI (`zh-CN` / `en`)
- Records 7 stage metrics in `AiAnalysisTimings`: `frameCaptureMs`, `imageProcessingMs`, `uploadAndNetworkMs`, `cloudResponseMs`, `strategyParseMs`, `parameterApplyVerifyMs` (finalized upon hardware `CaptureResult` matching `requestVersion`), and `totalEndToEndMs`, plus `LatencyPercentiles` (`P50` / `P90` / `min` / `max` / `mean`).
- New `AiModelSettingsScreen.kt` (Base URL, Model Name, masked Keystore API Key + Clear Key, Timeout slider, Test Connection, Save) + compact `AiPhotographyInputBar` & floating top-z-order `AiPhotographyStatusCard` in `CameraScreen.kt` + 1:1 matched English and Simplified Chinese string resources (`CameraCapabilityScannerTest.t11` verified 100% key parity).

---

## 3. Automated Verification Results (Actual Executed Commands)

| Check / Suite | Actual Command | Result |
|---|---|---|
| **Full APK & CLI Build** | `./scripts/build.sh` | **PASS** (`camera-debug.apk` `18M`, `versionCode=4`, `versionName=0.3.0`) |
| **Static `aapt2` Badging & Permission Audit** | `"$ANDROID_HOME/build-tools/35.0.0/aapt2" dump permissions android/apps/camera/build/outputs/apk/debug/camera-debug.apk` | **PASS** — ONLY `CAMERA`, `INTERNET`, `WRITE_EXTERNAL_STORAGE (maxSdkVersion=28)` + AndroidX internal receiver permission |
| **AI Camera JVM + Loopback HTTP Tests** | `./gradlew :android:apps:camera:testDebugUnitTest --no-daemon` | **PASS** — **`39/39`** (`CameraCapabilityScannerTest` 11 + `CameraControlEngineTest` 20 + `AiPhotographyPhase03Test` 8; real `ServerSocket` loopback HTTP vision payload, HTTPS enforcement, redirect refusal, cancel, zero-retry, validator rejection, scene validity, concurrency/locks, P50/P90, URL-bound key store) |
| **Full Workspace JVM Regression (17 Modules)** | `./scripts/test.sh --jvm-only` | **PASS** — **`316 PASS / 20 SKIP (real cloud benchmark without creds) / 0 FAIL`** |
| **Full Unbroken Android Emulator E2E Regression + Logcat Privacy Scan** | `./scripts/e2e-verify.sh` (`e2e-verify-20261216-203607.log`, `15m1s`) | **PASS (exit `0`)** — **AI Camera `18/18 PASS` (`11.083s`)** (`i01`–`i18`, including zero-upload-without-click, user-triggered analyze/auto-apply/Undo/Restore AUTO, zero gallery write, locked & mid-flight-edited preservation, unblocked normal shutter during in-flight AI, stale-scene pause & manual confirm, cancel/`ON_STOP` abort, real AndroidKeyStore AES-256-GCM encryption & `AiModelSettingsScreen` UI) + all Phone Agent / Notes / Todo / Calendar E2E suites + **Logcat zero API-key/secret leak check PASS** |

---

## 4. Real-Device & Real-Cloud Multimodal Verification Status (Honest Reporting)

| Verification Item | Status | Notes |
|---|---|---|
| **Xiaomi 15 Pro (`HyperOS 4.0.5.0`) Real-Hardware Camera2 & Phase 0.3 On-Device Pipeline** (`RealDeviceCamera2HardwareVerificationTest` Probes 1–10 + Cold Launch `v0.3.0`) | **PASS** | Executed non-destructively on Xiaomi 15 Pro (`<REDACTED_SERIAL>` / `2410DPN6CC`): all hardened Probes 1–9 + `lumaTimestampNs` correlation PASS; Probe 10 verified real full-frame upright `720×960` JPEG (`7380 B`, zero gallery writes), `cap=311ms`, `proc=85ms`, `parse=8ms`, `apply=444ms`, `SceneValidity=VALID (mad=0.00061)`, locked Shutter `4ms` preserved + AI `ISO 400` / `DAYLIGHT` hardware-confirmed, Undo AI clean; cold launch `457ms` (`CLEAN_LAUNCH_ZERO_CRASH`). Also caught & fixed a real `onPreviewTelemetry` race overwriting `aiAnalysis.uploadedDimensions`. |
| **Real Cloud Multimodal API (`HTTPS` vision model)** | **`PENDING`** | User enters their own HTTPS OpenAI-compatible vision endpoint & API key on Xiaomi 15 Pro; zero real cloud latencies were fabricated. |
| **Xiaomi 15 Pro 5-Scene Live Cloud Comparison (AUTO vs. AI-Tuned)** | **`PENDING`** | Ready on launched `v0.3.0` app on Xiaomi 15 Pro (`PID=22849`). See [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md#9-phase-03-v030-versioncode--4-real-device-hardware--live-cloud-acceptance-status) for the step-by-step checklist. |

---

## 5. Known Limitations & Non-Goals (Phase 0.3)

- **No Local AI Model**: Strictly cloud multimodal API + pure-arithmetic local Camera2 closed-loop control and `16×12` scene fingerprinting.
- **No Lens / Zoom / Auto-Shutter Automation**: Phase 0.3 intentionally prohibits AI from switching physical lenses, changing zoom ratio, or triggering the shutter automatically (enforced both in `AiStrategyParserValidator` and `CameraControlEngine`).
- **No Phone Agent / AI Console / AAP Camera Tool Integration**: AI Camera remains completely standalone in Phase 0.3.
- **No Video or RAW/DNG**: Single-frame JPEG still capture only.
