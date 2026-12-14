# PAOS AI Camera 0.1 (`v0.1.0`, `versionCode = 1`) — Delivery & Verification Report

- **Date**: 2026-12-14
- **Baseline Commit**: `f624943144c2c15ee60b72208d761d59ae86c0c9` (`PAOS Phone Agent v0.5.0`)
- **Module**: `android/apps/camera` (`:android:apps:camera`)
- **Identity**: `applicationId = com.paos.camera`, `namespace = com.paos.camera`, `versionName = 0.1.0`, `versionCode = 1`
- **Target Flagship Device**: Xiaomi 15 Pro (HyperOS 4.0.5.0)
- **Overall Gate Status**:
  - **Static Code & Build Verification**: **PASS**
  - **JVM Unit Tests (Camera + Full PAOS Regression)**: **PASS** (`11/11` Camera JVM; `288/288` total PAOS JVM)
  - **Emulator Instrumented Tests (Fake Camera Provider + Real MediaStore)**: **PASS** (`6/6` on `emulator-5560`)
  - **Xiaomi 15 Pro Real-Device Hardware Probe**: **CAPABILITY PROBE VERIFIED** (`2410DPN6CC`, `OS4.0.5.0.XOBCNXM`, Android 17 / SDK 37 — real JSON exported & recorded in [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md)); user visual confirmation of preview/capture and Phase 0.2 runtime manual-control verification remain pending.

---

## 1. New APP Architecture

`PAOS AI Camera 0.1` is a strictly standalone offline Android Camera2 application with **zero AI dependencies (no Cloud LLM, no LiteRT-LM), zero network/INTERNET permission, zero AAP Binder service, and zero Xiaomi private/hidden APIs**:

```text
android/apps/camera/
├── build.gradle.kts                     # Standalone APK (com.paos.camera, v0.1.0, code 1, PAOS dev signing, :android:app-locale)
├── src/main/
│   ├── AndroidManifest.xml              # ONLY CAMERA + WRITE_EXTERNAL_STORAGE (maxSdkVersion=28), allowBackup=false, FileProvider
│   ├── res/
│   │   ├── values/strings.xml           # English (default/fallback)
│   │   ├── values-zh-rCN/strings.xml    # Simplified Chinese (1:1 key parity)
│   │   └── xml/{locales_config,file_paths}.xml
│   └── kotlin/com/paos/camera/
│       ├── CameraApplication.kt         # Replaceable controller DI for production Camera2 vs. test FakeCameraBackend
│       ├── model/
│       │   └── CameraCapabilityModels.kt # Serializable CameraDeviceReport, Exposure/Focus/WB/Lens/Output/Physical/CaptureResult models
│       ├── scanner/
│       │   ├── CameraCharacteristicsSource.kt     # Pure-Kotlin RawCameraCharacteristics, CameraCharacteristicsProvider, Camera2Constants
│       │   ├── CameraCapabilityEvaluator.kt       # Pure-JVM capability analysis (A–G), role inference, size/orientation/Auto-3A & JSON
│       │   ├── AndroidCameraCapabilityScanner.kt  # Real Android CameraManager adapter with per-ID error isolation
│       │   └── CameraReportExporter.kt            # Clipboard copy & FileProvider Share Intent (JSON only, zero photos/uploads)
│       ├── capture/
│       │   ├── CameraSessionBackend.kt            # CameraSessionBackend interface + RealCamera2Backend (HandlerThread + ImageReader)
│       │   ├── Camera2Controller.kt               # StateFlow controller (preview/switch/flip/capture/lifecycle/error)
│       │   └── MediaStorePhotoSaver.kt            # Pictures/PAOS AI Camera, API 29+ IS_PENDING + strict failure cleanup
│       └── ui/
│           ├── MainActivity.kt                    # AppCompatActivity + OrientationEventListener + ON_START/ON_STOP resource release
│           ├── CameraPreviewSurface.kt            # Aspect-ratio-preserving TextureView inside Compose AndroidView
│           ├── CameraScreen.kt                    # Viewfinder, lens chips, flip, shutter, thumbnail metadata modal, overlays
│           └── CameraDiagnosticsScreen.kt         # Device info, per-camera & physical sub-camera capability cards, Copy/Share JSON
├── src/test/kotlin/com/paos/camera/
│   └── CameraCapabilityScannerTest.kt             # 11 pure-JVM tests (A–G capabilities, size/orientation/Auto-3A/JSON/i18n parity)
└── src/androidTest/kotlin/com/paos/camera/
    └── CameraAppInstrumentedTest.kt               # 6 deterministic emulator tests (Fake Camera Provider + real MediaStore + i18n)
```

