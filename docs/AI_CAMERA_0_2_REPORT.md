# PAOS AI Camera 0.2 (`v0.2.0`, `versionCode = 2`) — Camera Parameter Control & Pro Mode Report

- **Date**: 2026-12-16
- **Baseline Commit**: `702346785d34f2e005dd0abe5a800e72a8e30be7` (`PAOS AI Camera 0.1` + real Xiaomi 15 Pro probe)
- **Target Version**: `com.paos.camera` `v0.2.0` (`versionCode = 2`, module `android/apps/camera`)
- **Target Device**: Xiaomi 15 Pro (`2410DPN6CC` / HyperOS `OS4.0.5.0.XOBCNXM`, Android 17 / SDK 37)
- **Three-Layer Verification Status (Explicitly Separated)**:
  1. **Hardware Declared Capabilities (Xiaomi 15 Pro `0.1.0` + `0.2.0` `SENSOR_INFO_PHYSICAL_SIZE` Probe)**: **VERIFIED** (`ID 0` logical rear [`phys 2/3/4` -> `1x / 0.6x / 5x`] `LEVEL_3`, `ID 1` front `LEVEL_3` fixed-focus).
  2. **Static Build, Permission Audit, JVM & Dedicated Emulator Tests (Fake Camera Provider + Real MediaStore)**: **100% PASS** (`23/23` Camera JVM, `300/300` 17-module PAOS JVM, `9/9` emulator instrumented tests, `aapt2` zero forbidden permissions).
  3. **Xiaomi 15 Pro Real-Device Runtime Execution (`v0.2.0`, `<REDACTED_SERIAL>`)**: **HARDWARE CONTROLS PASS** (`RealDeviceCamera2HardwareVerificationTest` `OK (1 test)` in `47.977s`: Shutter/ISO exact match, Shutter-Priority & ISO-Priority linkage, EV `±6`, Manual Focus & Tap-AF, WB Presets / Lock / Approx Kelvin, Logical `0.6x` optical switch & honest `DIGITAL_ZOOM_ONLY` fallback detection in low-light/close range, Rear `4096×3072` & Front `3264×2448` `TEMPLATE_STILL_CAPTURE` `MATCHED_EXACT`, cold start `447ms` zero crashes). Remaining user visual items (daylight distant `5x` periscope optical switch, viewfinder rotation & gallery orientation check) stay explicitly tracked as `PENDING USER VISUAL CONFIRMATION` in [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md).

---

## 1. Unified Camera Control Architecture

Phase 0.2 introduces a pure-JVM unified parameter control & verification layer (`com.paos.camera.control/`) so UI, preview repeating requests, and final JPEG captures share **one single source of truth** (`CameraControlState` -> `CameraControlEngine.resolveRequestParams()` -> `ResolvedCameraRequestParams`):

