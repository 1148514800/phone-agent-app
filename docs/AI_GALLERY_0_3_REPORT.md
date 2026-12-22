# PAOS AI Gallery 0.3 (`v0.3.0`, `versionCode=3`) — Delivery & Verification Report

- **Repository**: `https://github.com/1148514800/phone-agent-app`
- **Baseline Commit**: `a70675b86536e80f4ee08e2c2dd2efcc40f99638` (PAOS AI Gallery `v0.2.0`; AI Camera `v0.8.1` — **frozen and unmodified**)
- **Module**: `:android:apps:gallery` (`android/apps/gallery`)
- **Application Identity**: `applicationId = com.paos.gallery`, `AAP appId = paos.gallery`, `versionName = 0.3.0`, `versionCode = 3`, App Name = `PAOS AI Gallery` / `PAOS 智能相册`
- **Target Device**: Xiaomi 15 Pro (real-device performance/thermal/UX validation honestly marked **`PENDING`** awaiting explicit user authorization; physical device was not touched)
- **Overall Gate Status**: **`CONDITIONAL PASS`** — Automated workspace JVM suite (`369/369` executed PASS), Android API 35 ARM64 Emulator E2E (`22/22` instrumented tests PASS + bilingual cold-restart + Logcat 0-leak audit), real ONNX Runtime SigLIP 2 INT8 benchmarks on **real CC0 photographs** (JVM: **`18/18` 100% classification**, **`6/6` Top-3 image-to-image**, **`1.00 / 1.00` duplicate Precision/Recall**, **`363 ms` 10k clustering**; Android API 35 ARM64: **`73 ms/img`**, **`12/14` real-photo classification**, **`537 ms` 10k clustering**, **`37 ms` 10k image search**, **`65 MB` Java / `295 MB` Native / `472 MB` Total PSS**), and static `aapt2`/`apksigner` audits all **PASS**. Xiaomi 15 Pro real-device testing and live external cloud multimodal model verification remain honestly **`PENDING`**.

---

## 1. Phase 0.2 Audit Residual Fixes

All eight 0.2 audit residuals were fixed and verified with dedicated JVM & Android regression tests:

1. **Direct Opening Beyond Browsing Page 1 (`GalleryController.kt`)**:
   - Stored `selectedPhotoItem: PhotoItem?` directly in `GalleryUiState` and added `openPhotoByOpaqueIdSuspend(...)` resolving across the full accessible gallery rather than `loadedPhotos` (page 1 = 180 items). Verified in `GalleryAppInstrumentedTest.test10` with 250 photos opening photo `#240` directly via both search and AAP `opaquePhotoId`.
2. **Photo Picker Independent Grants, Canonical MediaStore ID & Version Checks (`MediaStorePhotoRepository.kt`)**:
   - Removed non-deterministic `System.currentTimeMillis()` fallback in `resolvePickerUri` (reads `DATE_TAKEN`, falls back to `DATE_MODIFIED * 1000L`, else `0L`).
   - Stripped URI query/fragment before matching canonical MediaStore IDs (`extractCanonicalMediaStoreId`).
   - Updated `checkPhotoVersion` so `ms:<id>` checks persisted Photo Picker grants when MediaStore access is `DENIED` or `PARTIAL_ACCESS`, and updated `filterReadablePickerUris` to remove only genuine `SecurityException`/`FileNotFoundException` revocations without wiping URIs on transient errors.
3. **Keyset Pagination & Snapshot Consistency (`MediaStorePhotoRepository.kt`, `GalleryController.kt`)**:
   - Replaced drifting `OFFSET` loops with deterministic `PhotoPageCursor(lastDateTakenMs, lastDateModifiedSec, lastMediaId)` SQL keyset pagination + deduplication in `queryAllMediaStorePhotosPaged` and `loadPhotoPage(..., cursor)`.
   - Reconciliation continues to prune records **only** on `PhotoLoadResult.Complete`, never on `Partial` or `QueryFailed`.
4. **Pinned Model Revision, Full SHA-256 Verification & Atomic Bundle Swap (`SemanticModelManager.kt`)**:
   - Pinned Hugging Face commit `dedd1e35000301332db9d8d769b3c0f9d5af72ad` (`onnx-community/siglip2-base-patch16-224-ONNX`, Apache-2.0) and pinned exact SHA-256 digests for all 3 files:
     - `tokenizer.model`: `61a7b147390c64585d6c3543dd6fc636906c9af3865a5548f27f31aee1d4c8e2`
     - `vision_model_int8.onnx`: `0dd31785a2713f1113ef2272472165c69d580473dae38d7b47568ac587795e70`
     - `text_model_int8.onnx`: `3a0603d3a00c05a80a6ded4743c16aaac7b1e62cdcc7e362e7ce418659b96400`
   - Stages the entire 3-file bundle into an isolated staging directory, verifies all 3 SHA-256 checksums, commits the active pointer atomically via `SharedPreferences.commit()`, and cleans up superseded bundles only after commit succeeds.
