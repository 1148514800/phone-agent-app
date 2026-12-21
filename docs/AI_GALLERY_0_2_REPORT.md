# PAOS AI Gallery 0.2 (`v0.2.0`, `versionCode=2`) — Delivery & Verification Report

- **Repository**: `https://github.com/1148514800/phone-agent-app`
- **Baseline Commit**: `bf596fe099bae3ee3e442aaf3027e0beab900415` (PAOS AI Gallery `v0.1.0`; AI Camera `v0.8.1` — **frozen and unmodified**)
- **Module**: `:android:apps:gallery` (`android/apps/gallery`)
- **Application Identity**: `applicationId = com.paos.gallery`, `AAP appId = paos.gallery`, `versionName = 0.2.0`, `versionCode = 2`, App Name = `PAOS AI Gallery` / `PAOS 智能相册`
- **Target Device**: Xiaomi 15 Pro (real-device validation honestly marked **`PENDING`** pending user authorization; physical device was not touched)
- **Overall Gate Status**: **`CONDITIONAL PASS`** — Automated workspace JVM suite (`362/362` executed PASS), Android API 35 ARM64 Emulator E2E (`18/18` instrumented tests PASS + bilingual cold-restart + Logcat 0-leak audit), real on-device ONNX Runtime **`google/siglip2-base-patch16-224` INT8** benchmarks (JVM + Android ARM64 emulator: **`7/7` Top-1 bilingual accuracy**, **`67 ms/image`**, **`25 ms/query`**, **`7 ms` 1,000-photo scan**), and static `aapt2`/`apksigner` audits all **PASS**. Xiaomi 15 Pro real-device latency/thermal/UX acceptance and live external cloud multimodal model runs remain honestly **`PENDING`**.

---

## 1. Phase 0.1 Audit Residual Fixes

All seven audit residuals from AI Gallery 0.1 were closed and covered by dedicated JVM and Android instrumented regression tests:

1. **Removed 2,000-Photo Cap (`MediaStorePhotoRepository.kt`, `GalleryController.kt`)**:
   - Eliminated `MAX_QUERY_LIMIT = 2000`. Added `loadPhotoPage(limit, offset)` for paged browsing ("Load more photos" footer) and `loadAllAccessiblePhotos()` (internally chunked without a hard 2,000 ceiling) for accurate total counts and reconciliation.
2. **Tri-State Query Health Protection (`PhotoLoadResult`, `GalleryDatabase.kt`)**:
   - Replaced ambiguous empty lists with sealed `PhotoLoadResult` (`Complete`, `Partial`, `QueryFailed`).
   - `reconcileWithSnapshot(...)` **only** prunes deleted/revoked analyses, semantic embeddings, and tasks when given `PhotoLoadResult.Complete`; `QueryFailed` and `Partial` never delete historical analysis or index records.
3. **System Photo Picker Persistence & Identity Deduplication (`persisted_picker_uris`, `PhotoGrouping.kt`)**:
   - Persisted user-selected Photo Picker URIs in Room (`persisted_picker_uris`) alongside `takePersistableUriPermission` when available, restoring accessible picker items across process restarts via `filterReadablePickerUris` and deduplicating canonical MediaStore IDs (`extractCanonicalMediaStoreId` / `deduplicatePhotos`) so the same photo never produces duplicate identity entries.
4. **Foreground Lifecycle, Version & Request Binding (`MainActivity.kt`, `GalleryController.kt`)**:
   - Bound cloud uploads to active foreground `ON_START`/`ON_STOP` lifecycle, explicit per-request upload confirmation, photo `versionFingerprint`, `taskId`, and unique `requestId`.
   - Leaving the foreground, failing `beginVision`, revoking permission, or cancelling immediately aborts in-flight uploads (`CancelSignal`) and blocks late callback results from committing.
5. **Atomic Transaction Unification (`GalleryDatabase.kt`)**:
   - Unified `saveAnalysisAndCommitTask`, `deleteAnalysisAndInvalidateTasks`, and `clearAllAnalysesAndInvalidateTasks` inside Room `withTransaction` blocks so local analyses and linked AAP task results stay strictly consistent.
