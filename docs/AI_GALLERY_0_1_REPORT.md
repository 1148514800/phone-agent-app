# PAOS AI Gallery 0.1 (`v0.1.0`, `versionCode=1`) — Delivery & Verification Report

- **Repository**: `https://github.com/1148514800/phone-agent-app`
- **Baseline Commit**: `3c8594fbf3fee58aaad6c0c10eed8fbed838d9d7` (AI Camera `v0.8.1` — **frozen and unmodified**)
- **Module**: `:android:apps:gallery` (`android/apps/gallery`)
- **Application Identity**: `applicationId = com.paos.gallery`, `AAP appId = paos.gallery`, `versionName = 0.1.0`, `versionCode = 1`, App Name = `PAOS AI Gallery` / `PAOS 智能相册`
- **Target Device**: Xiaomi 15 Pro (real-device validation honestly marked `PENDING` pending user authorization)
- **Overall Gate Status**: **`CONDITIONAL PASS`** — Automated JVM (`356/356`), Android API 35 Emulator E2E (`13/13` + bilingual cold-restart + Logcat zero-leak audit), and static `aapt2`/`apksigner` audits all **PASS**; live external cloud multimodal runs and Xiaomi 15 Pro real-device interactive testing remain **`PENDING`**.

---

## 1. Architecture & Core Deliverables

### 1.1 Independent Read-Only Photo Gallery (`com.paos.gallery`)
- **MediaStore + System Photo Picker (`MediaStorePhotoRepository.kt`)**:
  - Supports Android 14+ full access (`READ_MEDIA_IMAGES`), partial selected-photo access (`READ_MEDIA_VISUAL_USER_SELECTED`), denied access with Android System Photo Picker (`PickMultipleVisualMedia`), and Android 8–12 legacy read access (`READ_EXTERNAL_STORAGE`, `maxSdkVersion=32`).
  - Strictly read-only: never copies the system gallery, never writes duplicate photo files, and never modifies, moves, or deletes original user photos.
  - Groups photos chronologically by date (`PhotoGrouping.groupByDate`), renders thumbnail grid with `AI` analysis badges, supports fullscreen preview with pinch/pan/double-tap zoom, EXIF orientation correction, photo metadata info dialog, and independent per-app localization (`zh-CN` / `en` / `Follow System` via `:android:app-locale`).

### 1.2 User-Confirmed Single-Photo Cloud Multimodal Understanding
- **Explicit Two-Step Confirmation Gate (`GalleryController.kt` + `ConfirmSinglePhotoUploadDialog`)**:
  - Opening photos or tapping **AI Analyze** performs **zero** network calls.
  - Only tapping **Confirm Upload & Analyze** encodes one resized in-memory JPEG (`960px` Q82 for `DESCRIBE`/`TAGS`; `1920px` Q85 for `READ`/`EXTRACT`/`SUMMARIZE`/`QUESTION`) and issues a single HTTPS request with zero automatic retries and immediate cancellation via `CancelSignal`.
- **Independent Secure Configuration (`GallerySecretStore.kt` + `OpenAiGalleryVisionProvider.kt`)**:
  - Independent `AndroidKeyStore` AES-256-GCM key (`paos_gallery_cloud_api_key_v1`) bound to normalized Base URL via GCM AAD; never reads API keys from Phone Agent or AI Camera.
  - Enforces HTTPS in production (`usesCleartextTraffic="false"` with loopback-only test exception), blocks 3xx redirects (`instanceFollowRedirects = false`), sanitizes credentials from errors, and provides a 2-color chart multimodal connection test.
- **Strict Fail-Closed Protocol (`GalleryVisionProtocol.kt`)**:
  - Extracts `description`, `scene`, `objects`, `ocrText`, `tags`, `uncertainty`, and structured `fields`.
  - Rejects `data:image/...;base64`, `sk-*` keys, `Bearer` tokens, `content://`/`file://` URIs, and unknown keys; flags prompt injection patterns and temporal ambiguity (`needsConfirmation = true`).

