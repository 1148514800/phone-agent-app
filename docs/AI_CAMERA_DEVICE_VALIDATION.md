# PAOS AI Camera 0.1 — Device Capability Validation Guide

- **App Package**: `com.paos.camera` (`PAOS AI Camera`, `v0.1.0`, `versionCode = 1`)
- **Target Flagship Validation Device**: **Xiaomi 15 Pro (HyperOS 4.0.5.0)**
- **Xiaomi 15 Pro Real-Device Hardware Validation Status**: **`PENDING`** *(Awaiting user manual installation, on-device scan, live preview/capture verification, and exported JSON capability report. Zero hardware results have been fabricated.)*

---

## 1. JSON Capability Report Schema (`schemaVersion = "1.0"`)

`PAOS AI Camera` generates a pure local JSON report (`CameraDeviceReport`) using strictly public Android Camera2 APIs (`CameraManager`, `CameraCharacteristics`, `CameraMetadata`, `StreamConfigurationMap`). **No IMEI, hardware serial number, Android ID, GPS location, or captured images are ever included or uploaded.**

| Top-Level Field | Type | Description |
|---|---|---|
| `schemaVersion` | `String` | Report schema version (`"1.0"`). |
| `appVersion` | `String` | PAOS AI Camera version (`"0.1.0"`). |
| `generatedAtIso` | `String` | UTC ISO-8601 timestamp when the scan ran. |
| `device` | `DeviceBuildInfo` | Non-PII `android.os.Build` properties (`manufacturer`, `brand`, `model`, `device`, `product`, `androidRelease`, `sdkInt`, `buildDisplay`, `buildIncremental`). |
| `accessibleCameraCount` | `Int` | Number of top-level Camera IDs returned by `CameraManager.cameraIdList`. |
| `defaultCameraId` | `String?` | Capability-selected default rear camera ID (never hardcoded to `"0"`). |
| `cameras` | `List<CameraUnitReport>` | Per-Camera-ID capability entries (one per accessible top-level ID; broken IDs carry `queryError` without aborting others). |
| `scanErrors` | `List<String>` | Top-level `CameraManager` enumeration errors, if any. |

### Per-Camera Fields (`CameraUnitReport`)

| Section | Fields | Interpretation Rules |
|---|---|---|
| **A. Basic** | `cameraId`, `isDirectlyOpenable`, `lensFacing`, `hardwareLevel`, `sensorOrientation`, `flashAvailable`, `isLogicalMultiCamera`, `physicalCameraIds`, `physicalCameras`, `pixelArraySize`, `activeArraySize` | Logical multi-cameras list their attached physical sub-camera IDs under `physicalCameraIds` / `physicalCameras`, strictly separated from top-level directly openable IDs. |
| **B. Exposure & ISO (`exposure`)** | `hasManualSensorCapability`, `exposureTimeRangeNs`, `isoSensitivityRange`, `maxFrameDurationNs`, `hasSensorExposureTimeRequestKey`, `hasSensorSensitivityRequestKey`, `aeAvailableModes`, `aeCompensationRange`, `aeCompensationStep`, `supportsAutoExposure`, `supportsManualShutter`, `supportsManualIso`, `notes` | `supportsManualShutter = true` **only** when `MANUAL_SENSOR` + `CONTROL_AE_MODE_OFF` + `SENSOR_EXPOSURE_TIME` request key + valid `SENSOR_INFO_EXPOSURE_TIME_RANGE` are ALL present. Same strict check for `supportsManualIso`. |
| **C. Focus (`focus`)** | `afAvailableModes`, `minimumFocusDistanceDiopters`, `hyperfocalDistanceDiopters`, `hasLensFocusDistanceRequestKey`, `hasLensFocusDistanceResultKey`, `supportsAutoFocus`, `supportsContinuousAutoFocus`, `supportsVariableFocusDistance`, `supportsManualFocus`, `notes` | `supportsManualFocus = true` **only** when `CONTROL_AF_MODE_OFF` + `LENS_FOCUS_DISTANCE` request key + `minimumFocusDistanceDiopters > 0` (fixed-focus lenses report `0` -> strictly `false`). |
| **D. White Balance (`whiteBalance`)** | `hasManualPostProcessingCapability`, `awbAvailableModes`, `hasColorCorrectionModeRequestKey`, `hasColorCorrectionGainsRequestKey`, `hasColorCorrectionTransformRequestKey`, `supportsAutoWhiteBalance`, `supportsAwbOff`, `supportsManualColorCorrection`, `supportsManualWhiteBalanceParameters`, `notes` | `supportsManualWhiteBalanceParameters = true` **only** when `MANUAL_POST_PROCESSING` + `CONTROL_AWB_MODE_OFF` + `COLOR_CORRECTION_MODE` + `COLOR_CORRECTION_GAINS` + `COLOR_CORRECTION_TRANSFORM` are ALL present. `AWB_OFF` alone is never treated as full manual WB support. |
| **E. Lens Optics (`lens`)** | `focalLengthsMm`, `apertures`, `filterDensities`, `opticalStabilizationModes`, `minimumFocusDistanceDiopters`, `inferredRole` | `inferredRole` (`LOGICAL_REAR`, `MAIN`, `ULTRA_WIDE`, `TELEPHOTO`, `FRONT`, `EXTERNAL`, `UNKNOWN`) is inferred transparently from `lensFacing`, logical flag, and relative focal lengths — never hardcoded IDs. |
| **F. Image Outputs (`outputs`)** | `jpegSizes`, `yuv420888Sizes`, `highResolutionJpegSizes`, `previewSizes`, `maxNumOutputRaw`, `maxNumOutputProc`, `maxNumOutputProcStalling`, `recommendedPreviewSize`, `recommendedStandardJpegSize`, `previewAndJpegCompatible`, `notes` | Selects high-resolution **standard** 4:3 JPEG by default; records `highResolutionJpegSizes` separately without defaulting to slow stalling high-res modes. |
| **G. Keys (`keys`)** | `requestKeyCount`, `resultKeyCount`, `characteristicsKeyCount`, `keyPresence` | Exact counts and boolean presence map for critical request and result keys. |

