# PAOS AI Gallery 0.4 — Multi-Photo Comprehensive Understanding & Cross-APP Collaboration Report

- **Milestone**: PAOS AI Gallery `0.4` (`versionName = "0.4.0"`, `versionCode = 4`, `applicationId = "com.paos.gallery"`, AAP `appId = "paos.gallery"`)
- **Baseline Commit**: `5f198879ad0ed5c2e53e6a2e56fca0ad3f45454b` (PAOS AI Gallery 0.3 `v0.3.0`)
- **AI Camera Status**: **Frozen at `v0.8.1`** (zero modifications in `android/apps/camera/`)
- **Overall Gate Status**: **`CONDITIONAL PASS`** — All automated JVM tests (**379 / 379 executed PASS**, 0 failures, 20 live-cloud tests skipped), Android API 35 ARM64 Emulator E2E tests (**24 / 24 executed PASS**, including 4-APK real Binder collaboration `Phone Agent <-> AI Gallery <-> Notes / Todo / Calendar`), APK static audits (`aapt2` / `apksigner`), and Logcat zero-leak scans passed 100%. Live external cloud multimodal API runs and Xiaomi 15 Pro real-device interactive validation remain honestly **`PENDING`** awaiting user authorization and live API credentials.

---

## 1. Closure of All 7 Gallery 0.3 Audit Residuals

| # | Audit Finding (0.3) | Fix Implemented in 0.4 | Verification |
|---|---|---|---|
| 1 | Near-duplicate Union-Find transitive chaining (`A~B, B~C` merging `A` and `C` when `A!~C`) | Upgraded `partitionByRepresentativeConsistency` in `PhotoClusteringAndDuplicateEngine.kt` to enforce full pairwise clique consistency (`members.all { isNearDuplicatePair(...) }`) inside every `NEAR_DUPLICATE` cluster. | `Gallery04MultiVisionAndAuditTest.auditFix1` PASS |
| 2 | Exact-duplicate copies excluded from Tier 2 could miss compressed near-duplicate siblings or double count | Preserved only the single best representative (`exactDuplicateRepIndices`) of each `EXACT_DUPLICATE` group as eligible for Tier 2 `NEAR_DUPLICATE` linking while excluding non-rep copies. | `Gallery04MultiVisionAndAuditTest.auditFix2` PASS |
| 3 | MediaStore `ORDER BY` vs keyset `WHERE` cursor drift when EXIF `DATE_TAKEN` is NULL | Aligned both SQL `ORDER BY` and keyset cursor strictly on non-null `(DATE_MODIFIED DESC, _ID DESC)` in `MediaStorePhotoRepository.kt`; non-complete snapshots never prune stored records. | `GalleryAppInstrumentedTest` & `MediaStorePhotoRepository` |
| 4 | On-demand image encoding (`findSimilarToPhoto`) and organize writes lacked full epoch/version/consent guards | Guarded on-demand encoding and organize visual/cluster commits in `GalleryController.kt` with captured `indexEpoch`, `clusterEpoch`, active `(modelId, modelVersion)`, `checkPhotoVersion == ACCESSIBLE_MATCH`, foreground state, and `isLocalSemanticIndexEnabled()`. | `GalleryAppInstrumentedTest.test16` PASS |
| 5 | Disabling local semantic index permission could allow in-flight writes to land | Added `GalleryAnalysisRepository.bumpIndexAndClusterEpochs()` called immediately in `GalleryController.setLocalSemanticIndexEnabled(false)`. | `GalleryAppInstrumentedTest.test16` PASS |
| 6 | Changing user-selected best photo inside a duplicate group left static `reclaimableBytes` stale | Recomputed `reclaimableBytes` dynamically in `GalleryAnalysisRepository.listPersistedClusterGroups` from live valid members minus `activeBestRef` (`userSelectedBestRef ?: recommendedBestRef`). | `GalleryAppInstrumentedTest.test16` (`250KB -> 900KB`) PASS |
| 7 | High-density buckets, large bursts (>30 shots), and uncategorized photos re-processed repeatedly | Added deterministic stride representative sampling (`DENSE_BUCKET_SAMPLE_CAP = 24`), chronological chunk splitting for bursts > `MAX_GROUP_SIZE` (30), and persisted `UNCATEGORIZED_MARKER_ID = "__uncategorized__"` sentinel ignored by `SmartCategoryEngine.resolveEffectiveCategoriesByPhoto`. | `Gallery04MultiVisionAndAuditTest.auditFix7` PASS |

---

## 2. Generic Visual Write Security Hardening (`agent-core`, Section 7)

