# PAOS AI Camera 0.1 — Device Capability Validation Guide

- **App Package**: `com.paos.camera` (`PAOS AI Camera`, `v0.1.0`, `versionCode = 1`)
- **Target Flagship Validation Device**: **Xiaomi 15 Pro (`2410DPN6CC` / `haotian`, HyperOS `OS4.0.5.0.XOBCNXM`, Android 17 / SDK 37)**
- **Xiaomi 15 Pro Real-Device Hardware Probe Status**: **CAPABILITY PROBE VERIFIED** (`paos-camera-capabilities-2410DPN6CC-20261214-154002.json`, captured `2026-12-14T15:40:01Z`); interactive preview/rotation/JPEG gallery checks awaiting user visual confirmation.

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

## 3. Xiaomi 15 Pro Real-Device Probe Results (`2026-12-14`)

Source report: `paos-camera-capabilities-2410DPN6CC-20261214-154002.json` (`schemaVersion = "1.0"`, `appVersion = "0.1.0"`, `generatedAtIso = "2026-12-14T15:40:01.014284Z"`).

### 3.1 Verified Device Build Info
- **Manufacturer / Brand / Model**: `Xiaomi` / `Xiaomi` / `2410DPN6CC` (`device = haotian`, `product = haotian`)
- **OS**: Android `17` (`SDK 37`), `buildDisplay = CP2A.260605.016`, `buildIncremental = OS4.0.5.0.XOBCNXM`
- **Accessible Top-Level Camera IDs**: `2` (`defaultCameraId = "0"`, `scanErrors = []`)

### 3.2 Real Hardware Capability Matrix (Xiaomi 15 Pro)

| Camera / Physical ID | Role & Facing | HW Level | Focal / Aperture | Sensor / Max Std JPEG | Shutter Range | ISO Range | Min Focus (D) | Manual [S / I / F / WB] |
|---|---|---|---|---|---|---|---|---|
| **ID `0`** *(Logical Multi-Camera)* | `LOGICAL_REAR` (`BACK`, phys `[2, 3, 4]`, OIS) | `LEVEL_3` | `6.68mm` / `f/1.44` | `4096×3072` / `4096×3072` (Preview `1920×1440`) | `48.8µs – 1.0s` | `50 – 3188` | `8.333` (~12cm) | **Y / Y / Y / Y** |
| └─ **Phys `2`** *(Nested)* | Rear Main (`BACK`) | `LEVEL_3` | `6.68mm` / `f/1.44` | `4096×3072` / `4096×3072` | `24.0µs – 1.0s` | `50 – 3188` | `8.333` (~12cm) | **Y / Y / Y / Y** |
| └─ **Phys `3`** *(Nested)* | Rear Ultra-Wide (`BACK`) | `LEVEL_3` | `2.16mm` / `f/2.2` | `4080×3072` / `4080×3072` | `48.8µs – 1.0s` | `50 – 3200` | `20.0` (~5cm macro) | **Y / Y / Y / Y** |
| └─ **Phys `4`** *(Nested)* | Rear Telephoto (`BACK`) | `LEVEL_3` | `19.4mm` / `f/2.5` | `4096×3072` / `4096×3072` | `34.2µs – 1.0s` | **`50 – 1119`** | `3.333` (~30cm) | **Y / Y / Y / Y** |
| **ID `1`** *(Standalone)* | `FRONT` (`FRONT`, no OIS) | `LEVEL_3` | `2.84mm` / `f/2.0` | `3264×2448` / `3264×2448` (Preview `1920×1440`) | `25.0µs – 0.41s` | `50 – 800` | **`0.0` (Fixed)** | **Y / Y / N / Y** |

### 3.3 Key Engineering Findings for Phase 0.2
1. **Rear ultra-wide (`3`) and telephoto (`4`) are NOT exposed as top-level `cameraIdList` entries** — third-party apps access all three rear lenses strictly through **Logical Camera `0`** (via `CONTROL_ZOOM_RATIO` and/or `OutputConfiguration.setPhysicalCameraId(...)`).
2. **All three rear physical lenses (`2`, `3`, `4`) and Logical Camera `0` expose `LEVEL_3`, `MANUAL_SENSOR`, `MANUAL_POST_PROCESSING`, `RAW`, `DYNAMIC_RANGE_TEN_BIT`, and 100% of tracked request/result keys** (`missingTrackedKeys = []`, `136` request keys, `70` result keys on ID `0`).
3. **Hard per-lens parameter ceilings differ significantly and MUST be clamped dynamically**:
   - Exposure ceiling on all rear lenses is **`1.0s`** (`1,000,000,000 ns`), NOT `30s`; Front camera caps at `0.41s`.
   - Telephoto (`phys 4`) ISO ceiling is **`1119`** (vs. Main `3188`, Ultra-Wide `3200`, Front `800`).
   - Front camera (`ID 1`) is **fixed-focus (`minimumFocusDistance = 0.0`)** and only supports `AF_MODE_OFF` (`supportsManualFocus = false`).
   - `highResolutionJpegSizes` is empty (`[]`) on all lenses; standard max JPEG is `4096×3072` (Main/Tele), `4080×3072` (Ultra-Wide), `3264×2448` (Front).