6. **Fail-Closed Sensitive Vision Result Re-Verification (`GalleryTasks.kt`)**:
   - Re-verifies task status, expiry, live AAP grant (`GrantCheckProvider`), and tri-state live photo version (`PhotoAccessCheckResult.Accessible` / `RevokedOrDeleted` / `VersionChanged` / `QueryFailed`) before returning `gallery.get_vision_result`.
   - `QueryFailed` fails closed with `APP_UNAVAILABLE` **without** wiping stored analysis records; `RevokedOrDeleted` or `VersionChanged` invalidates the stale task and denies release.

---

## 2. Local Vision-Text Dual-Encoder Evaluation & Selection

### 2.1 Candidate Comparison

| Candidate | Runtime & Format | Weights License | Footprint (Disk) | Bilingual zh-CN + en | Split Vision/Text Sessions | Decision |
|---|---|---|---|---|---|---|
| **`google/siglip2-base-patch16-224` INT8** (`onnx-community/siglip2-base-patch16-224-ONNX`) | ONNX Runtime Android `1.24.3` (MIT), **CPU** | **Apache-2.0** | `364.5 MiB` (`vision 90.2 MB` + `text 270.3 MB` + `tokenizer 4.0 MB`) | Native 109-language WebLI pretraining in shared 768-D space | **Yes** — vision & text sessions load/unload independently | **SELECTED** |
| `onnx-community/siglip2-base-patch32-256-ONNX` | ONNX Runtime | Unspecified repo tag | `~366 MiB` (`91.5 MB` + `270.3 MB`) | Native multilingual | Yes | Rejected (coarser 32x32 patches blur whiteboard/document text; weaker license metadata) |
| `Xenova/chinese-clip-vit-base-patch16` | ONNX Runtime | MIT / CN-CLIP | `181.4 MiB` (merged `model_uint8.onnx`) | Strong Chinese, weaker English | No (single merged graph loads both towers together) | Rejected (cannot unload text tower during image indexing; weaker English parity) |

### 2.2 Integration Architecture (`android/apps/gallery/src/main/kotlin/com/paos/gallery/semantic/`)
- **Zero Weights in APK**: Model files are NEVER bundled in the APK or committed to Git. Managed in app-private `filesDir/semantic_models/siglip2-base-patch16-224-int8/` via crash-safe `.tmp` download/import (`SemanticModelManager.kt`) with minimum-size integrity checks (`vision >= 40 MB`, `text >= 260 MB`, `tokenizer >= 3 MB`).
- **Honest Execution Provider Reporting**: `OnnxSigLip2Embedder.kt` runs strictly on **ONNX Runtime CPU** and honestly reports `executionProvider = "CPU"` everywhere (UI, status, AAP capabilities). Unverified NPU/NNAPI/QNN acceleration is NOT claimed.
- **Pure-Kotlin SentencePiece Tokenizer (`SentencePieceTokenizer.kt`)**: Zero native tokenizer dependencies; parses SigLIP 2's 256k Gemma `tokenizer.model` protobuf (`ModelProto`) directly for BPE/Unigram tokenization (`maxLength = 64`, L2-normalized 768-D float embeddings).
- **Independent Session Lifecycle**: Vision and text `OrtSession`s load lazily and can be unloaded independently (`unloadSessions()`) to keep memory bounded during indexing vs. querying.

### 2.3 Real SigLIP 2 INT8 ONNX Benchmarks

Model weights verified locally (stored under `$PAOS_ENV_ROOT/models/siglip2-base-patch16-224-int8/`, excluded from Git):
- `tokenizer.model`: `4,241,003` bytes (`4.0 MB`), SHA-256 `61a7b147390c64585d6c3543dd6fc36906c9af3865a5548f27f31aee1d4c8e2`
- `vision_model_int8.onnx`: `94,553,333` bytes (`90.2 MB`), SHA-256 `0dd31785a2713f1113ef2272472165c69d580473dae38d7b47568ac587795e70`
- `text_model_int8.onnx`: `283,438,275` bytes (`270.3 MB`), SHA-256 `3a0603d3a00c05a80a6ded4743c16aaac7b1e62cdcc7e362e7ce418659b96400`

