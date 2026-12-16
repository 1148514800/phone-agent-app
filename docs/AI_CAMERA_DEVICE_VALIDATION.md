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
# Replace <XIAOMI_SERIAL> with your Xiaomi 15 Pro ADB serial:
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

## 4. Phase 0.2.1 (`v0.2.1`) Xiaomi 15 Pro Real-Device Runtime Verification (`PASS — Hardware Controls Verified`)

Executed strictly non-destructively on **Xiaomi 15 Pro (`serial = <REDACTED_SERIAL>`, `2410DPN6CC`, `device = haotian`, Android 17 / SDK 37, `CP2A.260605.016` / `OS4.0.5.0.XOBCNXM`)** on `2026-12-16` using production `Camera2Controller` + `RealCamera2Backend` + `AndroidCameraCharacteristicsProvider` with an in-memory `PhotoSaver` (`RealDeviceCamera2HardwareVerificationTest`, `OK (1 test)` in `50s`, `[SHUTDOWN_DONE] Clean release complete`; **zero** files written to user gallery, **zero** app data modified).

### 4.1 Sensor Physical Size & Native AE Priority Mode Probe

Real-device `CameraCharacteristics` probe on Xiaomi 15 Pro revealed:
- **Main (`phys 2`)**: `focal = 6.68mm`, `sensor = 9.806 × 7.354mm` (diagonal `12.257mm`) → **`1x`**
- **Ultra-Wide (`phys 3`)**: `focal = 2.16mm`, `sensor = 5.222 × 3.932mm` (diagonal `6.537mm`) → 35mm-equiv ratio `0.606x` → **`0.6x`** (`zoomRatioRange = [0.6, 10.0]`)
- **Telephoto (`phys 4`)**: `focal = 19.4mm`, `sensor = 5.734 × 4.301mm` (diagonal `7.168mm`) → 35mm-equiv ratio `4.966x` → **`5x`**
- **Native AE Priority Modes (`android.control.aeAvailablePriorityModes`)**: `[OFF]` only (`nativeShutterPrio = false`, `nativeIsoPrio = false`) → PAOS activates the lightweight `176×144` `YUV_420_888` closed-loop local luma feedback solver when Shutter-Priority or ISO-Priority is active (zero YUV frames generated in `AUTO` / `FULL_MANUAL`).
- **Real Hardware 3×3 CCM (`COLOR_CORRECTION_TRANSFORM`)**: Captured `[1.359, -0.648, 0.289, -0.055, 0.797, 0.258, 0.070, -0.859, 1.789]` from live AWB `TotalCaptureResult` and reused in Manual WB / Manual WB Lock (avoiding flat identity-matrix color cast).

### 4.2 Real Hardware `Request -> Submitted -> Actual CaptureResult` Measurements (`v0.2.1`)