---

## 2. Added Files & Key Code Changes

- **New Module & Registration**: `settings.gradle.kts` (`include(":android:apps:camera")`), `android/apps/camera/build.gradle.kts`, `AndroidManifest.xml`, `locales_config.xml`, `file_paths.xml`, `strings.xml` (`en` + `zh-rCN`).
- **Core Implementation**: 11 Kotlin source files across `model/`, `scanner/`, `capture/`, and `ui/`.
- **Build/Test Integration**: Updated `scripts/build.sh` (adds `camera-debug.apk`), `scripts/test.sh` (adds `:android:apps:camera:testDebugUnitTest` & emulator-only `connectedDebugAndroidTest`), and `scripts/e2e-verify.sh` (adds static `aapt2` permission audit + 6 deterministic emulator tests).
- **Zero Impact on Existing PAOS APPs**: `Phone Agent` remains `v0.5.0` (`versionCode = 22`), `Notes` (`v0.1.4`), `Todo` (`v0.1.3`), and `Calendar` (`v0.1.3`) remain untouched.

---

## 3. Camera2 Capability Detection Implementation

Implemented in [`CameraCapabilityEvaluator.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/scanner/CameraCapabilityEvaluator.kt) and [`AndroidCameraCapabilityScanner.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/scanner/AndroidCameraCapabilityScanner.kt):
- Enumerates all `CameraManager.cameraIdList` dynamically (**zero hardcoded Camera IDs** like `"0"`, `"1"`, `"2"`).
- Isolates per-camera `getCameraCharacteristics` exceptions into `queryError` so one restricted lens never breaks the device scan.
- Separates top-level directly openable logical cameras (`isLogicalMultiCamera`) from their nested `physicalCameraIds` / `physicalCameras` (API 28+).
- Strict fail-closed capability evaluation:
  - **Manual Shutter**: `MANUAL_SENSOR` + `CONTROL_AE_MODE_OFF` + `SENSOR_EXPOSURE_TIME` in `availableCaptureRequestKeys` + valid `SENSOR_INFO_EXPOSURE_TIME_RANGE`.
  - **Manual ISO**: `MANUAL_SENSOR` + `CONTROL_AE_MODE_OFF` + `SENSOR_SENSITIVITY` in `availableCaptureRequestKeys` + valid `SENSOR_INFO_SENSITIVITY_RANGE`.
  - **Manual Focus**: `CONTROL_AF_MODE_OFF` + `LENS_FOCUS_DISTANCE` in `availableCaptureRequestKeys` + `LENS_INFO_MINIMUM_FOCUS_DISTANCE > 0f` (fixed-focus lenses strictly return `false`).
  - **Manual White Balance Parameters**: `MANUAL_POST_PROCESSING` + `CONTROL_AWB_MODE_OFF` + `COLOR_CORRECTION_MODE` + `COLOR_CORRECTION_GAINS` + `COLOR_CORRECTION_TRANSFORM` in `availableCaptureRequestKeys` (`AWB_OFF` alone never claims full manual WB).
- Collects `DeviceBuildInfo` without IMEI, serial number, or Android ID.

---

## 4. Live Preview Implementation

