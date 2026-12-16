# PAOS AI Camera 0.2.1 (`v0.2.1`, `versionCode = 3`) — Parameter Control Closure & Xiaomi 15 Pro Real-Device Acceptance Report

- **Date**: 2026-12-16
- **Baseline Commit**: `161000e3f0fbc5fadd068cd29e036a1224b6306d` (PAOS AI Camera `v0.2.0`)
- **Target Version**: `com.paos.camera` `v0.2.1` (`versionCode = 3`, `compileSdk = 35`, `minSdk = 26`, module `android/apps/camera`)
- **Target Device**: Xiaomi 15 Pro (`serial = <REDACTED_SERIAL>`, `2410DPN6CC`, `device = haotian`, Android 17 / SDK 37, `CP2A.260605.016` / HyperOS `OS4.0.5.0.XOBCNXM`)
- **Gate Verdict**: **HARDWARE CONTROLS & AUTOMATED SUITES PASS** — **Ready for Phase 0.3 once user completes quick interactive visual check** (preview rotation, daylight distant `5x` periscope optical switch, and gallery JPEG orientation in `Pictures/PAOS AI Camera`; app is installed and cold-launched on `<REDACTED_SERIAL>`).

---

## 1. Summary of Fixes Delivered in v0.2.1

### 1.1 Real-Time Exposure Control (Native `CONTROL_AE_PRIORITY_MODE` + Closed-Loop Local Luma Feedback)
- **API 36+ `CONTROL_AE_PRIORITY_MODE` Probing (Zero SDK Breakage)**: Kept `compileSdk = 35` inside `PAOS_ENV_ROOT` (`.dev-env`) and added public Camera2 characteristic/request/result key discovery (`android.control.aeAvailablePriorityModes` / `android.control.aePriorityMode`) in `AndroidCameraCapabilityScanner.kt`, `CameraCapabilityEvaluator.kt`, `CameraControlEngine.kt`, and `RealCamera2Backend.kt`.
  - When a device genuinely declares `SENSOR_EXPOSURE_TIME_PRIORITY` or `SENSOR_SENSITIVITY_PRIORITY`, `CameraControlEngine` selects `NATIVE_SHUTTER_PRIORITY` / `NATIVE_ISO_PRIORITY` (`CONTROL_AE_MODE_ON` + `CONTROL_AE_PRIORITY_MODE` + native EV compensation).
  - Real Xiaomi 15 Pro (`OS4.0.5.0.XOBCNXM`, SDK 37) reports `aeAvailablePriorityModes = [OFF]` only — so PAOS honestly detects `nativeShutterPrio = false`, `nativeIsoPrio = false` and activates the local closed-loop controller.