Before enabling authorized cross-APP writes from multi-photo vision tasks, generic visual write protection in `:android:agent-core` (`AutonomousModels.kt`, `ClarificationMatcher.kt`, `AutonomousTaskOrchestrator.kt`, `AgentRuntime.kt`) was hardened with zero Gallery-specific hardcoding:

1. **Read-Only Discovery vs. Write-Authorized Handoff Separation**: `gallery.search_photos`, `gallery.find_similar`, `gallery.get_categories`, and `gallery.get_duplicate_groups` remain strictly `readOnlyVisionOnly = true`. Read-only discovery sources alone ALWAYS block downstream business writes (`DENIED_READ_ONLY_VISION_SOURCE`), while an explicitly user-confirmed handoff with `allowCrossAppWrites = true` emits `readOnlyVisionOnly = false` to allow downstream writes subject to all guards below.
2. **Per-Item / Per-Object Confirmation Isolation**: Added privacy-safe `VisionEvidenceItemRef` (zero raw prose) and `targetItemKey` on `PendingClarificationRef` & `UserClarificationEntry`. `AgentRuntime.matchWriteToEvidenceItem` prioritizes exact `(date + time)` matching over date-only items so confirming Meeting A / Photo 1 NEVER unlocks Meeting B / Photo 2, and a complete Todo date never masks a timed Calendar event.
3. **Negated / Ambiguous Clarification Rejection**: `ClarificationMatcher.NEGATION_OR_AMBIGUOUS_REGEX` rejects negated or hedged replies (`"不是2026年"`, `"不确定"`, `"maybe 10:00"`, `"not sure"`, `"不是的，不要保存"`) so they NEVER unlock pending fields or extract negated values; removed permissive length fallback on `FIELD_DETAILS`.
4. **Inter-Photo Conflict Protection (`CONFLICT_RESOLUTION_REQUIRED`)**: Any root `conflicts` or per-field `conflict: true` pauses downstream writes until explicitly resolved by the user.
5. **Pre-Write Live Expiry Check (`VISION_SOURCE_EXPIRED`)**: Expired vision sources (`now >= expiresAtMs`) fail closed with zero business writes.
6. **Mandatory Explicit User Approval & Zero Raw Sensitive Prose**: All vision-triggered writes ALWAYS carry `ApprovalRequest.requireExplicitApproval = true` (even in `FULL_AUTONOMOUS` mode) and require `SENSITIVE_ONE_TIME_ONLY` egress; raw OCR / vision prose never enters `VisionSourceRef` or checkpoints.

---

## 3. Multi-Photo Comprehensive Understanding, Room v4 & Backward-Compatible AAP

- **Protocol & Parser (`GalleryVisionProtocol.kt`)**: Added `MULTI_SYSTEM_PROMPT`, `SYNTHESIS_SYSTEM_PROMPT`, and fail-closed `parseMulti(...)` extracting `description`, `scene`, `objects`, `ocrText`, `tags`, `uncertainty`, `conflicts`, and source-attributed `fields` (`sourcePhotoIndex`, `sourceOpaqueId`, `conflict`), while preserving 100% single-photo `parse(...)` compatibility and rejecting URIs / Base64 / API keys.
- **Adaptive Execution Engine (`MultiPhotoVisionEngine.kt`)**:
  - Bounded caps: `MAX_PHOTOS = 8`, `MAX_TOTAL_UPLOAD_BYTES = 4.5 MB`, `MAX_MODEL_CALLS = 10`, `MAX_TASK_DURATION_MS = 180s`.
  - Uses `NATIVE_MULTI_IMAGE` for `2..4` photos under `2.2 MB` with automatic fallback to `BATCH_AND_SYNTHESIZE` on `>4` photos, oversized batches, HTTP `400/413/422`, partial-failure retries, or single-photo re-analysis.
  - **Zero Duplicate Uploads**: Persists per-photo JSON extractions in Room v4 (`multi_photo_task_items`, `MIGRATION_3_4`); retrying failed items or re-analyzing 1 photo skips all already-completed valid photos (`reusedCompletedPhotos`) and performs text-only synthesis.
  - **Duplicate Pre-Screen & Telemetry**: Non-destructively warns about exact duplicate files before upload (`MultiPhotoDuplicateWarning`) and records `latencyMs`, `uploadedBytes`, `modelCalls`, `totalTokens`, and `reusedPhotos`.
- **Backward-Compatible AAP Extension (`GalleryTasks.kt`, `GalleryAgentService.kt`)**:
  - `gallery.prepare_vision`: optional `candidateOpaquePhotoIds` (1..8), `maxPhotos` (1..8), `allowCrossAppWrites` (boolean, default `false`).
  - `gallery.get_vision_result`: verifies live access & version of **all** selected photos (any revoked/modified photo cancels & wipes the task; transient `QUERY_FAILED` fails closed without deleting history), returning optional `photoCount`, `strategy`, `sources`, `conflicts`, `telemetry`, and per-field provenance.
  - `gallery.get_capabilities`: advertises `multiPhotoUnderstanding = true`, `maxPhotosPerTask = 8`, `crossAppAuthorizedWrites = true`, `allowsPhotoModification = false`, `allowsPhotoDeletion = false`.