### 1.3 Lightweight Local Analysis Database & Honest Search (`GalleryDatabase.kt`)
- Private Room database `gallery-data.db` storing version-bound `PhotoAnalysisEntity` (`stableRef` + `versionFingerprint`), `GalleryVisionTaskEntity`, and `GalleryReceiptEntity`.
- Local text/tag search operates strictly over currently valid analyzed records and explicitly discloses coverage (`Search covers X analyzed photo(s) out of Y accessible (Z unanalyzed not indexed)`).
- Automatic reconciliation (`reconcileWithAccessiblePhotos`) immediately invalidates stored AI records and completed AAP tasks whenever a photo is deleted, modified (version fingerprint changes), or loses access permission.
- Supports clearing a single photo's AI record or clearing all AI records without touching original photos.

### 1.4 AAP v0.1 Integration & Read-Only Vision Boundary (`GalleryAgentService.kt` + `GalleryTasks.kt`)
- Automatically discovered by `PhoneGateway` (zero manifest changes or Gallery hardcoding in Gateway/AgentRuntime), signed with the first-party PAOS certificate (`PAOS_CERT_SHA256`), and protected by `com.paos.permission.BIND_AGENT_APP` + live `GrantCheckProvider` (`gallery.write` + `gallery.vision`).
- Exposes 5 AAP tools:
  1. `gallery.get_capabilities` (`READ_ONLY`, `METADATA`, `gallery.read`) — declares `readOnlyVisionOnly=true`, `allowsPhotoModification=false`, `allowsPhotoDeletion=false`, `userConfirmedSinglePhotoUpload=true`.
  2. `gallery.get_status` (`READ_ONLY`, `METADATA`, `gallery.read`) — reports live `photoAccessLevel`, `modelConfigured`, accessible/analyzed counts, and active task receipt.
  3. `gallery.prepare_vision` (`WRITE`, `METADATA`, `gallery.write` + `gallery.vision`, idempotent) — creates a 30-minute foreground handoff task (`resultTool = "gallery.get_vision_result"`), pausing Phone Agent in `WAITING_HANDOFF`.
  4. `gallery.get_vision_result` (`READ_ONLY`, `SENSITIVE` -> `SENSITIVE_ONE_TIME_ONLY`, `gallery.read` + `gallery.vision`) — re-verifies live grant, expiry, and live photo access/version before returning privacy-safe JSON (`readOnlyVisionOnly = true`, zero URIs/Base64/keys).
  5. `gallery.cancel_task` (`WRITE`, `METADATA`, `gallery.write` + `gallery.vision`, idempotent) — cancels task and wipes temporary result without touching photos.
- **Generic Read-Only Guard in `agent-core`**: Added optional generic flag `VisionSourceRef.readOnlyEvidenceOnly` (parsed from `"readOnlyVisionOnly": true`) so `AgentRuntime` programmatically blocks downstream business writes (`DENIED_READ_ONLY_VISION_SOURCE`) while completing visual Q&A — with zero Gallery-specific hardcoding. Added dynamic bilingual `"gallery"` stems to `TaskRouter` gated strictly on live tool discovery.

---

## 2. Static APK & Permission Audits