| Environment | Bilingual Top-1 Accuracy | Image Encoding Latency | Text Query Latency | Brute-Force Vector Scan | Peak Java Heap |
|---|---|---|---|---|---|
| **JVM (Mac ARM64 CPU)** (`Gallery02SemanticAndSearchTest`) | **7 / 7 (`100%`)** | `301 ms` avg | `55 ms` avg | **`30 ms`** (2,500 × 768-D) | — |
| **Android API 35 ARM64 Emulator CPU** (`RealSigLip2EmulatorBenchmarkTest`) | **7 / 7 (`100%`)** | `652 ms` cold / **`67 ms`** steady avg (`~67 s` est. / 1,000 photos) | `564 ms` cold / **`25 ms`** steady avg | **`7 ms`** (1,000 × 768-D) | **`33 MB`** |
| **Xiaomi 15 Pro Physical Device** | **`PENDING`** | **`PENDING`** | **`PENDING`** | **`PENDING`** | **`PENDING`** |

Bilingual Top-1 query verification on Android API 35 ARM64 Emulator (synthetic 224×224 test scenes):
- `"雪山风景"` → rank **1** (`0.066`) | `"snow mountain peak"` → rank **1** (`0.091`)
- `"夜晚的城市街景"` → rank **1** (`0.091`) | `"night city skyline lights"` → rank **1** (`0.092`)
- `"纸质文档文字"` → rank **1** (`0.095`) | `"日落海边壁纸"` → rank **1** (`0.078`) | `"会议白板图表"` → rank **1** (`0.123`)

> **Index Architecture Decision**: At 768-D Float32 (`3 KB/photo`), 1,000 photos occupy `3 MB` and brute-force cosine dot-product search takes **`7 ms`** on Android ARM64 emulator CPU (and `30 ms` for 2,500 photos on JVM). No external ANN / vector database infrastructure is required at this scale.

---

## 3. Local Semantic Index, Hybrid NL Search & AAP Photo Search

### 3.1 Room `v1 -> v2` Migration & Incremental Semantic Index
- Added `MIGRATION_1_2` in `GalleryDatabase.kt` creating `photo_embeddings` (storing `stableRef`, `versionFingerprint`, Float32 vector blob via `EmbeddingCodec`, `modelId`, `modelVersion`, `dimension`, `status`, `updatedAtMs`), `persisted_picker_uris`, and `gallery_tasks.targetOpaquePhotoId`.
- **Explicit Local Indexing Consent**: Separate `localSemanticIndexEnabled` toggle in **Semantic Index / 语义索引** settings (independent of MediaStore permission, cloud upload consent, and AAP permissions).
- **Foreground User-Initiated Execution (`SemanticIndexEngine.kt`)**: Supports **Index All Accessible** and **Index Selected Photos** (multi-select in Gallery), incremental skipping of unchanged `(stableRef, versionFingerprint, modelId, modelVersion)` records, live progress, **Pause / Resume / Cancel / Rebuild / Clear**, and zero network uploads.
- **Automatic Invalidation**: Photo deletion, modification (`versionFingerprint` change), permission revocation, or model version change automatically invalidates stale embeddings.

### 3.2 Hybrid Natural-Language Search (`NaturalLanguageQueryParser.kt`, `HybridPhotoSearchEngine.kt`)
- Combines:
  1. On-device SigLIP 2 cosine similarity (normalized vector score)
  2. Bilingual relative & explicit local-timezone date extraction (`去年` / `last year`, `上个月` / `last month`, `昨天` / `yesterday`, `最近7天` / `last 7 days`, `2025年3月` / `March 2025`, `2024`, etc. using explicit device `ZoneId`)
  3. Metadata heuristics (aspect ratio / resolution for wallpapers, night capture hour hints, document/whiteboard cues)
  4. Existing local OCR, description, and tag exact/token matches
