# PAOS AI Gallery 0.5.1 (`v0.5.1`, `versionCode=6`) + Phone Agent `v0.5.2` (`versionCode=24`) — Final Security Closure & Delivery Acceptance Report

**Date**: 2026-12-22
**Baseline Commit**: `93b74705c61f4b7d5de196e526a6c52d1aa161f6` (`AI Gallery 0.5`)
**Delivered Versions**:
- **PAOS AI Gallery**: `v0.5.1` (`versionCode = 6`, `applicationId = com.paos.gallery`, AAP `appId = paos.gallery`, Room `v6`) — **Feature Development Frozen at `0.5.1` (bugfix-only maintenance)**
- **PAOS Phone Agent**: `v0.5.2` (`versionCode = 24`, `applicationId = com.paos.phoneagent`)
- **PAOS AI Camera**: **Frozen at `v0.8.1` (`versionCode = 10`)** — `0` files modified under `android/apps/camera/`

**Overall Gate Status**: **`CONDITIONAL PASS`** — All **5/5** Section 2 security closure items fixed with targeted negative & regression tests, **393 / 393** executed workspace JVM tests PASS (`0` failures; `20` credential-gated live cloud benchmarks skipped), **41 / 41** Android API 35 ARM64 emulator E2E tests PASS across all **6** PAOS APKs (Gallery, Phone Agent, Notes, Todo, Calendar, Camera; cold-restart PASS; Logcat 0-leak PASS), and both freshly built APKs (`PAOS-AI-Gallery-v0.5.1.apk` and `PAOS-Phone-Agent-v0.5.2.apk`) verified for SHA-256, `aapt2` permissions, `apksigner` signature, and `classes*.dex` symbol parity. Real external cloud multimodal/assistant LLM joint testing and Xiaomi 15 Pro physical-device validation remain honestly **`PENDING`** awaiting user-provided live credentials and device authorization.

---

## 1. Section 2 — Security Closure Matrix