5. **Session Release & Index Invalidation on Weight/Tokenizer/Preprocess Drift (`LocalSemanticEmbedder.kt`, `GalleryDatabase.kt`)**:
   - Computes composite `modelVersion = "1.0:<bundleHash>:pp<PREPROCESS_VERSION>"`. Whenever the bundle directory or version changes, `OnnxSigLip2Embedder` automatically closes old vision/text `OrtSession`s & tokenizer, clears cached category prototypes, and invalidates embeddings, auto-categories, and cluster groups bound to old versions.
6. **Foreground-Only Local Indexing (`GalleryController.kt`, `SemanticIndexEngine.kt`)**:
   - `onForegroundStopped()` immediately pauses active local indexing (`semanticIndexEngine.pauseForBackground()`) and organization scans (`pauseOrganizeScan()`), in addition to aborting in-flight cloud uploads.
   - `onForegroundStarted(trustedRequestedTaskId)` claims handoff tasks immediately before asynchronous gallery refresh so foreground confirmations always bind reliably to active assistant tasks.
7. **Atomic Pre-Commit Verification & Clear-Epoch Guards (`GalleryDatabase.kt`, `SemanticIndexEngine.kt`, `GalleryController.kt`)**:
   - Added monotonic `analysisEpoch`, `indexEpoch`, and `clusterEpoch` verified **inside** Room `withTransaction` blocks along with live consent, foreground state, model version, and photo version so late callbacks after cancel/clear/revocation never re-write deleted records (`GalleryAppInstrumentedTest.test11`).
8. **Month Regex Fix (`10/11/12`), Exact Dates, Ranges & Pure-Date Search (`NaturalLanguageQueryParser.kt`, `HybridPhotoSearchEngine.kt`)**:
   - Fixed `(0?[1-9]|1[0-2])` alternation bug to `(1[0-2]|0?[1-9])(?:月|(?!\d))` so Oct/Nov/Dec parse accurately.
   - Added `YYYY-MM-DD`, `YYYY年MM月DD日`, Chinese/ISO date ranges, English month names (`December 2025`), explicit `invalidDateRange` detection (`start > end`), pure-date filtering (`isPureDateQuery = true` without bogus SigLIP text vectorization), and explicit `SearchNoMatchReason` (`EMPTY_GALLERY`, `NOT_INDEXED`, `INVALID_DATE_RANGE`, `NO_MATCHING_PHOTOS`).

---

## 2. Gallery 0.3 Features & Architecture (Room `v2 -> v3`)

- **Database Migration (`MIGRATION_2_3`, verified in `GalleryAppInstrumentedTest.test13`)**:
  - Added `photo_visual_features` (`dhash64`, `ahash64`, lazy `contentSha256`, sharpness/exposure/clipping/resolution/quality metrics), `photo_categories` (`AUTO` / `USER_ADDED` / `USER_REMOVED`), `photo_cluster_groups`, and `photo_cluster_members`.
- **Smart Photo Categorization (`SmartCategoryEngine.kt`)**:
  - Zero-shot multi-label local classification over existing SigLIP 2 embeddings across **11 virtual categories**: `landscape` (风景), `food` (美食), `animals` (动物), `architecture` (建筑), `city` (城市), `night` (夜景), `people_scene` (人物场景 — strictly scene-level, zero face recognition), `document` (文档), `whiteboard` (白板), `receipt` (票据), and `screenshot` (截图).
  - Ensembles 4 calibrated bilingual (EN + ZH) templates per category (44 prompts cached once per model version), applies calibrated per-category thresholds + minimum margin-over-median (`0.032`) so ambiguous/blank images stay honestly **Uncategorized**, runs incrementally, and preserves `USER_ADDED`/`USER_REMOVED` manual corrections across rescans and model upgrades. Never moves or modifies files.
- **Image-to-Image Search (`ImageSimilaritySearchEngine.kt`)**:
  - Reuses stored 768-D vector when reference photo is already indexed; encodes only that single reference photo locally on demand when explicitly triggered by the user in UI. Excludes the reference photo itself, supports optional time-range and category filters, reports honest coverage, and opens any result directly regardless of page.