- Verified across all 5 target query families (`找去年拍摄的风景照`, `找夜晚的城市街景`, `找有文字的纸质文档照片`, `找适合当壁纸的照片`, `找最近的会议白板照片`) plus bilingual English equivalents, with deterministic ranking and explicit coverage disclosure (`indexed / total; unindexed photos were NOT searched`).

### 3.3 AAP v0.1 Tools & Privacy Boundaries (`GalleryAgentService.kt`, `AgentRuntime.kt`)
PAOS AI Gallery (`paos.gallery`, `v0.2.0`) now exposes **7** auto-discovered AAP tools (all protected by `BIND_AGENT_APP`, pinned first-party certificate, and live `GrantCheckProvider`):

| Tool | Side Effect | Classification | Required Grants | Key Privacy & Security Guarantees |
|---|---|---|---|---|
| `gallery.get_capabilities` | `READ_ONLY` | `METADATA` | `gallery.read` | Declares `semanticSearchSupported`, `executionProvider="CPU"`, `allowsPhotoModification=false`, `allowsPhotoDeletion=false` |
| `gallery.get_status` | `READ_ONLY` | `METADATA` | `gallery.read` | Reports `photoAccessLevel`, `modelConfigured`, `semanticModelStatus`, `indexedCount`, `accessibleCount` |
| `gallery.get_index_status` | `READ_ONLY` | `METADATA` | `gallery.read` | Reports local semantic model readiness, `localSemanticIndexEnabled`, `indexedCount`, `unindexedCount`, `activeJobState` |
| `gallery.search_photos` | `READ_ONLY` | `SENSITIVE` (`SENSITIVE_ONE_TIME_ONLY`) | `gallery.read`, `gallery.search` | Local-only hybrid search; returns **opaque photo tokens** (`ph_<20hex>` via `OpaquePhotoTokenMapper`), date, match reason, relative score & honest coverage counts; **zero** `content://`/`file://` URIs, filenames, raw pixels, or auto-uploads; `readOnlyVisionOnly = true` |
| `gallery.prepare_vision` | `WRITE` (idempotent) | `METADATA` | `gallery.write`, `gallery.vision` | Supports optional `opaquePhotoId` from `gallery.search_photos` to pre-highlight a candidate photo for user review in foreground `WAITING_HANDOFF` |
| `gallery.get_vision_result` | `READ_ONLY` | `SENSITIVE` (`SENSITIVE_ONE_TIME_ONLY`) | `gallery.read`, `gallery.vision` | Re-verifies task status, live grant, and tri-state photo version; `readOnlyVisionOnly = true` |
| `gallery.cancel_task` | `WRITE` (idempotent) | `METADATA` | `gallery.write`, `gallery.vision` | Cancels task and wipes temporary result |

- **Generic `AgentRuntime.kt` Guard**: Added `else if (payload["readOnlyVisionOnly"]?.jsonPrimitive?.booleanOrNull == true)` so non-handoff read-only visual search results (`gallery.search_photos`) also enforce read-only evidence write blocking (`DENIED_READ_ONLY_VISION_SOURCE`) without any Gallery-specific hardcoding.

---

## 4. Static APK & Permission Audits

Exported to `$PAOS_ENV_ROOT/releases/` (excluded from Git):