- **Multi-Photo UI & Bilingual Localization (`GalleryMultiVisionScreen.kt`, `zh-CN` / `en`)**:
  - Selection mode **AI Analyze / 多图 AI 分析** (up to 8 photos) alongside **Index Selected / 索引所选**.
  - Ordered photo cards (`#1..#N`) with **Move Up / Move Down / Remove / Per-photo Re-analyze**, duplicate warning card, explicit upload confirmation dialog (photo count, estimated KB, model endpoint, cross-APP notice), live progress & **Cancel**, **Retry Failed Only**, conflict banner, tappable **`Photo #k`** source-jump chips, telemetry footer, and **Return to Phone Agent**.

---

## 4. Verification Results

### 4.1 JVM & Module Unit Tests (`./scripts/test.sh --jvm-only`)
- **Result**: **`379 / 379` executed PASS**, `0` failures, `20` live-external-credential tests skipped (`399` total).
- Key new suites:
  - `Gallery04VisualSecurityAndCrossAppTest` (`:android:agent-core`): **4 / 4 PASS** (negation/hedging rejection, read-only search write block, per-item confirmation isolation + inter-photo conflict + expiry block, and all 5 cross-APP scenarios writing to Notes + Todo + Calendar under mandatory explicit approval & zero sensitive checkpoint leakage).
  - `Gallery04MultiVisionAndAuditTest` (`:android:apps:gallery`): **6 / 6 PASS** (Audit Fixes #1, #2, #7, `parseMulti`, native -> batch fallback on HTTP 413 + partial retry + single-photo re-analysis, caps/duplicate pre-screen + real loopback HTTP multi-image provider).

### 4.2 Android API 35 ARM64 Emulator E2E (`emulator-5560`, `paos_api35_arm64_v8a_df5d888d`)
- **`GalleryAppInstrumentedTest`**: **`16 / 16 PASS`** (`12.32s`) — including `test14` (real SQLite Room `v3 -> v4` migration), `test15` (multi-photo reorder, partial failure, safe retry skipping completed photos, single-photo re-analysis version bump, live revocation wiping task), and `test16` (dynamic `reclaimableBytes` on user best-photo change & consent-disable epoch guards).
- **`GalleryHandoffE2eTest`**: **`2 / 2 PASS`** (`1.56s`) — including `realBinderMultiPhotoHandoffCrossAppWritesToNotesTodoAndCalendar` executing real 4-APK Binder IPC across **Phone Agent <-> PAOS AI Gallery <-> PAOS Notes <-> PAOS Todo <-> PAOS Calendar** with `SENSITIVE_ONE_TIME_ONLY`, mandatory `requireExplicitApproval`, and post-test cleanup.
- **Regressions**: `CameraTasksTest` (**2 / 2 PASS**, frozen v0.8.1), `PhoneAgentE2eBinderTest` (**2 / 2 PASS**), `Phase08VisualMultiStepE2eTest` (**2 / 2 PASS**).
- **Cold-Restart Launch & Logcat Audit**: `com.paos.gallery` WARM `385ms` / COLD `795ms` OK; **`0`** leaked secrets/vision tokens in Logcat.

### 4.3 Exported APKs & Static Audits (`.dev-env/releases/`, excluded from Git)
- `PAOS-AI-Gallery-v0.4.0.apk`: `73 MB`, `versionCode=4`, `versionName=0.4.0`, `minSdk=26`, `targetSdk=35`, SHA-256 `ae266e1774370869f45bd03eb9fbdebba1009509d94a4dd080f2f42659a880f8`, signed by `CN=PAOS Dev FirstParty` (`c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df`). Permissions strictly minimal: `INTERNET`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE (maxSdkVersion=32)`.
- `PAOS-Phone-Agent-v0.5.0-gallery04.apk`: `59 MB`, SHA-256 `9bcfc41fc2f990034c749c93ddd91947eab270190f21a5dbf87ec95cd92e0ebd`, signed by identical first-party cert.

### 4.4 Pending Live Validations (Honestly Tracked)
- **`PENDING`**: Real external cloud multimodal LLM + assistant LLM joint execution (requires live API credentials).
- **`PENDING`**: Xiaomi 15 Pro (`HyperOS 4.0.5.0`) physical device installation and interactive 5-scenario validation (requires explicit user device authorization).
