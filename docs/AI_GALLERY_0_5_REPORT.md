# PAOS AI Gallery 0.5 (`v0.5.0`, `versionCode=5`) + Phone Agent `v0.5.1` (`versionCode=23`) — Agent Autonomous Album Management & Final Security Closure Report

**Date**: 2026-12-22
**Baseline Commit**: `daed57a79ecad432f46ab84d8a5626c9e5697009` (`AI Gallery 0.4`)
**Target Versions**:
- **PAOS AI Gallery**: `v0.5.0` (`versionCode = 5`, `applicationId = com.paos.gallery`, AAP `appId = paos.gallery`, Room `v5`)
- **PAOS Phone Agent**: `v0.5.1` (`versionCode = 23`, `applicationId = com.paos.phoneagent`, cleanly rebuilt with updated `agent-core` 0.5 security closure)
- **PAOS AI Camera**: **Frozen at `v0.8.1` (`versionCode = 10`)** — `0` files modified under `android/apps/camera/`

**Overall Gate Status**: **`CONDITIONAL PASS`** — All **9/9** Gallery 0.4 security & provenance gaps closed, persistent custom virtual albums + 4 AAP tools + 1-tap undo delivered, **388 / 388** executed workspace JVM tests PASS (`0` failures; `20` live-cloud benchmarks skipped), **28 / 28** Android API 35 ARM64 emulator E2E tests PASS (`0` failures, cold-restart PASS, Logcat 0-leak PASS), and both delivered APKs (`PAOS-AI-Gallery-v0.5.0.apk` and `PAOS-Phone-Agent-v0.5.1.apk`) verified for fresh SHA-256, `aapt2` permissions, `apksigner` signature, and compiled `classes*.dex` symbol parity. Live external cloud multimodal LLM joint testing and Xiaomi 15 Pro real-device interactive validation remain honestly **`PENDING`** awaiting user-provided live credentials and device authorization.

---

## 1. Section 2 — Closure of All 9 Gallery 0.4 Security & Provenance Gaps