Implemented in [`CameraSessionBackend.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/capture/CameraSessionBackend.kt), [`Camera2Controller.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/capture/Camera2Controller.kt), and [`CameraPreviewSurface.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/ui/CameraPreviewSurface.kt):
- Dedicated `HandlerThread("PaosCamera2Thread")` executes all Camera2 open/session/capture callbacks off the Main thread.
- Monotonic `generation` token guards against stale async `CameraDevice` / `CameraCaptureSession` callbacks.
- `TextureView` hosted via Compose `AndroidView` applies aspect-ratio-correct transform matrices across `0°/90°/180°/270°` rotations.
- Automatic 3A strategy (`CONTROL_MODE_AUTO`, `AE_ON`, `AF_CONTINUOUS_PICTURE`, `AWB_AUTO` with safe fallback; never forces unsupported modes or `AE_OFF`), reading real `TotalCaptureResult` telemetry only.
- Cleanly releases `CameraCaptureSession`, `CameraDevice`, `ImageReader`, and `Surface` on lens switch, front/rear flip, surface destruction, and Activity `ON_STOP`; restores automatically on `ON_START`.

---

## 5. JPEG Capture & MediaStore Save Implementation

Implemented in [`CameraSessionBackend.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/capture/CameraSessionBackend.kt) and [`MediaStorePhotoSaver.kt`](../android/apps/camera/src/main/kotlin/com/paos/camera/capture/MediaStorePhotoSaver.kt):
- Uses `TEMPLATE_STILL_CAPTURE` + `ImageReader` (`ImageFormat.JPEG`, `maxImages = 2`) with single-flight `captureInFlight` guard preventing duplicate shutter submissions.
- Selects high-resolution **standard** 4:3 JPEG by default (records High-Res JPEG sizes without defaulting to slow high-res modes).
- Computes `JPEG_ORIENTATION` from sensor orientation, physical `OrientationEventListener` angle, and lens facing.
- Immediately closes every acquired `Image` in `finally`.
- Saves to `Pictures/PAOS AI Camera` via `MediaStore`: API 29+ uses `IS_PENDING = 1 -> write -> IS_PENDING = 0` (zero storage permission); API 26–28 requests `WRITE_EXTERNAL_STORAGE` on demand; **any failure deletes the incomplete MediaStore URI**.
- Retains real observed `CaptureResultSnapshot` alongside thumbnail preview (no gallery scanning, no temp diagnostic images).

---

## 6. JVM Unit Test Results (Pure-JVM / Synthetic Characteristics)

- **Command**: `./scripts/test.sh --jvm-only`
- **AI Camera Module (`:android:apps:camera:testDebugUnitTest`)**: **`11 / 11 PASS`** (`0` failures, `0` errors, `0` skipped)
  - `t01`–`t11` in [`CameraCapabilityScannerTest.kt`](../android/apps/camera/src/test/kotlin/com/paos/camera/CameraCapabilityScannerTest.kt): logical vs. physical mapping, `MANUAL_SENSOR` / shutter / ISO strict checks, `MANUAL_POST_PROCESSING` & WB checks, fixed-focus rejection, missing characteristics & per-camera error isolation, non-hardcoded default camera & focal-length role inference, preview & standard JPEG size selection, rear/front JPEG orientation math, Auto 3A safety, JSON round-trip & zero-PII check, and `en`/`zh-rCN` `strings.xml` key parity.
- **Full PAOS 17-Module JVM Regression (`ALL_JVM`)**: **`288 / 288` executed tests PASS** (`0` failures, `0` errors, `20` live cloud benchmark tests cleanly skipped). Zero regression in existing Phone Agent, Notes, Todo, or Calendar tests.

---

## 7. Android Instrumented Test Results (Dedicated PAOS Emulator, Fake Camera Provider)

- **Target Device**: Dedicated project emulator **`emulator-5560`** (`paos_api35_arm64_v8a_df5d888d`, verified via `./scripts/emulator.sh verify-serial`). User's USB-connected Xiaomi 15 Pro was **NOT touched**.
- **Suite**: `com.paos.camera.CameraAppInstrumentedTest` — **`6 / 6 PASS`** (`Time: 8.165s`, `OK (6 tests)`):
  1. `i01_cameraPermissionDeniedAndRegrantedFlow` — **PASS**
  2. `i02_noCameraDeviceShowsExplicitErrorCard` — **PASS**
  3. `i03_fakeCameraPreviewLensSwitchFlipCaptureAndLifecycleRelease` — **PASS**
  4. `i04_cameraDiagnosticsUiRendersCapabilitiesCopiesAndExportsJsonReport` — **PASS**
  5. `i05_mediaStorePhotoSaverSetsAndClearsIsPendingAndDeletesOnFailure` — **PASS** *(verifies both mocked failure deletion AND real Android `MediaStore` insert/write/read/cleanup on emulator)*
  6. `i06_mainActivityLaunchesCleanlyAndSupportsChineseEnglishSwitching` — **PASS**
- **Clear Separation**: All 6 tests above used `FakeCameraProvider` / `FakeCameraBackend` for Camera2 hardware calls (plus real Android `MediaStore`, `ClipboardManager`, `FileProvider`, and `AppLocaleManager`). **0 real physical-camera hardware tests were run automatically.**