### 3.4 Validation Checklist Status

| Validation Item | Status | Notes |
|---|---|---|
| APK install & cold launch on Xiaomi 15 Pro (`OS4.0.5.0.XOBCNXM`) | **PASS** | `adb install -r` Success, `PID=15632`, cold launch `561ms` |
| Exported Xiaomi 15 Pro JSON Capability Report | **PASS** | Verified real JSON (`2410DPN6CC`, IDs `0` [phys `2,3,4`] & `1`, zero PII) |
| Per-lens Camera2 capability declarations (`MANUAL_SENSOR`, `MANUAL_POST_PROCESSING`, ranges, keys) | **PASS (Probed)** | Declared capabilities verified via real `CameraCharacteristics`; runtime manual parameter effectiveness (`AE_OFF` / `AF_OFF` / `AWB_OFF` actual `CaptureResult` match) to be tested in Phase 0.2 |
| Camera2 live preview & rotation visual check | **`PENDING USER CONFIRMATION`** | Awaiting user visual confirmation |
| JPEG capture & `Pictures/PAOS AI Camera` gallery visual check | **`PENDING USER CONFIRMATION`** | Awaiting user visual confirmation |

---

## 4. Phase 0.2 (`v0.2.0`) Xiaomi 15 Pro Real-Device Runtime Verification (`PASS — Hardware Controls Verified`)

Executed strictly non-destructively on **Xiaomi 15 Pro (`serial = 6381e623`, `2410DPN6CC`, `device = haotian`, Android 17 / SDK 37, `CP2A.260605.016` / `OS4.0.5.0.XOBCNXM`)** on `2026-12-16` using production `Camera2Controller` + `RealCamera2Backend` + `AndroidCameraCharacteristicsProvider` with an in-memory `PhotoSaver` (`RealDeviceCamera2HardwareVerificationTest`, `OK (1 test)` in `47.977s`; **zero** files written to user gallery, **zero** app data modified).

### 4.1 Sensor Physical Size & 35mm-Equivalent Optical Lens Discovery Fix

Real-device `SENSOR_INFO_PHYSICAL_SIZE` probe on Xiaomi 15 Pro revealed:
- **Main (`phys 2`)**: `focal = 6.68mm`, `sensor = 9.806 × 7.354mm` (diagonal `12.257mm`) → **`1x`**
- **Ultra-Wide (`phys 3`)**: `focal = 2.16mm`, `sensor = 5.222 × 3.932mm` (diagonal `6.537mm`) → 35mm-equiv ratio `0.606x` → **`0.6x`** (`zoomRatioRange = [0.6, 10.0]`)
- **Telephoto (`phys 4`)**: `focal = 19.4mm`, `sensor = 5.734 × 4.301mm` (diagonal `7.168mm`) → 35mm-equiv ratio `4.966x` → **`5x`**

Upgraded `CameraControlEngine.discoverLogicalLensTargets()` to use standard Camera2 `SENSOR_INFO_PHYSICAL_SIZE` (zero hardcoded IDs), accurately discovering `phys_3 (0.6x)`, `phys_2 (1x)`, and `phys_4 (5x)` on Xiaomi 15 Pro instead of raw focal ratio `2.9x`.

### 4.2 Real Hardware `Request -> Submitted -> Actual CaptureResult` Measurements