| # | Audit Gap (Gallery 0.4) | Root Fix Implemented in Gallery 0.5 | Verification Evidence |
|---|---|---|---|
| 1 | Mid-batch revocation / photo removal did not halt subsequent multi-photo uploads or text synthesis | `MultiPhotoVisionEngine.execute` now accepts `suspend () -> Boolean` (`stillAuthorized`) and `suspend (PhotoItem) -> Boolean` (`verifyPhotoAccessible`), re-checking live `tasks.validVision`, foreground generation, analysis epoch, and live photo access/version before **every** upload, before **text synthesis**, and before **result commit**. | `Gallery05MultiPhotoSecurityAndScaleTest.g1_midBatchRevocationImmediatelyStopsUploadsAndSynthesis` (JVM) + `GalleryAppInstrumentedTest.test19` (Android API 35) |
| 2 | Native multi-image mode copied merged OCR/description into individual photo cache rows | Native multi-image results persist per-photo rows strictly with `extractionScope = "MERGED_ONLY"` and `resultJson = null`, never contaminating single-photo independent cache. Removed dead `buildPerPhotoSliceJson` helper. | `Gallery05MultiPhotoSecurityAndScaleTest.g2_nativeMultiImageNeverContaminatesIndependentCacheAndGoalChangeInvalidatesReuse` (JVM) |
| 3 | Cache reuse ignored goal, model fingerprint, or removed photos | Added `extractionScope`, `goal`, and `modelFingerprint` columns to `multi_photo_task_items` (`MIGRATION_4_5`). Reuse requires exact match on `(versionFingerprint, extractionScope == INDEPENDENT_SINGLE, goal, modelFingerprint)`; photo removal/re-analysis/cancel/expiry/revocation invalidates derived rows. | `Gallery05MultiPhotoSecurityAndScaleTest.g2` (JVM) + `GalleryAppInstrumentedTest.test17` (Room `v4 -> v5` migration) |
| 4 | Cross-APP writes lacked post-approval / pre-dispatch live vision source re-verification | Added `preDispatchGuard: (suspend () -> String?)?` to `SecureToolExecutionRequest`, invoked inside `SecureToolExecutor` BOTH before approval AND immediately after user approval before `dispatchPreApprovedWriteLocked` (under `writeMutex`). `AgentRuntime.verifyLiveVisionSourcesBeforeDispatch` live-queries `resultTool` and blocks with `VISION_SOURCE_INVALIDATED` if status != `COMPLETED`, version drifted, sourceId changed, expired, or became read-only. | `Gallery05SecurityClosureAndAlbumAgentTest.t1_postApprovalVisionVersionChangeBlocksCrossAppWriteBeforeDispatch` (JVM) + DEX symbol audit in `PAOS-Phone-Agent-v0.5.1.apk` |
| 5 | Business object matching relied only on `(date + time)` or positional fallback | `GalleryVisionProtocol` emits deterministic privacy-safe `vis_<12hex>` `itemId` per structured field. `ClarificationMatcher` extracts `visionItemId` + privacy-safe `itemTitleHash` onto `VisionEvidenceItemRef`. `AgentRuntime.matchWriteToEvidenceItem` binds via explicit `visionItemId` -> `itemTitleHash` -> unique `(date+time)` and fails closed on ambiguity. | `Gallery05SecurityClosureAndAlbumAgentTest.t2_sameDateAndTimeDistinctItemsBoundByExplicitItemIdAndTitleHash` + `Gallery05MultiPhotoSecurityAndScaleTest.g3` |
| 6 | Generic affirmations (`"确认"`, `"好的"`, `"yes"`, `"按这个继续"`) could unlock `FIELD_CONFLICT_RESOLUTION` | `ClarificationMatcher` requires concrete user choice (photo index via `CONFLICT_PHOTO_INDEX_REGEX`, explicit temporal value, or explicit non-generic value) stored in `ConfirmedFieldValues.resolvedConflictSourceIndex` / `resolvedConflictValue`. Pure affirmations and generic demonstratives never unlock conflict guards. | `Gallery05SecurityClosureAndAlbumAgentTest.t3_genericAffirmationCannotUnlockConflictConcreteChoiceIsRecorded` |
| 7 | Retry Failed and Single-Photo Re-analysis lacked explicit upload scope confirmation | Added `MultiPhotoConfirmMode` (`FULL_RUN`, `RETRY_FAILED_ONLY`, `REANALYZE_SINGLE`) + `pendingUploadCount` + `pendingReanalyzeRef` + `estimatedUploadBytes` in `MultiPhotoSessionState`. Both Retry Failed and per-photo Re-analyze UI buttons route through the explicit upload confirmation dialog showing exact upload count & scope. | `GalleryAppInstrumentedTest.test19` (Android API 35) |
| 8 | Mixed authorized + read-only vision sources could bypass write guard | `AgentRuntime` separates `readOnlyVisionResultSources` (`readOnlyEvidenceOnly && !isDiscoveryOnly`), `discoveryOnlySources` (`readOnlyEvidenceOnly && isDiscoveryOnly`), and `writeAuthorizedSources`. Any active read-only vision result blocks external cross-APP writes even when another authorized vision source exists in the same run. Discovery-only search/category/duplicate sources still block external cross-APP writes (`Notes`/`Todo`/`Calendar`) while allowing same-app `METADATA` virtual album management under explicit approval. | `Gallery05SecurityClosureAndAlbumAgentTest.t4_mixedAuthorizedAndReadOnlyVisionSourcesCannotBypassWriteGuard` + `t5` + `GalleryHandoffE2eTest.realBinderAutonomousVirtualAlbumLifecycleIdempotencyAndUndo` |
| 9 | Cancel/expiry/clear left stale `multi_photo_task_items` or un-aborted task attempts | `GalleryTasks.cancelTask` / `invalidateRevokedOrExpired` clean up `multi_photo_task_items`; UI cancel aborts in-flight `boundTaskId` attempt cleanly. | `GalleryAppInstrumentedTest.test15` & `test19` |

---

## 2. Section 3 & 4 — Persistent Custom Virtual Albums & Autonomous Agent Management

- **Room `v4 -> v5` (`MIGRATION_4_5`)**:
  - `virtual_albums` (`albumId`, `name`, `description`, `themeTag`, `coverPhotoRef`, `createdAtEpochMs`, `updatedAtEpochMs`, `revision`)
  - `virtual_album_photos` (`albumId`, `stableRef`, `addedAtEpochMs`, `sortOrder`, `versionAtAdd`, `isManualOverride`) — many-to-many reference table; a single photo may belong to multiple virtual albums simultaneously.
  - `album_change_logs` (`changeId`, `albumId`, `albumNameSnapshot`, `actionType`, `summary`, `undoPayloadJson`, `undone`, `createdAtEpochMs`) — full change audit trail with transactional 1-tap `undoAlbumChange`.