---

## 8. Build Artifact Location

- **Command**: `./scripts/build.sh`
- **Output APK**: [`android/apps/camera/build/outputs/apk/debug/camera-debug.apk`](../android/apps/camera/build/outputs/apk/debug/camera-debug.apk) (signed with isolated PAOS dev keystore under `PAOS_ENV_ROOT`).

---

## 9. Static Manifest Permission Audit (`aapt2 dump permissions`)

Exact command output on `android/apps/camera/build/outputs/apk/debug/camera-debug.apk`:
```text
package: com.paos.camera
uses-permission: name='android.permission.CAMERA'
uses-permission: name='android.permission.WRITE_EXTERNAL_STORAGE' maxSdkVersion='28'
permission: com.paos.camera.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
uses-permission: name='com.paos.camera.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
```
- **PASS**: Contains ONLY `CAMERA` and `WRITE_EXTERNAL_STORAGE (maxSdkVersion=28)` (plus standard AndroidX internal receiver permission). **Zero** `INTERNET`, `RECORD_AUDIO`, `READ_MEDIA_*`, `ACCESS_*_LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility permissions; `android:allowBackup="false"`.

---

## 10. Real-Device Status (Xiaomi 15 Pro / HyperOS 4.0.5.0)

- **Xiaomi 15 Pro Real-Device Install & Capability Probe**: **COMPLETED & VERIFIED** (`2026-12-14`, `2410DPN6CC` / `haotian`, `OS4.0.5.0.XOBCNXM`, Android 17 / SDK 37).
  - Real JSON report exported from device (`paos-camera-capabilities-2410DPN6CC-20261214-154002.json`, zero PII) confirmed **2 top-level Camera IDs**: Logical Rear **`0`** (`LEVEL_3`, wrapping physical **`2`** Main `6.68mm f/1.44`, **`3`** Ultra-Wide `2.16mm f/2.2`, **`4`** Telephoto `19.4mm f/2.5`) and Front **`1`** (`LEVEL_3`, `2.84mm f/2.0`, fixed-focus).
  - Full capability matrix recorded in [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md).

---

## 11. Still Unverified Hardware Behaviors (For User Check & Phase 0.2)

- **Visual confirmation on Xiaomi 15 Pro**: Awaiting user confirmation on preview smoothness/rotation and captured JPEG orientation in `Pictures/PAOS AI Camera`.
- **Runtime manual-parameter effectiveness (Phase 0.2 scope)**: Although `CameraCharacteristics` declares `MANUAL_SENSOR`, `MANUAL_POST_PROCESSING`, and all request/result keys on Rear `0` (`phys 2/3/4`), whether HyperOS 4.0.5.0 HAL actually honors requested `SENSOR_EXPOSURE_TIME`, `SENSOR_SENSITIVITY`, `LENS_FOCUS_DISTANCE`, and `COLOR_CORRECTION_GAINS` without silently clamping/overriding them can only be verified in Phase 0.2 runtime `CaptureResult` round-trip tests.

---

## 12. Phase 0.2 Recommendations (Grounded in Real Xiaomi 15 Pro Report)

1. **Logical Multi-Camera Zoom & Physical-Lens Switching**: Because Xiaomi 15 Pro exposes rear Main (`2`), Ultra-Wide (`3`), and Telephoto (`4`) exclusively behind **Logical Camera `0`**, Phase 0.2 should implement lens switching via `CONTROL_ZOOM_RATIO` (e.g., `0.6x` / `1x` / `5x`) and/or `OutputConfiguration.setPhysicalCameraId(...)` on Camera `0`, observing `LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID` in `CaptureResult`.
2. **Per-Active-Lens Dynamic Parameter Clamping**: Strictly clamp shutter to `<= 1.0s` (rear) / `<= 0.41s` (front), ISO to active physical lens ceiling (`Main <= 3188`, `Ultra-Wide <= 3200`, **`Telephoto <= 1119`**, `Front <= 800`), focus distance to `[0.0, minFocusDistance]` (disabling manual focus on fixed-focus Front `ID 1`), and verify actual applied values against `TotalCaptureResult`.
3. **Keep Auto 3A Safe Fallback**: Always allow instant return to Auto 3A and verify real `CaptureResult` convergence before enabling AI-driven parameter suggestions in Phase 0.3+.