| Artifact | Size | SHA-256 | Signing Cert SHA-256 | Permissions Audit |
|---|---|---|---|---|
| `PAOS-AI-Gallery-v0.1.0.apk` (`com.paos.gallery`, `v0.1.0`, code `1`) | `18M` | `8a6681a9b4202b343e75ff6188168fffb618695051e9fa66fb6af6684fe1e9b0` | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | **PASS**: ONLY `INTERNET`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE (maxSdkVersion=32)`. Zero `CAMERA`, `RECORD_AUDIO`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility. |
| `PAOS-Phone-Agent-v0.5.0-gallery01.apk` (`com.paos.phoneagent`, `v0.5.0`, code `22`) | `60M` | `8c5d31892bb5c5f6bfbf7186354c6a50e53183eaed8dd567c7c3721fc8d0aa06` | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | **PASS**: Unchanged least-privilege manifest. |

> APKs exported locally to `$PAOS_ENV_ROOT/releases/` (excluded from Git).

---

## 3. Automated Verification Results

### 3.1 Full Workspace JVM Suite (`./scripts/test.sh --jvm-only`)
- **Result**: **`356 / 356` executed PASS** (`0` failures, `0` errors, `20` live-cloud benchmarks skipped).
- **New Gallery 0.1 JVM Tests (`13` tests)**:
  - `:android:apps:gallery` (`11` tests): `GalleryVisionProtocolTest` (valid parse, OCR/tags/fields, date-only vs timed confirmation, prompt injection, secret/URI/Base64 rejection, `960px`/`1920px` resolution targets), `OpenAiGalleryVisionProviderTest` (HTTPS enforcement, redirect refusal, zero auto-retry, immediate cancel, key redaction, 2-color chart connection test), `GalleryGroupingAndSecretStoreTest` (date grouping, URL-bound secret store, credential `toString` redaction).
  - `:android:agent-core` (`2` tests): `GalleryHandoffReadOnlyTest` (`gallery.prepare_vision` -> `WAITING_HANDOFF` -> `SENSITIVE_ONE_TIME_ONLY` resume -> generic `readOnlyEvidenceOnly` write block -> visual Q&A completion; `TaskRouter` dynamic catalog-gated matching).

### 3.2 Android API 35 Isolated Emulator E2E Suite (`paos_api35_arm64_v8a_df5d888d`)
- **Process & UID Isolation**: **PASS** (`com.paos.phoneagent` `appId=11080`, `com.paos.gallery` `appId=10207`, `com.paos.camera` `appId=11081`).
- **Instrumented Tests (`13 / 13` PASS)**:
  1. `com.paos.gallery.GalleryAppInstrumentedTest` — **5 / 5 PASS**:
     - `test1_androidKeystoreIndependentSecretStorageAndUrlAadBinding`
     - `test2_roomAnalysisVersioningSearchAndInvalidationOnModifyDeleteOrRevoke`
     - `test3_galleryTasksIdempotencyConflictGrantRevocationAndPhotoRevocation`
     - `test4_syntheticBitmapExifRotationAndGoalResolutionEncoding`
     - `test5_composeUiBrowseConfirmSingleUploadSearchCoverageAndInvalidation` (verified 0 uploads while browsing and opening dialog, exactly 1 upload on confirm, honest coverage disclosure, analyzed-only search, immediate invalidation on photo removal)
  2. `com.paos.phoneagent.GalleryHandoffE2eTest` — **1 / 1 PASS** (real cross-APK Binder IPC discovery of `paos.gallery`, all 5 tools, `WAITING_HANDOFF`, live `GrantCheckProvider` revocation wiping task, `SENSITIVE_ONE_TIME_ONLY` visual Q&A, generic downstream `notes.create` write block, `gallery.cancel_task`).
  3. `com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByGalleryAgentService` — **1 / 1 PASS** (same-signed non-Gateway caller rejected with `PERMISSION_DENIED`).
  4. **Existing PAOS Regression**: `CameraTasksTest` (`2/2`), `PhoneAgentE2eBinderTest` (`2/2`), `Phase08VisualMultiStepE2eTest` (`2/2`) — **6 / 6 PASS** (zero regression).
- **Bilingual Cold-Restart Persistence (`am force-stop` + `uiautomator dump`)**: **PASS** (`PAOS 智能相册` in `zh-CN`, `PAOS AI Gallery` in `en`).
- **Logcat Privacy Audit**: **PASS** (`0` leaked API keys, private keys, or sensitive vision tokens).

---

## 4. Pending Verification (Explicitly Not Executed Yet)

| Item | Status | Notes |
|---|---|---|
| Real Cloud Multimodal Model Analysis | **`PENDING`** | Requires user-supplied live HTTPS multimodal API credentials (no live cloud keys are stored in the repository or invoked automatically). |
| Xiaomi 15 Pro Real-Device Interactive Acceptance | **`PENDING`** | Physical Xiaomi 15 Pro was NOT modified or installed onto without explicit user authorization. Pending user-approved installation to verify live HyperOS full/partial/picker photo permissions, real photo zooming/EXIF rotation, and Phone Agent -> AI Gallery foreground handoff on hardware. |

---

## 5. Out-of-Scope Boundaries Enforced in v0.1

- No automatic photo deletion, modification, renaming, or moving.
- No full-gallery automatic scanning or background uploads.
- No local vector models, embeddings, or vector databases.
- No face recognition or video analysis.
- No downstream autonomous business write chains from Gallery vision results (`readOnlyVisionOnly = true`).
- No modifications to AI Camera (`v0.8.1` frozen).