| Test Case (Xiaomi 15 Pro `v0.2.1`, `<REDACTED_SERIAL>`) | Requested / Submitted | Actual Observed `TotalCaptureResult` | Verification Status |
|---|---|---|---|
| **App Install & Cold Launch (`v0.2.1 / code 3`)** | `adb -s <REDACTED_SERIAL> install -r camera-debug.apk` & `am start -W` | `Success`, `LaunchState=COLD`, `TotalTime=506ms`, `PID=29059`, `0` `AndroidRuntime`/`FATAL` errors | **PASS** |
| **Rear `ID 0` AUTO Baseline & Hardware CCM** | `AUTO` (`AE_ON`, `CONTINUOUS_PICTURE`, `AWB_AUTO`, `1.0x`) | `36` frames drained, `shutter=40ms`, `ISO 3192`, `aeState=CONVERGED`, `activePhys=2`, `reqVer=1`, real 3×3 CCM captured | **PASS** |
| **Full Manual Shutter & ISO (`ID 0`)** | `4ms/200`, `20ms/800`, `500ms/100` (`AE_OFF`) | `4,000,000ns / 200`, `20,000,000ns / 800`, `500,000,000ns / 100` (`subState=CONFIRMED`) | **PASS (`S:APPLIED, I:APPLIED`)** |
| **Closed-Loop Shutter-Priority (`1/250s` Locked, ISO Auto)** | Locked `4,000,000ns`, live YUV luma `0.0138` drove ISO to ceiling `3188` | `4,000,000ns`, `ISO 3188` (`luma01=0.0138`, locked shutter untouched across EV `+6`) | **PASS (`S:APPLIED, I:CLAMPED`)** |
| **Closed-Loop ISO-Priority (`ISO 200` Locked, Shutter Auto)** | Locked `ISO 200`, initial `478.2ms` → live YUV luma `0.0399` dynamically adapted shutter to `1,000,000,000ns (1.0s)` | `1,000,000,000ns`, `ISO 200` (`luma01=0.0399`, locked ISO untouched) | **PASS (`S:APPLIED, I:APPLIED`)** |
| **EV Compensation (`+6 / -6 / 0` steps)** | `ev=+6`, `ev=-6`, `ev=0` (`AE_ON`) | `actualEv=+6 (60ms)`, `-6 (30ms)`, `0 (40ms)` | **PASS (`APPLIED`)** |
| **Manual Focus & Viewfinder-Corrected Tap-to-Focus (`ID 0`)** | `0.0D`, `4.0D` (`AF_OFF`); viewfinder `(540,1200)` on `1080×2400` | `0.077D`, `4.0D` (`APPROXIMATE`); `SensorMeteringRect(1761,1321,2335,1751)` → `afMode=AUTO, afState=ACTIVE_SCAN` | **PASS (`APPLIED`)** |
| **White Balance Preset & Auto AWB Lock** | `DAYLIGHT`; `AUTO_AWB` Lock | `awbMode=DAYLIGHT` (`APPLIED`); `lockSource=AUTO_AWB`, `awbLock=true`, `awbMode=AUTO` (`APPLIED`) | **PASS (`APPLIED`)** |
| **Manual Approx Kelvin (`3200K`) + Manual WB Lock (`MANUAL_CC`)** | `3200K [1.28, 1.0, 1.0, 2.15]` + real hardware 3×3 CCM, then Lock | `usedRealHardwareCcm=true`, `actualAwbMode=OFF`, `actualGains=[1.280, 1.0, 1.0, 2.150]`; after Lock stayed `lockSource=MANUAL_CC, awbMode=OFF` (never reverted to AWB) | **PASS (`APPLIED`)** |
| **Logical Multi-Camera Lens Switch (`0.6x / 1x / 5x`)** | `selectLensTarget` (`0.6x`, `1x`, `5x`) | `0.6x -> activePhys=3 (OPTICAL_PHYSICAL_CONFIRMED)`; in dim/close desk test `5x` fell back to `activePhys=2` and verifier honestly reported `DIGITAL_ZOOM_ONLY` | **PASS (Honest HAL Detection; daylight distant `5x` check pending user)** |
| **AI Policy Precedence on Real Hardware** | Locked Shutter `4ms` + Locked Manual WB `3500K`; AI requested `500ms`, `ISO 400`, `COOL` | `skipped=[shutter, whiteBalance]`, `applied=[iso=400]`; actual `4,000,000ns / ISO 400 / awbMode=OFF / MANUAL_CC` | **PASS** |
| **Continuous 3-Shot Still Capture (`TEMPLATE_STILL_CAPTURE`)** | 3 back-to-back `4096×3072` PRO shots (`10ms / ISO 200`, in-memory) | 3/3 `MATCHED_EXACT` in `~0.6s`, strictly monotonic timestamps (`686341299928160 < 686341632740243 < 686341932271129`), `S:APPLIED I:APPLIED` | **PASS** |
| **Background/Foreground Recovery & Front/Rear Switch** | `ON_STOP -> ON_START`, switch to Front `ID 1` + still capture, switch back to Rear `ID 0` | `recovered=true (PREVIEWING)`, Front `supportsManualFocus=false` + `3264×2448` `MATCHED_EXACT`, clean Rear reopen & `[SHUTDOWN_DONE]` | **PASS** |
| **User Interactive Visual Check** (Preview smoothness/rotation, daylight distant `5x` periscope optical switch, gallery JPEG orientation in `Pictures/PAOS AI Camera`) | Visual inspection on launched app | `v0.2.1` launched cleanly on Xiaomi 15 Pro (`PID=29059`) for user visual confirmation | **`PENDING USER VISUAL CONFIRMATION`** |

---

## 9. Phase 0.3 (`v0.3.0`, `versionCode = 4`) Real-Device Hardware & Live-Cloud Acceptance Status

Executed non-destructively on **Xiaomi 15 Pro (`<REDACTED_SERIAL>`, `2410DPN6CC`, HyperOS `OS4.0.5.0.XOBCNXM`)** on `2026-12-16` using production `Camera2Controller` + `RealCamera2Backend` + `AnalysisFrameProcessor` (`RealDeviceCamera2HardwareVerificationTest`, `OK (1 test)` in `64s`, zero gallery files written, cold launch `457ms` zero crashes). Live external cloud multimodal API runs and 5-scene AUTO vs. AI-Tuned visual comparisons remain **`PENDING`** until the user enters their own HTTPS cloud vision API key on-device.