| Test Case (Xiaomi 15 Pro `v0.2.0`, `6381e623`) | Requested / Submitted | Actual Observed `TotalCaptureResult` | Verification Status |
|---|---|---|---|
| **App Install & Cold Launch (`v0.2.0 / code 2`)** | `adb -s 6381e623 install -r camera-debug.apk` & `am start -W` | `Success`, `LaunchState=COLD`, `TotalTime=447ms`, `PID=10155`, `0` `AndroidRuntime`/`FATAL` errors | **PASS** |
| **Rear `ID 0` AUTO Baseline** | `AUTO` (`AE_ON`, `CONTINUOUS_PICTURE`, `AWB_AUTO`, `1.0x`) | `36` frames drained, `shutter=40ms`, `ISO 3193`, `aeState=CONVERGED`, `activePhys=2`, `zoom=1.0` | **PASS** |
| **Full Manual Shutter & ISO #1 (`ID 0`)** | `4,000,000ns (1/250s)`, `ISO 200` (`AE_OFF`) | `4,000,000ns`, `ISO 200`, `aeMode=OFF` | **PASS (`S:APPLIED, I:APPLIED`)** |
| **Full Manual Shutter & ISO #2 (`ID 0`)** | `20,000,000ns (1/50s)`, `ISO 800` (`AE_OFF`) | `20,000,000ns`, `ISO 800`, `aeMode=OFF` | **PASS (`S:APPLIED, I:APPLIED`)** |
| **Full Manual Shutter & ISO #3 (`ID 0`)** | `500,000,000ns (0.5s)`, `ISO 100` (`AE_OFF`) | `500,000,000ns`, `ISO 100`, `aeMode=OFF` | **PASS (`S:APPLIED, I:APPLIED`)** |
| **Shutter-Priority Linkage (`1/500s` Locked, ISO Auto)** | Locked `2,000,000ns`, solver computed `ISO 3188` (clamped at lens ceiling in low light) | `2,000,000ns`, `ISO 3188` | **PASS (`S:APPLIED, I:CLAMPED`)** |
| **ISO-Priority Linkage (`ISO 100` Locked, Shutter Auto)** | Locked `ISO 100`, solver computed `956,700,000ns` (`0.96s`) | `956,700,000ns`, `ISO 100` | **PASS (`S:APPLIED, I:APPLIED`)** |
| **EV Compensation (`+6 / -6 / 0` steps)** | `ev=+6`, `ev=-6`, `ev=0` (`AE_ON`) | `actualEv=+6 (60ms)`, `-6 (30ms)`, `0 (40ms)` | **PASS (`APPLIED`)** |
| **Manual Focus (`ID 0`, `AF_OFF`)** | `0.0 D` (infinity) & `4.0 D` (near) | `0.077 D` & `4.0 D`, `afMode=OFF`, `calibration=APPROXIMATE` | **PASS (`APPLIED`)** |
| **Tap-to-Focus (`ID 0`)** | Tap `(0.5, 0.5)`, `displayRotation=0` | `afMode=AUTO`, `afState=ACTIVE_SCAN`, `focusD=3.25D` | **PASS** |
| **White Balance Preset (`DAYLIGHT`)** | `AWB_MODE_DAYLIGHT` | `awbMode=DAYLIGHT`, `gains=[1.379, 1.0, 1.0, 2.779]` | **PASS (`APPLIED`)** |
| **White Balance Lock (`AWB_LOCK`)** | `CONTROL_AWB_LOCK = true` | `awbLock=true`, `awbMode=AUTO`, `gains=[1.381, 1.0, 1.0, 2.768]` | **PASS (`APPLIED`)** |
| **Manual Approx Kelvin (`3200K` & `7000K`)** | `3200K [1.28, 1.0, 1.0, 2.15]` / `7000K [2.22, 1.0, 1.0, 1.33]` (`AWB_OFF` + `TRANSFORM_MATRIX`) | `[1.280, 1.0, 1.0, 2.150]` / `[2.220, 1.0, 1.0, 1.330]`, `awbMode=OFF`, `ccMode=TRANSFORM_MATRIX` | **PASS (`APPLIED`)** |
| **Logical Multi-Camera Lens Switch (`ID 0`)** | `0.6x` (UW `phys 3`) / `1.0x` (Main `phys 2`) / `5.0x` (Tele `phys 4`) | `0.6x -> activePhys=3 (OPTICAL_PHYSICAL_CONFIRMED)`; `1.0x` startup `activePhys=2`; in close/low-light desk test `5.0x` fell back to `activePhys=2` and verifier honestly reported `DIGITAL_ZOOM_ONLY` (never faked optical confirmation) | **PASS (Honest HAL Detection; daylight distant `phys 4` visual check pending user)** |
| **Rear Full-Res JPEG Still Capture — AUTO (`TEMPLATE_STILL_CAPTURE`)** | `AUTO`, `4096×3072` (in-memory saver) | `4096×3072`, `1,298,189 B`, valid `FF D8` JPEG, `MATCHED_EXACT`, `ts=684554777664321`, `70ms / ISO 3200` | **PASS** |
| **Rear Full-Res JPEG Still Capture — PRO (`TEMPLATE_STILL_CAPTURE`)** | `1/100s (10ms)`, `ISO 200`, `DAYLIGHT` (in-memory saver) | `4096×3072`, `326,127 B`, `MATCHED_EXACT`, `ts=684556256663733`, `10,000,000ns / ISO 200 / DAYLIGHT` (`S:APPLIED I:APPLIED WB:APPLIED`) | **PASS** |
| **Front Camera (`ID 1`, Fixed-Focus)** | Fixed-focus check + PRO `10ms / ISO 200` + Still Capture | `supportsManualFocus=false (minFocus=0.0)`, `ISO [50,800]`, preview & `3264×2448` JPEG `MATCHED_EXACT` at `10,000,000ns / ISO 200` | **PASS** |
| **User Visual Check** (Preview smoothness/rotation, daylight `5x` optical switch, gallery JPEG orientation in `Pictures/PAOS AI Camera`) | Interactive visual confirmation on launched app | App launched cleanly on Xiaomi 15 Pro (`PID=10155`) for user visual inspection | **`PENDING USER VISUAL CONFIRMATION`** |