| Section | Security Gap Closed | Implementation Summary | Negative & Regression Evidence |
|---|---|---|---|
| **2.1 视觉来源校验 (Fail-Closed)** | `listAuthorizedTools()` exceptions or missing `sourceId`/`version`/`taskId` skipped verification; Safe Retry & Checkpoint Resume lacked full fail-closed guards; unstructured mixed authorized + read-only vision sources were not blocked. | Hardened `AgentRuntime.verifyLiveVisionSourcesBeforeDispatch`, `SecureToolExecutor.findLiveAuthorizedTool`, `SecureToolExecutor.retryUnresolvedWrite` (bound `PendingWriteRetry.preDispatchGuard`), and `CheckpointRecoveryValidator.validate` to fail closed on tool-query failures, missing/unknown metadata (`VISION_SOURCE_METADATA_MISSING`), version mismatches, expiry, or revocation across normal, post-approval, resume, and retry paths. Mixed authorized + read-only vision sources fail closed whenever items cannot be cleanly separated (including empty `itemEvidence`). | `Gallery051SecurityClosureNegativeTest.s21_failClosedOnListToolsExceptionMissingVersionSafeRetryAndResume` (JVM) |
| **2.2 多图缓存隔离** | `MIGRATION_4_5` defaulted legacy v0.4 rows to `INDEPENDENT_SINGLE`; cache reuse omitted `userQuestion` binding; late responses after mid-flight revocation could still persist cache rows. | Upgraded Gallery Room DB to `v6` (`MIGRATION_5_6` + hardened `MIGRATION_4_5`), adding `questionHash` and invalidating all legacy/unverified rows (`extractionScope = 'LEGACY_INVALIDATED'`, `resultJson = NULL`) without touching virtual albums or original photos. `MultiPhotoVisionEngine` now requires non-blank match on all 5 keys `(versionFingerprint, INDEPENDENT_SINGLE, goal, questionHash, modelFingerprint)` and re-checks `stillAuthorized()` + `verifyPhotoAccessible()` before upload, before persisting each photo, before synthesis, and before returning `Success`. `GalleryController` re-verifies live task grants before persisting `multi_photo_task_items` or committing results. | `Gallery051CacheIsolationNegativeTest` (2 JVM tests) + `GalleryAppInstrumentedTest.test17` (`v4 -> v6`) + `test20` (`v5 -> v6` preserving manual virtual albums) |
| **2.3 虚拟相册撤销保护** | `undoAlbumChange` did not verify current album `revision`, original operation `resultRevision`, or subsequent non-undone edits, allowing stale undos to overwrite later edits or remove later-added photos. | Added `baseRevision` / `resultRevision` / `deletedRevision` / `initialRefs` to every virtual album mutation's `undoPayloadJson`, added `GalleryDao.listAlbumChangeLogsForAlbum`, and hardened `undoAlbumChange` inside `db.withTransaction` to reject any undo when `cur.revision != expectedResultRevision` or newer non-undone mutations exist (`AlbumUndoConflictException`, mapped to `AapErrorType.BUSINESS_REJECTED` over AAP). | `GalleryAppInstrumentedTest.test21_virtualAlbumUndoConflictProtectionBlocksStaleRollbacks` + `GalleryHandoffE2eTest.realBinderAutonomousVirtualAlbumLifecycleIdempotencyAndUndo` (real Binder `BUSINESS_REJECTED`) |
| **2.4 视觉条目及冲突确认** | Unmatched multi-item writes fell back to whole-source heuristics; ambiguous multi-value conflict replies were not rejected; `validateWriteArgsAgainstClarifications` did not verify chosen photo index or explicit conflict values against final write args. | When `allAuthorizedItems.size > 1 && matchedItem == null`, `AgentRuntime` now fails closed with `AMBIGUOUS_VISION_ITEM_CONFIRMATION_REQUIRED` instead of writing directly. `ClarificationMatcher.classifyReply` rejects multi-option/disjunctive replies (`"第1张或第2张"`, `"10:00还是14:00"`, multiple dates). `ClarificationMatcher.validateWriteArgsAgainstClarifications` verifies chosen `resolvedConflictSourceIndex` (photo index, `knownDate`/`knownTime`/`knownEndTime`, title hash) and explicit `resolvedConflictValue` against final write args; re-analysis version bumps (`v1 -> v2`) invalidate old confirmations. | `Gallery051SecurityClosureNegativeTest.s24_unmatchedMultiItemPausesAndConflictChoiceValueConsistencyEnforced` (JVM) |
| **2.5 虚拟相册隐私与审批** | Virtual album tools returned user-authored names, descriptions, memberships, and change logs under `DataClassification.METADATA`; Full Autonomous could bypass explicit approval if invoked without prior untrusted evidence. | Reclassified all 4 virtual album AAP tools (`gallery.list_albums`, `gallery.manage_album`, `gallery.update_album_photos`, `gallery.undo_album_change`) to `DataClassification.PRIVATE_CONTENT` (while keeping `get_capabilities`, `get_status`, `get_index_status` as `METADATA`), requiring explicit `PRIVATE_CONTENT` cloud egress consent before transmitting private album info to cloud models. Enforced mandatory `requireExplicitApproval = true` in `AgentRuntime` AND defense-in-depth auto-approval exclusion in `SharedUiInteractionCoordinator` for all Agent-initiated virtual album mutations — including under `FULL_AUTONOMOUS`. Original photo modification/deletion remains disabled (`allowsPhotoModification = false`, `allowsPhotoDeletion = false`). | `Gallery051SecurityClosureNegativeTest.s25_virtualAlbumToolsRequirePrivateContentEgressAndMandatoryExplicitApproval` (JVM) + `GalleryHandoffE2eTest.realBinderAutonomousVirtualAlbumLifecycleIdempotencyAndUndo` (Android Binder E2E) |

---

## 2. Section 3 — Verification Results Across All PAOS Apps

### 2.1 Full Workspace JVM Suite (`./scripts/test.sh --jvm-only`)
- **Result**: **393 / 393 executed PASS** (`413` total including `20` credential-gated live cloud benchmarks skipped in `:android:model-openai-compatible`; **0 failures, 0 errors**).
- Key module breakdown:
  - `android/agent-core`: **125 / 125 PASS** (+3 new `Gallery051SecurityClosureNegativeTest` tests)
  - `android/apps/gallery`: **34 / 34 PASS** (+2 new `Gallery051CacheIsolationNegativeTest` tests)
  - `android/phone-agent`: **89 / 89 PASS**
  - `android/apps/camera` (frozen `v0.8.1`): **48 / 48 PASS**
  - `android/apps/notes`: **1 / 1 PASS** | `android/apps/todo`: **2 / 2 PASS** | `android/apps/calendar`: **9 / 9 PASS**
  - `android/phone-gateway` (11), `android/protocol-core` (7), `android/transport-binder` (5), `android/memory-core` (8), `android/model-openai-compatible` (22 executed / 20 skipped), `network-core` (8), `transport-https` (19), `desktop-cli` (2), `desktop-gateway` (1), `android/agent-sdk` (1), `android/app-locale` (1): **all 0 failures**.