- **Lightweight Closed-Loop Local Brightness Feedback ([`LocalExposureFeedbackSolver.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/control/LocalExposureFeedbackSolver.kt))**:
  - Configures a tiny low-resolution `YUV_420_888` metering `ImageReader` (`176×144` on Xiaomi 15 Pro) once per session on capable hardware (`maxNumOutputProc >= 2`), and **only adds it as a request target when `requiresLumaFeedback == true`** (zero overhead in `AUTO` and `FULL_MANUAL`, zero session rebuilds).
  - Samples center-weighted Y-plane luma on an 8×8 strided grid (64 byte reads, `<0.05ms` CPU), linearizes sRGB luma (`luma^2.2`) against EV-shifted 18% middle gray, and applies deadband (`±0.18 EV`), damping (`k = 0.60`), per-step slew limit (`±1.5 EV`), long-exposure settle interval (`max(280ms, shutterMs + 160ms)`), and minimum-delta gating to avoid flicker or request spam.
  - **Hard invariant**: Locked Shutter in Shutter-Priority or locked ISO in ISO-Priority is **never** modified by the feedback loop or `AE_ON`.

### 1.2 White Balance Lock Distinction & Real Hardware 3×3 Color Correction Matrix
- **Strict Lock-Source Separation (`WhiteBalanceLockSource`: `AUTO_AWB` / `MANUAL_CC` / `PRESET`)**:
  - Locking from `AUTO` uses `CONTROL_AWB_MODE_AUTO` + `CONTROL_AWB_LOCK = true` (preserving current auto WB look without color jump).
  - Locking from `MANUAL` (e.g., `3200K` approx Kelvin) keeps `CONTROL_AWB_MODE_OFF` + `COLOR_CORRECTION_MODE_TRANSFORM_MATRIX` + exact user RGBG gains + real hardware 3×3 CCM — **never reverting to `AWB_AUTO`**.
- **Real Sensor 3×3 CCM Capture**: `RealCamera2Backend.extractCaptureSnapshot()` now reads `CaptureResult.COLOR_CORRECTION_TRANSFORM` (9 rationals) into `CaptureResultSnapshot.colorCorrectionTransform3x3`; `Camera2Controller` caches the latest real hardware CCM per session (`[1.359, -0.648, 0.289, -0.055, 0.797, 0.258, 0.070, -0.859, 1.789]` on Xiaomi 15 Pro) instead of submitting a flat identity matrix.
- Retained explicit uncalibrated approximation markers (`wbIsApproximateKelvin = true`) for Kelvin control.

### 1.3 Unified Coordinate Mapping (Zero Double Zoom-Crop)
- Added [`CameraCoordinateMapper.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/control/CameraCoordinateMapper.kt):
  - `viewfinderTouchToBufferNormalized(...)`: inverts exact `TextureView` center-crop aspect ratio scaling across portrait/landscape display rotations (`0/90/180/270`) so tapping screen edges aligns accurately with the visible camera buffer.
  - `imageNormalizedPointToMeteringRect(...)` & `imageNormalizedBoxToMeteringRect(...)`: maps both user taps and future Cloud Multimodal AI normalized subject bounding boxes (`AiPhotographyPolicy.focusSubjectBox`) across front-camera mirroring, sensor orientation, and zoom mode.
  - **Eliminates double zoom-crop**: under API 30+ `CONTROL_ZOOM_RATIO`, `activeArraySize` already represents the post-zoom Field of View per Android Camera2 spec — metering rectangles map across `activeArraySize` without dividing by `zoomRatio` a second time. Under legacy `SCALER_CROP_REGION` fallback (API 26–29), both zoom crop and metering regions share the exact `computeScalerCropRegion()` rect.

### 1.4 Logical Rear Lens Switching (`SENSOR_INFO_PHYSICAL_SIZE` 35mm-Equivalent Magnification)
- Reads standard public `CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE` across logical and nested physical lenses (`FloatSizeInfo`).
- Computes true 35mm-equivalent magnification `(f_phys / diag_phys) / (f_main / diag_main)` (zero hardcoded device IDs), accurately discovering Xiaomi 15 Pro's **`0.6x` (Ultra-Wide `phys 3`) / `1x` (Main `phys 2`) / `5x` (Telephoto `phys 4`)** instead of raw focal ratio `2.9x`.
- Re-validates all 4 parameter bounds dynamically on physical lens changes and distinguishes `OPTICAL_PHYSICAL_CONFIRMED` vs. `DIGITAL_ZOOM_ONLY` vs. `UNVERIFIED` strictly from `CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID`.

### 1.5 Request Versioning, Capture Snapshot Isolation, Failure Honesty & Concurrency Fixes
- **Monotonic `requestVersion`**: Every repeating request carries `PreviewRequestTag(sessionGeneration, requestVersion)` echoed in `CaptureResultSnapshot.requestVersion`; newly submitted parameters stay `PENDING / UNVERIFIED` until a matching frame (`>= requestVersion`) arrives — never validated against stale `CaptureResult`.
- **Immutable `CaptureExecutionSnapshot`**: `capturePhoto()` freezes capture-time `(sessionGeneration, requestVersion, cameraId, controlState, resolvedParams, orientation)` and verifies still `TotalCaptureResult` strictly against capture-time params (ignoring later slider mutations) while dropping stale callbacks if `sessionGeneration` changed.
- **Honest Request Failure State**: `CameraSessionCallbacks.onRequestUpdateFailed(...)` transitions `ControlVerificationSnapshot.submissionState` to `FAILED` (`UNVERIFIED` + visible error warning strip) so failed HAL requests never show as applied.
- **Cold-Start Double-Open Race Fix (Caught on Real Xiaomi 15 Pro)**: Guarded `scanCapabilities` with `scanInFlight`, serialized `openSelectedCameraIfReady()` under `openLock` (skipping redundant re-opens of the same `(cameraId, surface)`), and changed `RealCamera2Backend.latestGeneration` to monotonic `updateAndGet { maxOf(cur, gen) }` so preempted threads can never roll back `sessionGeneration`.
- **AI Policy Precedence Edge Cases**: `applyAiPolicy()` immediately recomputes target lens bounds when AI switches lenses so user-`LOCKED` parameters clamp to hardware limits while remaining strictly `LOCKED` (never unlocked or overwritten by AI).

### 1.6 Targeted Performance Optimizations
- Eliminated duplicate `CameraCharacteristics` IPC calls on startup via single-pass `CameraCapabilityEvaluator.scanDeviceWithRaw()`.
- Coalesced rapid 60Hz slider drags in `RealCamera2Backend.updateRepeatingRequest()` (`pendingRepeatingUpdate` + `repeatingDrainScheduled` `AtomicBoolean`) and skipped redundant HAL calls in `Camera2Controller` when effective `ResolvedCameraRequestParams` is unchanged.
- Zero unnecessary `CameraCaptureSession` rebuilds across `AUTO ↔ PRO`, `0.6x / 1x / 5x` rear lens switching, and exposure priority toggling; strictly non-blocking `closeSessionAsync()` / `shutdown()`.

---

## 2. Automated Test & Static Audit Results

| Verification Layer | Command / Scope | Result |
|---|---|---|
| **Official Build (`v0.2.1 / code 3`)** | `./scripts/build.sh` | **PASS** — built [`camera-debug.apk`](../android/apps/camera/build/outputs/apk/debug/camera-debug.apk) (`versionCode=3`, `versionName=0.2.1`) alongside all PAOS APKs & Desktop CLI |
| **Static Manifest Permission Audit** | `aapt2 dump permissions camera-debug.apk` | **PASS** — ONLY `android.permission.CAMERA` & `WRITE_EXTERNAL_STORAGE (maxSdkVersion=28)`; zero `INTERNET`, `RECORD_AUDIO`, `READ_MEDIA_*`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility |
| **AI Camera JVM Unit Tests** | `./scripts/test.sh --jvm-only` | **PASS** — **`31 / 31 PASS`** (`11` in `CameraCapabilityScannerTest` + `20` in `CameraControlEngineTest`, adding `c12`–`c20` for 35mm-equiv zoom, native AE priority, local luma solver, manual/auto WB lock + hardware CCM, unified coordinate mapping, request versioning/failure honesty, and AI policy lens-switch lock precedence) |
| **Full PAOS 17-Module JVM Regression** | `./scripts/test.sh --jvm-only` | **PASS** — **`308 / 308`** executed JVM tests PASS (`0` failures, `0` errors, `20` live cloud benchmark tests cleanly skipped; zero regression across Phone Agent, Notes, Todo, Calendar, Desktop Gateway/CLI) |
| **Dedicated PAOS Emulator Instrumented Tests** | `CameraAppInstrumentedTest` on `emulator-5560` | **PASS** — **`12 / 12 PASS`** (`Time: 8.652s`, `OK (12 tests)`, adding `i10` closed-loop luma feedback, `i11` request versioning & failure honesty, `i12` capture snapshot & stale-session isolation); `RealDeviceCamera2HardwareVerificationTest` cleanly skipped via `Assume` (`0.033s`); emulator stopped cleanly |

---

## 3. Xiaomi 15 Pro Real-Device Verification Results (`<REDACTED_SERIAL>`)

Executed strictly non-destructively on **Xiaomi 15 Pro (`2410DPN6CC`, Android 17 / SDK 37, HyperOS `OS4.0.5.0.XOBCNXM`)** via `RealDeviceCamera2HardwareVerificationTest` (`OK (1 test)` in `50s`, in-memory `PhotoSaver` leaving user gallery untouched, temporary `.test` package uninstalled afterward, and production `MainActivity` cold-launched in `506ms`, `PID=29059`, zero `AndroidRuntime:E` / `FATAL` logs). Full per-parameter `Requested -> Submitted -> Actual CaptureResult` measurements are recorded in [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md#4-phase-021-v021-xiaomi-15-pro-real-device-runtime-verification-pass--hardware-controls-verified):

- **AE Priority Detection**: `aePriorityModes=[OFF]`, `nativeShutterPrio=false`, `nativeIsoPrio=false` → cleanly activates local YUV luma closed-loop solver (`176×144` YUV_420_888).
- **Full Manual Shutter & ISO**: `4ms/200`, `20ms/800`, `500ms/100` → exact nanosecond/ISO match (`S:APPLIED, I:APPLIED, subState=CONFIRMED`).
- **Closed-Loop Shutter-Priority & ISO-Priority**:
  - Locked `1/250s` + ISO Auto: live `luma01=0.0138` drove ISO to ceiling `3188` while locked shutter remained strictly `4,000,000ns` (`S:APPLIED, I:CLAMPED`).
  - Locked `ISO 200` + Shutter Auto: live `luma01=0.0399` dynamically adapted shutter from `478.2ms` up to `1,000,000,000ns (1.0s)` in real time while locked ISO remained strictly `200` (`S:APPLIED, I:APPLIED`).
- **EV Compensation**: `+6 / -6 / 0` → actual `+6 (60ms)`, `-6 (30ms)`, `0 (40ms)` (`APPLIED`).
- **Focus & Viewfinder Tap Mapping**: `0.0D -> 0.077D`, `4.0D -> 4.0D` (`APPLIED`, `APPROXIMATE`); viewfinder `(540, 1200)` on `1080×2400` → exact sensor center `SensorMeteringRect(1761, 1321, 2335, 1751)` → `afMode=AUTO, afState=ACTIVE_SCAN`.
- **White Balance & Real Hardware CCM**:
  - Captured real Xiaomi 15 Pro CCM `[1.359, -0.648, 0.289, -0.055, 0.797, 0.258, 0.070, -0.859, 1.789]`.
  - `DAYLIGHT` (`APPLIED`), `AUTO_AWB` lock (`awbLock=true`, `APPLIED`), Manual `3200K` (`usedRealHardwareCcm=true`, `actualGains=[1.280, 1.0, 1.0, 2.150]`, `APPLIED`), and **`MANUAL_CC` Lock** (`actualAwbMode=OFF`, gains stayed locked at `[1.280, 1.0, 1.0, 2.150]`, `APPLIED`).
- **Logical Multi-Camera (`0.6x / 1x / 5x`)**: `0.6x` confirmed `activePhys=3 (OPTICAL_PHYSICAL_CONFIRMED)`; in stationary dim/close desk environment `5x` fell back to `activePhys=2` and verifier honestly reported `DIGITAL_ZOOM_ONLY`.
- **AI Policy Real-Hardware Precedence**: User-locked Shutter (`4ms`) + Manual WB (`3500K`) strictly skipped (`skipped=[shutter, whiteBalance]`), real hardware verified `actualS=4,000,000ns`, `actualAwb=OFF`, `wbLockSource=MANUAL_CC`, while unlocked ISO moved cleanly to `400` (`applied=[iso=400]`).
- **Continuous Capture, Background/Foreground Recovery & Front/Rear Switching**: 3 consecutive `4096×3072` JPEGs in `~0.6s` (all `MATCHED_EXACT`, strictly monotonic timestamps), `ON_STOP -> ON_START` recovered cleanly to `PREVIEWING`, Front `ID 1` fixed-focus verified + `3264×2448` `MATCHED_EXACT` JPEG + clean switch back to Rear `ID 0`.

---

## 4. Residual Limitations & Phase 0.3 Entry Readiness

### Known Residual Limitations (Honest Scope)
1. **HyperOS Low-Light / Close-Range Periscope Fallback**: Under dim/close-range conditions (such as resting on a desk during automated USB runs), Xiaomi 15 Pro's logical multi-camera HAL keeps Main (`phys 2`) at `5x` instead of switching to the darker/longer-min-focus Periscope (`phys 4`). PAOS honestly reports `DIGITAL_ZOOM_ONLY` without faking optical confirmation; outdoor/daylight distant `5x` optical switch remains for user visual inspection.
2. **Interactive Visual & Gallery Inspection**: Live screen rotation ergonomics, subjective exposure/color rendering, and saving a user photo to `Pictures/PAOS AI Camera` remain for the user's brief visual confirmation on the already-launched `v0.2.1` app.
3. **Uncalibrated Approximate Kelvin & Focus Diopters**: Manual Kelvin (`2500K–8500K`) remains an explicitly labeled uncalibrated approximation, and Xiaomi 15 Pro reports `LENS_INFO_FOCUS_DISTANCE_CALIBRATION = APPROXIMATE` (never claimed as exact metric distance).

### Readiness to Enter Phase 0.3
- **Engineering & Hardware-Control Gate**: **MET** — all Phase 0.2.1 parameter control, real-time closed-loop exposure feedback, WB lock & real hardware CCM, unified coordinate mapping (ready for Cloud Multimodal AI subject boxes), request versioning / snapshot isolation, performance coalescing, `308/308` JVM tests, `12/12` emulator tests, and Xiaomi 15 Pro real-hardware Camera2 verification have passed cleanly.
- **Recommended Next Step**: After your brief visual sanity check on the Xiaomi 15 Pro screen, the foundation is ready for **Phase 0.3** (which has NOT been started in this phase).