- **Reference-Only Safety**: Virtual albums store ONLY local photo references (`stableRef` + `versionAtAdd`). They NEVER copy, move, modify, or delete original photo files. Revoked or deleted photos are surfaced cleanly as `missingPhotoCount` without deleting user organization metadata.
- **UI & Localization (`GalleryVirtualAlbumsScreen.kt`)**:
  - Accessible from Home `"Albums / 虚拟相册"` shortcut chip.
  - Supports Create / Rename / Delete virtual albums, theme tags (`Custom / Travel / Work / Wallpaper / Favorites / Documents`), album detail grid with cover & photo count, remove reference, 1-tap **AI Analyze** (up to 8 photos), and collapsible **Recent Changes** with 1-tap **Undo** (restoring renames, removed refs, or deleted albums).
  - Complete `zh-CN` and `en` resources in `values/strings.xml` and `values-zh-rCN/strings.xml`.

---

## 3. Section 5 — AAP v0.1 Tool Surface (`14` Total Tools in `paos.gallery`)

Added 4 concise, schema-validated virtual album tools under dedicated `gallery.album` write permission (strictly separated from `gallery.read`, `gallery.search`, and `gallery.vision`):

| Tool | Side Effect | Permission | Output Classification | Key Capabilities & Safety Guarantees |
|---|---|---|---|---|
| `gallery.list_albums` | `READ_ONLY` | `gallery.read` | `METADATA` | Lists virtual albums (cover opaque ID, counts, revision) and recent undoable `changeId`s; zero `content://` URIs. |
| `gallery.manage_album` | `WRITE` | `gallery.album` (+ `gallery.write`) | `METADATA` | `CREATE`, `UPDATE` (with optional `expectedRevision`), or `DELETE` virtual album; transactional idempotency (`REPLAYED` / `IDEMPOTENCY_CONFLICT`), explicit user approval, returns `changeId` + `undoAvailable`. |
| `gallery.update_album_photos` | `WRITE` | `gallery.album` (+ `gallery.write`) | `METADATA` | Batch `ADD` or `REMOVE` opaque photo IDs (up to 200 per call); idempotent deduplication (`addedCount`/`removedCount`/`skippedCount`), returns undoable `changeId`. |
| `gallery.undo_album_change` | `WRITE` | `gallery.album` (+ `gallery.write`) | `METADATA` | Transactional 1-tap rollback of a recorded `changeId` (restores renamed metadata, removed refs, or deleted album + members). |

`gallery.get_capabilities` updated to advertise `virtualAlbums = true` and `albumManagementUndo = true`, while continuing to assert `allowsPhotoModification = false` and `allowsPhotoDeletion = false`.
`AutonomousOperationLedger.LogicalIdempotencyKeyGenerator` updated to recognize `albumId` / `album` receipts so `AgentRuntime`, `AutonomousOperationLedger`, and `GoalVerifier` track virtual album receipts natively.

---

## 4. Section 7 — Automated Verification & 10,000-Photo Scale Benchmark

### 4.1 Workspace JVM Unit & Security Tests (`./scripts/test.sh --jvm-only`)
- **Result**: **388 / 388 executed PASS** (`408` total including `20` credential-gated live cloud benchmarks in `:android:model-openai-compatible`; **0 failures, 0 errors**).
- Key module counts:
  - `android/agent-core`: **122 / 122 PASS** (including all 5 new `Gallery05SecurityClosureAndAlbumAgentTest` tests: post-approval version-change block, identical date/time item isolation via `itemId`+`itemTitleHash`, generic vs. concrete conflict choice, mixed authorized + read-only vision source isolation, and autonomous virtual album agent scenarios + external write guard).
  - `android/apps/gallery`: **32 / 32 PASS** (including all 4 new `Gallery05MultiPhotoSecurityAndScaleTest` tests: mid-batch revocation, native multi-image cache isolation + goal/model invalidation, `vis_` `itemId` emission, and 10,000-photo scale hybrid search + clustering benchmark).
  - `android/phone-agent`: **89 / 89 PASS**.
  - `android/apps/camera` (frozen): **48 / 48 PASS**.