---

## 2. Xiaomi 15 Pro Real-Device Verification Steps (User Executed)

> [!IMPORTANT]
> Per device-safety rules, automated scripts never install onto, clear, or uninstall apps on your personal Xiaomi 15 Pro. Please install the built APK manually using the non-destructive command below.

### Step 1 — Install `camera-debug.apk` on Xiaomi 15 Pro
```bash
source scripts/env.sh
adb devices -l
# Replace <XIAOMI_SERIAL> with your Xiaomi 15 Pro serial (e.g., 6381e623):
adb -s <XIAOMI_SERIAL> install -r android/apps/camera/build/outputs/apk/debug/camera-debug.apk
```

### Step 2 — Permission, Preview & Rotation Check
1. Open **PAOS AI 相机 / PAOS AI Camera** on Xiaomi 15 Pro.
2. Approve the Android `CAMERA` runtime permission dialog.
3. Verify:
   - Live viewfinder starts smoothly using the auto-selected rear camera with undistorted aspect ratio.
   - Rotating the phone (portrait ↔ landscape) preserves aspect ratio without crash or freeze.
   - Switching available lenses via the bottom lens chips and tapping the Front/Rear flip button cleanly closes the previous camera and opens the next lens.
   - Pressing Home (backgrounding) and returning to the app cleanly releases and restores the camera without error.

### Step 3 — JPEG Capture & System Gallery Check
1. Tap the shutter button on rear camera (and optionally front / ultra-wide / telephoto lenses).
2. Verify:
   - Toast confirms `Saved to Pictures/PAOS AI Camera (PAOS_*.jpg)`.
   - Tapping the bottom-left thumbnail opens the Capture Metadata dialog displaying real observed `CaptureResult` telemetry (shutter, ISO, focus distance, AE/AF/AWB states, color gains).
   - Opening the Xiaomi Gallery / Files app confirms the JPEG exists in `Pictures/PAOS AI Camera/` with correct orientation (`JPEG_ORIENTATION`) and full standard resolution.

### Step 4 — Export Real Xiaomi 15 Pro Capability JSON Report
1. Tap the top-right **Info (i) / 相机能力诊断** button to open **Camera Diagnostics**.
2. Inspect all detected top-level Camera IDs, logical multi-camera physical sub-camera mappings, manual shutter/ISO/focus/WB badges, ranges, and JPEG/YUV/High-Res output sizes.
3. Tap **Copy JSON / 复制 JSON** or **Export / Share JSON / 导出 / 分享 JSON** to export the report file (`paos-camera-capabilities-*.json`).
4. Verify language switching (**Follow System / 简体中文 / English**) via the globe icon works immediately without crashing.

### Step 5 — Record Real Results Before Phase 0.2
Provide the exported JSON capability report back to the team so Phase 0.2 manual control design (`AE_OFF` / shutter / ISO / focus distance / WB gains) is tailored strictly to the real verified capabilities of each Xiaomi 15 Pro lens.

---

## 3. Xiaomi 15 Pro Validation Result Record

| Validation Item | Status | Notes |
|---|---|---|
| APK install on Xiaomi 15 Pro (HyperOS 4.0.5.0) | **`PENDING`** | Awaiting user manual install |
| Camera2 live preview & rotation | **`PENDING`** | Awaiting user test |
| Lens switching & front/rear flip | **`PENDING`** | Awaiting user test |
| JPEG capture & `Pictures/PAOS AI Camera` gallery save | **`PENDING`** | Awaiting user test |
| Observed `CaptureResult` telemetry check | **`PENDING`** | Awaiting user test |
| Exported Xiaomi 15 Pro JSON Capability Report | **`PENDING`** | Awaiting user export |
| Per-lens Manual Exposure / ISO / Focus / WB hardware verification | **`PENDING`** | Must NOT be assumed until JSON report is inspected |