- [`CameraControlModels.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/control/CameraControlModels.kt): `ShootingMode` (`AUTO` / `PRO`), `ParamControlMode` (`AUTO` / `MANUAL` / `LOCKED`), `ExposureControlState`, `FocusControlState`, `WhiteBalanceControlState`, `LogicalLensTarget`, `ActiveLensBounds`, `ResolvedCameraRequestParams`, `ControlVerificationSnapshot`, and reserved `AiPhotographyPolicy` / `AiPolicyApplicationResult`.
- [`CameraControlEngine.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/control/CameraControlEngine.kt):
  - **Exposure & ISO (`resolveRequestParams`)**:
    - Smooth Auto→Manual seeding from real observed `CaptureResultSnapshot`.
    - Full Manual (`AE_OFF` + clamped `SENSOR_EXPOSURE_TIME`, `SENSOR_SENSITIVITY`, compatible `SENSOR_FRAME_DURATION`, `longExposurePreviewWarning` > 100ms, `digitalGainWarning` above `SENSOR_MAX_ANALOG_SENSITIVITY`, optional `CONTROL_POST_RAW_SENSITIVITY_BOOST`).
    - **Shutter-Priority & ISO-Priority Linkage**: When user locks Shutter (`LOCKED`/`MANUAL`) with ISO `AUTO` (or locks ISO with Shutter `AUTO`), uses `AE_OFF` + deterministic EV-preserving local solver anchored to the last converged Auto AE baseline (`baselineShutter * baselineIso * 2^(evBias)`) — **never letting regular `AE_ON` overwrite the user's locked value**.
    - EV compensation works in Auto AE (`CONTROL_AE_EXPOSURE_COMPENSATION`) and shifts priority-linked exposure targets cleanly; explicitly inactive when both shutter and ISO are fixed in Full Manual.
  - **Focus (`resolveRequestParams`, `mapPreviewTapToMeteringRect`)**:
    - Continuous AF (`CONTINUOUS_PICTURE`), Tap-to-Focus (normalized preview `(x,y)` -> display rotation -> sensor orientation -> front mirror -> active zoom crop -> clamped sensor `MeteringRectangle` + single-shot `CONTROL_AF_TRIGGER_START`), Manual Focus (`AF_OFF` + `LENS_FOCUS_DISTANCE`), Focus Lock, and one-tap Auto restore.
    - Fixed-focus lenses (`minimumFocusDistanceDiopters == 0f`, such as Xiaomi 15 Pro Front `ID 1`) disable Manual Focus and Tap-to-Focus (`UNSUPPORTED`).
    - Surfaces `LENS_INFO_FOCUS_DISTANCE_CALIBRATION` (`UNCALIBRATED` / `APPROXIMATE` / `CALIBRATED`) honestly without pretending uncalibrated diopters are exact physical meters.
  - **White Balance**:
    - Auto AWB, device-supported AWB presets (`DAYLIGHT`, `CLOUDY_DAYLIGHT`, `SHADE`, `INCANDESCENT`, etc.), AWB Lock (preferring hardware `CONTROL_AWB_LOCK` to avoid color jumps), and Manual Color Correction (`AWB_OFF` + `COLOR_CORRECTION_MODE_TRANSFORM_MATRIX` + `COLOR_CORRECTION_GAINS` + identity `COLOR_CORRECTION_TRANSFORM`).
    - Manual approximate Kelvin slider (`2500K–8500K`) is **explicitly labeled approximate & uncalibrated** (`wbIsApproximateKelvin = true`) and never claimed as calibrated photometric Kelvin.
  - **Logical Multi-Camera Rear Lens Switching**:
    - `discoverLogicalLensTargets()` dynamically discovers rear lenses (`ULTRA_WIDE`, `MAIN`, `TELEPHOTO`) from `physicalCameras` focal lengths, `SENSOR_INFO_PHYSICAL_SIZE` (35mm-equivalent crop-factor magnification — accurately discovering `0.6x / 1x / 5x` on Xiaomi 15 Pro without hardcoding), and `CONTROL_ZOOM_RATIO_RANGE` (**zero hardcoded IDs**; never opens unexposed physical IDs directly).
    - Switches lenses via public `CONTROL_ZOOM_RATIO` (API 30+; `SCALER_CROP_REGION` fallback on API 26–29) and verifies `CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID` to distinguish **`OPTICAL_PHYSICAL_CONFIRMED`** vs. **`DIGITAL_ZOOM_ONLY`** vs. **`UNVERIFIED`**.
    - Dynamically tightens `ActiveLensBounds` and re-clamps `CameraControlState` whenever the active camera or physical lens changes (e.g., Telephoto ISO max `1119` vs. Main `3188`, Front fixed-focus & ISO max `800`).
  - **Closed-Loop Verification (`verifyAgainstCaptureResult`)**:
    - Compares `target -> submitted -> actual (CaptureResult)` with realistic hardware quantization tolerances across `APPLIED`, `CLAMPED`, `UNVERIFIED`, `IGNORED_OR_MISMATCH`, `UNSUPPORTED`, and `AUTO_MANAGED`.
  - **Reserved Cloud AI Interface (`AiPhotographyPolicy`, `applyAiPolicy`)**:
    - Structured contract for future cloud multimodal models (exposure preference, shutter, ISO, EV bias, focus target, WB strategy, lens role/zoom).
    - **Hard invariant**: User-`LOCKED` parameters strictly override and block AI modifications (`lockedOverridesSkipped`). Zero cloud/local AI models or image upload added in Phase 0.2.

---

## 2. Phase 0.1 Residual Fixes Closed in Phase 0.2