### 4.2 Android API 35 ARM64 Emulator E2E (`emulator-5560`)
- **Result**: **28 / 28 PASS** (`0` failures):
  - `com.paos.gallery.GalleryAppInstrumentedTest`: **19 / 19 PASS**
    - Includes new `test17` (Room `v4 -> v5` migration preserving v4 rows + creating `virtual_albums`, `virtual_album_photos`, `album_change_logs`), `test18` (virtual album CRUD, multi-album photo membership, revision mismatch guard, idempotent add, remove/delete + 1-tap undo, missing/revoked ref count), and `test19` (mid-batch live `gallery.vision` revocation halting uploads after photo #1 & blocking synthesis + explicit `REANALYZE_SINGLE` confirm scope check).
  - `com.paos.phoneagent.GalleryHandoffE2eTest`: **3 / 3 PASS**
    - Verifies auto-discovery of all **14** Gallery AAP tools, `virtualAlbums` & `albumManagementUndo` capabilities, real 4-APK Binder collaboration (`Gallery -> Notes / Todo / Calendar`), and new `realBinderAutonomousVirtualAlbumLifecycleIdempotencyAndUndo` (proving `gallery.album` permission separation, explicit user approval, `REPLAYED` idempotency, `IDEMPOTENCY_CONFLICT`, rename + 1-tap undo, delete + 1-tap undo, zero `content://` URI leak, and discovery-only external `notes.create` still blocked with `DENIED_READ_ONLY_VISION_SOURCE`).
  - `com.paos.camera.CameraTasksTest`: **2 / 2 PASS** (frozen AI Camera v0.8.1 regression).
  - `com.paos.phoneagent.PhoneAgentE2eBinderTest`: **2 / 2 PASS** (core Binder conformance regression).
  - `com.paos.phoneagent.Phase08VisualMultiStepE2eTest`: **2 / 2 PASS** (visual multi-step handoff regression).
- **Cold-Restart Launch Check**: `com.paos.gallery/.ui.MainActivity` launched cleanly (`Status: ok`, `LaunchState: COLD`, `TotalTime: 759 ms`).
- **Logcat Zero-Leak Audit**: `LEAK_COUNT = 0` (zero API keys or sensitive vision secrets logged).

---

## 5. Section 8 — APK Delivery Consistency & DEX Symbol Verification

Both APKs were cleanly rebuilt **after** all final code edits (`:android:apps:gallery:clean`, `:android:phone-agent:clean`, `:assembleDebug`), exported to `.dev-env/releases/`, and verified directly with `aapt2`, `apksigner`, `shasum -a 256`, and `classes*.dex` byte inspection:

| Artifact | Package | Version | Size | SHA-256 | Signer Digest (SHA-256) | DEX Symbols Verified |
|---|---|---|---|---|---|---|
| `.dev-env/releases/PAOS-AI-Gallery-v0.5.0.apk` | `com.paos.gallery` | `0.5.0` (`versionCode=5`) | `73M` | `25477c5a7af90d462c424e5afed45dddf1b157f8a892d9b432c38e7f3d9231f7` | `c1bbd5ad...94ef7df` (`CN=PAOS Dev FirstParty`) | `list_albums`, `manage_album`, `update_album_photos`, `undo_album_change`, `SCOPE_MERGED_ONLY`, `virtual_albums`, `album_change_logs`, `REANALYZE_SINGLE` |
| `.dev-env/releases/PAOS-Phone-Agent-v0.5.1.apk` | `com.paos.phoneagent` | `0.5.1` (`versionCode=23`) | `59M` | `098301063ccbaf86d2b1913da3d4bf43114d8ee66952ceb0c0a8a12768665468` | `c1bbd5ad...94ef7df` (`CN=PAOS Dev FirstParty`) | `VISION_SOURCE_INVALIDATED`, `preDispatchGuard`, `itemTitleHash`, `resolvedConflictValue`, `isDiscoveryOnly`, `albumId` |

- **Gallery Permissions Audit (`aapt2 dump permissions`)**: Strictly least-privilege (`INTERNET`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE maxSdkVersion=32`, and AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`). Zero `CAMERA`, `RECORD_AUDIO`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility permissions.
- **Phone Agent Freshness**: SHA-256 (`09830106...`) is freshly compiled from the final 0.5 `agent-core` sources (distinct from 0.4's `9bcfc41f...`) with all 6 new security & album-receipt symbols confirmed present inside `classes*.dex`.
- **AI Camera Freeze Audit**: `git status --short android/apps/camera/` is empty (`0` changes).

---

## 6. Pending Real-World Verification Items (Honestly Tracked)

1. **Live External Cloud Multimodal & Assistant LLM Joint Runs — `PENDING`**: Requires user-provided live cloud API credentials (`Base URL` / `API Key` / multimodal model). Not fabricated.
2. **Xiaomi 15 Pro (`HyperOS 4.0.5.0`) Physical-Device Interactive Acceptance — `PENDING`**: Requires explicit user device authorization and USB connection to install `PAOS-AI-Gallery-v0.5.0.apk` + `PAOS-Phone-Agent-v0.5.1.apk` and perform on-device photo library + live model testing.