- **Scalable Clustering, Strict 3-Tier Duplicate Detection & Local Quality Recommendation (`PerceptualHashAndQuality.kt`, `PhotoClusteringAndDuplicateEngine.kt`)**:
  - **Scalable `O(N log N)` Multi-Index Pipeline** (no `O(N^2)` all-pairs on 10,000 photos): Exact size buckets (lazy SHA-256 verification), 4×16-bit dHash LSH bands, temporal sliding window (±10 min / ±24 neighbors), and 4×14-bit random-hyperplane SimHash buckets over 768-D embeddings.
  - **Strict 3-Tier Duplicate Hierarchy**:
    1. `EXACT_DUPLICATE` (完全重复): Verified strictly by actual file content SHA-256 hash — NEVER by SigLIP 2 vector cosine alone.
    2. `NEAR_DUPLICATE` (近重复): Different bytes (recompressed/resized), matching dHash/aHash + SigLIP 2 cosine + aspect ratio.
    3. `BURST_SAME_SCENE` (同场景/连拍) vs `SEMANTIC_SIMILAR` (语义相似 — 非重复, `reclaimableBytes = 0`).
  - **Objective Multi-Factor Best-Photo Recommendation**: Combines center-weighted Laplacian sharpness (`42%`), exposure & clipping penalties (`34%`), bounded logarithmic resolution capped at 12 MP (`14%` — prevents blurry high-MP frames from winning on megapixels alone), and luma contrast (`10%`), displaying concise technical reasons without claiming subjective aesthetic judgment, with persistent manual user override (`setUserBestPhotoForGroup`).
- **AAP v0.1 Extension (`GalleryAgentService.kt` — 10 Auto-Discovered Tools)**:
  - Added `gallery.get_categories` (`READ_ONLY`, `METADATA`), `gallery.find_similar` (`READ_ONLY`, `SENSITIVE_ONE_TIME_ONLY`, `readOnlyVisionOnly = true`, opaque `ph_<20hex>` IDs only, existing index only), and `gallery.get_duplicate_groups` (`READ_ONLY`, `SENSITIVE_ONE_TIME_ONLY`, `readOnlyVisionOnly = true`, `allowsAutoDelete = false`, already-computed groups only), plus optional `categoryId` on `gallery.search_photos` and expanded `gallery.get_capabilities`.
- **Clean Bilingual UI (`GalleryOrganizeScreens.kt`, `GalleryScreens.kt`, `MainActivity.kt`)**:
  - Added clean 3-chip home navigation (**智能分类 / Categories**, **相似照片 / Similar**, **整理建议 / Cleanup**), **查找相似照片 / Find Similar** & **调整分类 / Edit Categories** in photo detail view, full `zh-CN` / `en` / `Follow System` localization, and zero debug clutter on Home.

---

## 3. Real-Photo & 10,000-Photo Benchmarks

Test dataset: 16 legitimate CC0 photographs (Unsplash/Picsum, staged locally under `$PAOS_ENV_ROOT/test-images/gallery03/`, excluded from Git) + 4 realistic high-detail document/whiteboard/receipt/screenshot images + real exact-copy, Q55 70%-scaled near-duplicate, and 86%-cropped burst variants.

| Benchmark & Environment | Metric | Measured Result |
|---|---|---|
| **JVM (Mac ARM64 CPU) — Real CC0 Photos + SigLIP 2 INT8** (`Gallery03OrganizeAndAuditTest`) | Zero-shot multi-label categorization (`18` real photos + `1` blank unknown) | **Top-1: `18 / 18` (`100.0%`)**, **Multi-label: `18 / 18` (`100.0%`)**, blank image = **Uncategorized** (`0` false positives), 44-prompt prototype build = **`1,463 ms`** |
| **JVM (Mac ARM64 CPU) — Real CC0 Photos + SigLIP 2 INT8** | Image-to-Image retrieval (`6` real queries) | **Top-1: `3 / 6` (`50.0%`)**, **Top-3: `6 / 6` (`100.0%`)** |
| **JVM (Mac ARM64 CPU) — Real CC0 Photo Variants** | 3-Tier Duplicate Detection (`EXACT_DUPLICATE` + `NEAR_DUPLICATE` vs `BURST_SAME_SCENE` & `SEMANTIC_SIMILAR`) | **Precision: `1.00`**, **Recall: `1.00`** (`EXACT_DUPLICATE` SHA-256 verified, Q55 copy = `NEAR_DUPLICATE`, cropped shot = `BURST_SAME_SCENE`, bridge/city = `SEMANTIC_SIMILAR` with `0 B` reclaim) |
| **JVM (Mac ARM64 CPU) — Local Quality Metrics** | Sharp 12MP vs Blurry 48MP vs Overexposed | Sharp 12MP **`96.6`** > Blurry 48MP **`73.8`** > Overexposed **`54.1`** (`overRatio=42.5%`) |
| **JVM (Mac ARM64 CPU) — 10,000-Photo Scale** | 10k image search / 10k categorization / 10k clustering | Search **`14 ms`**, Categorization **`79 ms`**, Multi-index clustering **`363 ms`** (`10/10` exact + `10/10` near dupes, **`100 MB`** heap) |
| **Android API 35 ARM64 Emulator CPU — Real CC0 Photos + SigLIP 2 INT8** (`RealSigLip2EmulatorBenchmarkTest`) | Pinned SHA-256 import, image encoding, categorization, duplicates | Import **`656 ms`**, cold img **`288 ms`**, steady **`73 ms/img`**, 44-prompt build **`1,651 ms`**, categorization **`12 / 14` (`85.7%`)**, exact + near duplicates PASS |
| **Android API 35 ARM64 Emulator CPU — 10,000-Photo Scale + Real Memory** | 10k image search, 10k clustering, Java + Native + Total PSS memory | Search **`37 ms`**, Clustering **`537 ms`** (`10/10` exact + `10/10` near dupes), Peak **Java Heap `65 MB`**, Peak **Native Heap `295 MB`**, Peak **Total PSS `472 MB`** |
| **Xiaomi 15 Pro Physical Device** | Real library latency, memory, thermals, UX | **`PENDING`** (awaiting explicit user authorization) |