1. **Exact JPEG ↔ CaptureResult Correlation ([`StillCaptureCorrelator.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/capture/StillCaptureCorrelator.kt))**: Matches captures strictly by `(sessionGeneration, captureId, sensorTimestampNs)` using `CaptureRequest.Builder.setTag(...)`, `onCaptureStarted(timestamp)`, `Image.timestamp`, and `CaptureResult.SENSOR_TIMESTAMP`. Late/timed-out JPEGs from older captures or old generations are strictly discarded and never attach to newer capture tasks.
2. **Zero Preview-Metadata Substitution**: Removed `output.captureMetadata ?: _uiState.value.latestTelemetry`. Missing still capture metadata explicitly stays `null` with `CaptureMetadataStatus.UNAVAILABLE_TIMEOUT` / `UNAVAILABLE_UNREPORTED` and is displayed honestly in UI.
3. **Fully Asynchronous Camera Close/Switch**: Removed `CountDownLatch.await(1500L)` from `RealCamera2Backend.closeSessionAsync()`. All open/update/capture/close/shutdown operations serialize FIFO on `PaosCamera2Thread` with zero Main-thread blocking.
4. **Session-Generation Callback Isolation**: Every `CameraSessionCallbacks` method carries `sessionGeneration`; `Camera2Controller` drops any stale callback whose generation does not match `activeSessionGeneration`.
5. **Lifecycle & Capture Race Protection**: Camera switches blocked cleanly while a still capture is in flight; `ON_STOP` advances generation so late `onOpened` closes stale `CameraDevice` immediately; capture timeout scales safely for long exposures.

---

## 3. UI & Bilingual Support

- Added [`ProControlPanel.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/ui/ProControlPanel.kt) and upgraded [`CameraScreen.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/ui/CameraScreen.kt) & [`MainActivity.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/ui/MainActivity.kt):
  - Clean `AUTO` / `PRO` toggle pills in top HUD + live observed hardware readout (`shutter • ISO • focus • optical/digital lens badge`).
  - Tap-to-focus gesture & reticle overlay on viewfinder (respects fixed-focus disabled state and `LOCKED` focus).
  - Compact Pro parameter tabs (`Shutter`, `ISO`, `Focus`, `WB`, `EV`) + per-parameter `Auto` & `Lock` chips + one-tap `All Auto` reset + real target-vs-actual verification readout.
  - Rear logical optical lens chips discovered dynamically from characteristics.
  - Full `zh-CN` & `en` strings verified with 1:1 key parity (`t11`). No AI chat screen, no bloated settings menus.

---

## 4. Automated Test & Audit Results

| Verification Layer | Command / Target | Result |
|---|---|---|
| **Official Build (`v0.2.0 / code 2`)** | `./scripts/build.sh` | **PASS** — built [`android/apps/camera/build/outputs/apk/debug/camera-debug.apk`](../android/apps/camera/build/outputs/apk/debug/camera-debug.apk) alongside Phone Agent `v0.5.0`, Notes, Todo, Calendar, Desktop CLI |
| **Static Manifest Permission Audit** | `aapt2 dump permissions camera-debug.apk` | **PASS** — ONLY `android.permission.CAMERA` & `WRITE_EXTERNAL_STORAGE (maxSdkVersion=28)`; zero `INTERNET`, `RECORD_AUDIO`, `READ_MEDIA_*`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility |
| **AI Camera JVM Unit Tests** | `./scripts/test.sh --jvm-only` | **PASS** — **`23 / 23 PASS`** (`11` in `CameraCapabilityScannerTest` + `12` in `CameraControlEngineTest`) |
| **Full PAOS 17-Module JVM Regression** | `./scripts/test.sh --jvm-only` | **PASS** — **`300 / 300`** executed JVM tests PASS (`0` failures, `0` errors, `20` live cloud benchmark tests cleanly skipped; zero regression in Phone Agent / Notes / Todo / Calendar) |
| **Dedicated PAOS Emulator Instrumented Tests** | `CameraAppInstrumentedTest` on `emulator-5560` (Fake Camera Provider + Real MediaStore) | **PASS** — **`9 / 9 PASS`** (`OK (9 tests)`; `RealDeviceCamera2HardwareVerificationTest` cleanly skipped via `Assume` on emulator) |
| **Xiaomi 15 Pro Real-Device Runtime (`v0.2.0`)** | Physical Xiaomi 15 Pro (`<REDACTED_SERIAL>` / `2410DPN6CC` / `OS4.0.5.0.XOBCNXM`, Android 17 / SDK 37) | **PASS (Hardware Controls Verified)** — `RealDeviceCamera2HardwareVerificationTest` `OK (1 test)` (`47.977s`, zero gallery writes): Shutter/ISO exact `APPLIED`, Shutter/ISO Priority linkage, EV `±6`, Manual Focus & Tap-AF, WB Presets/Lock/Approx Kelvin, `0.6x` optical switch & honest `DIGITAL_ZOOM_ONLY` fallback detection, Rear `4096×3072` & Front `3264×2448` `MATCHED_EXACT` JPEG capture, cold launch `447ms` zero crashes. User interactive visual checks remain tracked in [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md). |