### 2.2 Android API 35 ARM64 Emulator E2E (`emulator-5560`) — All 6 PAOS APKs
- **Result**: **41 / 41 PASS** (`0` failures):
  - `com.paos.gallery.GalleryAppInstrumentedTest`: **21 / 21 PASS**
  - `com.paos.phoneagent.GalleryHandoffE2eTest`: **3 / 3 PASS**
  - `com.paos.notes.NotesRoomTransactionTest`: **3 / 3 PASS**
  - `com.paos.todo.TodoRoomAndToolsTest`: **2 / 2 PASS**
  - `com.paos.calendar.CalendarRoomAndToolsTest`: **6 / 6 PASS**
  - `com.paos.camera.CameraTasksTest`: **2 / 2 PASS**
  - `com.paos.phoneagent.PhoneAgentE2eBinderTest`: **2 / 2 PASS**
  - `com.paos.phoneagent.Phase08VisualMultiStepE2eTest`: **2 / 2 PASS**
- **Cold-Restart Launch Check**: `com.paos.gallery/.ui.MainActivity` (`Status: ok`, `LaunchState: COLD`, `TotalTime: 769 ms`).
- **Logcat Zero-Leak Audit**: `LEAK_COUNT = 0`.

---

## 3. Section 4 — Final APK Delivery & DEX Consistency Verification

Both APKs were cleanly rebuilt after final edits (`:android:apps:gallery:clean :android:phone-agent:clean`, `:assembleDebug`, isolated `PAOS_ENV_ROOT` JDK 17 / SDK 35 / AGP 8.7.3) and verified directly with `aapt2`, `apksigner`, `shasum -a 256`, and `classes*.dex` symbol inspection:

| Artifact | Build Source | Package | Version | Size | SHA-256 | Signer SHA-256 | Verified 0.5.1 DEX Symbols |
|---|---|---|---|---|---|---|---|
| `.dev-env/releases/PAOS-AI-Gallery-v0.5.1.apk` | `:android:apps:gallery:assembleDebug` (clean) | `com.paos.gallery` | `0.5.1` (`versionCode=6`) | `73M` | `07f6c4fd292d62e7f697bbbde79360490c051796e544a31f76d0f59dd0bd1210` | `c1bbd5ad...94ef7df` (`CN=PAOS Dev FirstParty`) | `LEGACY_INVALIDATED`, `questionHash`, `AlbumUndoConflictException`, `resultRevision`, `list_albums`, `manage_album`, `update_album_photos`, `undo_album_change` |
| `.dev-env/releases/PAOS-Phone-Agent-v0.5.2.apk` | `:android:phone-agent:assembleDebug` (clean) | `com.paos.phoneagent` | `0.5.2` (`versionCode=24`) | `59M` | `813f51ff8de76a3001f159d0b3ec706c55ef9ba628d88f1c55237a8b47a0cd42` | `c1bbd5ad...94ef7df` (`CN=PAOS Dev FirstParty`) | `VISION_SOURCE_METADATA_MISSING`, `AMBIGUOUS_VISION_ITEM_CONFIRMATION_REQUIRED`, `VISION_SOURCE_INVALIDATED`, `preDispatchGuard`, `resolvedConflictValue`, `gallery.manage_album` |

- **AI Gallery Least-Privilege Permissions (`aapt2 dump permissions`)**: `INTERNET`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE (maxSdkVersion=32)` only — zero `CAMERA`, `RECORD_AUDIO`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility permissions.
- **AI Camera Freeze Check**: `git status --short android/apps/camera/` is empty (`0` changes).
- **AI Gallery Freeze Notice**: Feature development for PAOS AI Gallery is now **frozen at `v0.5.1`** (no `0.6` planned; bugfix-only maintenance moving forward).

---

## 4. Pending External Validation Items (Honestly Marked `PENDING`)

1. **Live External Cloud Assistant & Multimodal LLM Joint Runs — `PENDING`**: Requires user-supplied live cloud API credentials (`Base URL` / `API Key` / models). Not fabricated with mock substitutes.
2. **Xiaomi 15 Pro (`HyperOS 4.0.5.0`) Physical-Device Acceptance — `PENDING`**: Requires explicit user authorization and USB device connection to install `PAOS-AI-Gallery-v0.5.1.apk` + `PAOS-Phone-Agent-v0.5.2.apk` and run real natural-language search, multi-photo understanding, virtual album organization, cross-APP collaboration, and undo verification on device.