---

## 4. Static APK & Permission Audits

Exported locally to `$PAOS_ENV_ROOT/releases/` (excluded from Git):

| Artifact | Size | SHA-256 | Signing Cert SHA-256 | Permissions Audit |
|---|---|---|---|---|
| `PAOS-AI-Gallery-v0.3.0.apk` (`com.paos.gallery`, `v0.3.0`, code `3`) | `73M` (`arm64-v8a` + `x86_64`, zero weights) | `0dda4123dddd622f929c10e2a33d5b2a38924fa76173ac63e81f0ce501263fbb` | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | **PASS**: ONLY `INTERNET`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE (maxSdkVersion=32)`. Zero `CAMERA`, `RECORD_AUDIO`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility. |
| `PAOS-Phone-Agent-v0.5.0-gallery03.apk` (`com.paos.phoneagent`, `v0.5.0`, code `22`) | `59M` | `9bcfc41fc2f990034c749c93ddd91947eab270190f21a5dbf87ec95cd92e0ebd` | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | **PASS**: Unchanged least-privilege manifest. |

---

## 5. Automated Verification Summary

- **Full Workspace JVM (`./scripts/test.sh --jvm-only`)**: **`369 / 369` executed PASS** (`0` failures, `0` errors, `20` live-cloud benchmarks skipped across all 16 modules).
- **Android API 35 ARM64 Emulator E2E (`22 / 22` PASS)**:
  - `GalleryAppInstrumentedTest`: **`13 / 13` PASS** (including page > 1 direct open via search & AAP `opaquePhotoId`, foreground-exit indexing pause, clear-epoch late-write rejection, smart categories + user overrides, image-to-image search, 3-tier duplicates + best-photo user pick, Room `v2 -> v3` migration).
  - `RealSigLip2EmulatorBenchmarkTest`: **`1 / 1` PASS**.
  - `GalleryHandoffE2eTest`: **`1 / 1` PASS** (all 10 AAP tools auto-discovered over real cross-APK Binder IPC, `gallery.get_categories`, `gallery.get_duplicate_groups`, `gallery.search_photos`, live revocation, `SENSITIVE_ONE_TIME_ONLY`, generic read-only write blocking, zero URI leaks).
  - `SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByGalleryAgentService`: **`1 / 1` PASS**.
  - Regressions: `CameraTasksTest` (`2/2`), `PhoneAgentE2eBinderTest` (`2/2`), `Phase08VisualMultiStepE2eTest` (`2/2`) — **`6 / 6` PASS** (AI Camera `v0.8.1` untouched).
  - Bilingual `zh-CN` (`PAOS 智能相册`) & `en` (`PAOS AI Gallery`) cold-restart persistence: **PASS**.
  - Logcat privacy scan: **PASS (`0` leaks)**.

---

## 6. Pending & Explicitly Out-of-Scope Items

- **`PENDING` — Xiaomi 15 Pro Real-Device Verification**: Physical-device performance, thermals, native/PSS memory on a real large photo library, and HyperOS interaction await explicit user authorization before connecting/installing on the phone.
- **`PENDING` — Live External Cloud Multimodal Vision Verification**: Live third-party multimodal model end-to-end verification awaits live user cloud credentials (`PAOS_BENCH_*` / user API key).
- **Out of Scope in 0.3**: Auto-deleting or auto-moving photos, multi-photo cloud analysis, face recognition / person identity inference, video analysis, Agent-Ailoop integration, and cross-device sync.