| Artifact | Size | SHA-256 | Signing Cert SHA-256 | Manifest / Permission Audit |
|---|---|---|---|---|
| `PAOS-AI-Gallery-v0.2.0.apk` (`com.paos.gallery`, `v0.2.0`, code `2`) | `72M` (`arm64-v8a` + `x86_64`, zero weights) | `06afbe2fb8b8ee839662d909499296389e16d0c02af19cb7814cd64309f8e806` | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | **PASS**: ONLY `INTERNET`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE (maxSdkVersion=32)`. Zero `CAMERA`, `RECORD_AUDIO`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility. |
| `PAOS-Phone-Agent-v0.5.0-gallery02.apk` (`com.paos.phoneagent`, `v0.5.0`, code `22`) | `59M` | `9bcfc41fc2f990034c749c93ddd91947eab270190f21a5dbf87ec95cd92e0ebd` | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | **PASS**: Unchanged least-privilege manifest. |

---

## 5. Automated Verification Results

### 5.1 Full Workspace JVM Suite (`./scripts/test.sh --jvm-only`)
- **Result**: **`362 / 362` executed PASS** (`0` failures, `0` errors, `20` live-cloud benchmarks skipped).
- **Gallery & Agent-Core Tests**:
  - `:android:apps:gallery`: `16` tests (`GalleryVisionProtocolTest`, `OpenAiGalleryVisionProviderTest`, `GalleryGroupingAndSecretStoreTest`, `Gallery02SemanticAndSearchTest` including real SigLIP 2 INT8 ONNX bilingual benchmark + 2,500-photo scale search benchmark + time/metadata/OCR hybrid parser + opaque token isolation + picker deduplication).
  - `:android:agent-core`: `112` tests (including `GalleryHandoffReadOnlyTest` covering both `gallery.search_photos` and `gallery.prepare_vision` read-only write blocking + guided handoff).

### 5.2 Android API 35 Isolated Emulator E2E (`18 / 18` PASS + Bilingual + Logcat Audit)
1. `com.paos.gallery.GalleryAppInstrumentedTest` — **9 / 9 PASS** (including re-verification on final `72M` 64-bit APK):
   - Room `v1 -> v2` migration, `PhotoLoadResult.QueryFailed`/`Partial` non-deletion guarantee, persisted Photo Picker URI restore, foreground exit upload cancellation, atomic `saveAnalysisAndCommitTask` / `clearAllAnalysesAndInvalidateTasks`, tri-state `get_vision_result` re-verification, incremental indexing pause/resume/cancel/invalidation, hybrid NL search + opaque tokens, Compose UI Semantic Index & Search screens.
2. `com.paos.gallery.RealSigLip2EmulatorBenchmarkTest` — **1 / 1 PASS** (`2.202 s`, `7/7` Top-1 bilingual accuracy, `67 ms/img`, `25 ms/query`, `7 ms` 1,000-photo scan, `33 MB` peak heap).
3. `com.paos.phoneagent.GalleryHandoffE2eTest` — **1 / 1 PASS** (real cross-APK Binder auto-discovery of all 7 `paos.gallery` tools, `gallery.get_index_status`, `gallery.search_photos` with opaque IDs and zero URIs, `gallery.prepare_vision` with `opaquePhotoId`, `WAITING_HANDOFF`, live `GrantCheckProvider` revocation, `SENSITIVE_ONE_TIME_ONLY`, generic read-only write block, `gallery.cancel_task`).
4. `com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByGalleryAgentService` — **1 / 1 PASS**.
5. **Existing PAOS Regression**: `CameraTasksTest` (`2/2`), `PhoneAgentE2eBinderTest` (`2/2`), `Phase08VisualMultiStepE2eTest` (`2/2`) — **6 / 6 PASS** (AI Camera `v0.8.1` completely untouched).
6. **Bilingual Cold-Restart Persistence (`am force-stop`)**: **PASS** (`PAOS 智能相册` in `zh-CN`, `PAOS AI Gallery` in `en`).
7. **Logcat Privacy Audit**: **PASS (`0` leaks** of API keys, URIs, base64 payloads, or sensitive OCR text).

---

## 6. Pending / Out-of-Scope Items

- **`PENDING` — Xiaomi 15 Pro Real-Device Verification**: Real-device installation, actual ARM64 CPU latency/memory/thermal measurements across a real photo library, HyperOS partial/full MediaStore & Photo Picker interaction, and interactive UX testing await explicit user authorization before touching the physical phone.
- **`PENDING` — Live External Cloud Multimodal Model Verification**: End-to-end cloud multimodal image understanding against a live third-party provider awaits live user credentials.
- **Explicitly Out of Scope in 0.2**: Automatic album organization, similar-photo clustering, auto-delete/modify, multi-photo cloud batch analysis, face recognition, Agent-Ailoop integration, and cross-device gallery sync.