| Verification Item (Xiaomi 15 Pro `v0.3.0 / code 4`) | Observed Hardware Result | Status |
|---|---|---|
| **In-Place Install & Cold Launch (`v0.3.0 / code 4`)** | `install -r` Success, `LaunchState=COLD`, `TotalTime=457ms`, `PID=22849`, `0` crashes (`CLEAN_LAUNCH_ZERO_CRASH`) | **PASS** |
| **Hardened Probes 1–9 + `lumaTimestampNs` Correlation** | All strict convergence assertions passed (`S:APPLIED I:APPLIED`, `EV ±6`, `AF=OFF`, `DAYLIGHT`/`AUTO_AWB`/`MANUAL_CC` real CCM, `0.6x` optical, 3× `4096×3072` `MATCHED_EXACT`, Front `3264×2448` `MATCHED_EXACT`, `lumaTsNs=691050077972292`) | **PASS** |
| **Probe 10: Real Full-Frame Preview YUV AI Capture & Scene Validity** | `dims=720x960` (upright 4:3 preview-res, NOT `176×144`), `bytes=7380` valid JPEG (`FF D8`), zero gallery writes, `cap=311ms`, `proc=85ms`, `parse=8ms`, `apply=444ms` (local pipeline `858ms`), `SceneValidity=VALID (mad=0.00061)`, locked Shutter `4ms` preserved while `ISO 400` + `DAYLIGHT` applied & hardware-confirmed, `Undo AI` clean | **PASS** |
| **Concurrency Bug Caught & Fixed During Real-Device Run** | `onPreviewTelemetry` no longer overwrites concurrent `aiAnalysis` updates (`uploadedDimensions` preserved deterministically under `controlMutationLock`) | **FIXED & RE-VERIFIED** |
| **Live Cloud Multimodal API Connection Test & Single-Frame Upload** (real OpenAI-compatible vision endpoint over HTTPS; e.g. GPT-4o / Gemini / Qwen-VL) | User enters Base URL, Model Name, and API Key in **Cloud AI Settings** on Xiaomi 15 Pro | **`PENDING`** |
| **Real-World 5-Scene Comparison (AUTO vs. AI-Tuned)** (`High-contrast backlight`, `Dim indoor`, `Night highlights`, `Moving subject`, `Warm indoor tungsten/portrait`) | Physical Xiaomi 15 Pro + live cloud vision model | **`PENDING`** |
| **Live End-to-End Latency Distribution (P50 / P90 across >= 10 real cloud invocations)** | Physical Xiaomi 15 Pro + live cloud vision model | **`PENDING`** |

### Step-by-Step Real-Device & Real-Cloud Verification Checklist (Xiaomi 15 Pro)
1. Connect Xiaomi 15 Pro via USB and install `v0.3.0`:
   ```bash
   ./scripts/build.sh
   adb -s <SERIAL> install -r android/apps/camera/build/outputs/apk/debug/camera-debug.apk
   ```
2. Launch **PAOS AI Camera**, tap the top-right **Settings (⚙)** icon, enter your HTTPS OpenAI-compatible vision **Base URL**, **Model Name**, and **API Key**, tap **Save**, and tap **Test Connection**.
3. Return to the viewfinder, confirm zero network calls occur while previewing or taking normal AUTO/PRO photos.
4. For each of the 5 scenes (backlight, dim indoor, night highlights, moving subject, warm tungsten portrait):
   - Capture one baseline **AUTO** photo.
   - Enter an optional shooting intent (e.g. `"拍摄运动中的人物，尽量减少运动模糊"` or `"拍摄夜景，保留高光细节"`), tap **AI Analyze**, verify the strategy rationale, applied 4-param hardware feedback, and 7-stage latency bar, then capture one **AI-Tuned** photo.
   - Test locking one parameter (e.g. Shutter `1/250s` LOCK) and running **AI Analyze** to verify the locked parameter is strictly preserved, plus **Undo AI** and **Restore AUTO**.
   - Move/pan the phone mid-analysis to verify **Scene Changed — Auto-Apply Paused** (`Re-analyze` / `Apply Anyway`) blocks stale auto-apply.
5. Optionally run the hardened non-destructive hardware probe:
   ```bash
   source scripts/env.sh
   ./gradlew :android:apps:camera:assembleDebugAndroidTest --no-daemon
   adb -s <SERIAL> install -r android/apps/camera/build/outputs/apk/androidTest/debug/camera-debug-androidTest.apk
   adb -s <SERIAL> shell am instrument -w -e class com.paos.camera.RealDeviceCamera2HardwareVerificationTest com.paos.camera.test/androidx.test.runner.AndroidJUnitRunner
   ```

