package com.paos.gallery.ai

import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.MultiPhotoDuplicateWarning
import com.paos.gallery.model.MultiPhotoExecutionStrategy
import com.paos.gallery.model.MultiPhotoItemStatus
import com.paos.gallery.model.MultiPhotoSourceRef
import com.paos.gallery.model.MultiPhotoTelemetry
import com.paos.gallery.model.PhotoItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.CancellationException

data class PersistedMultiPhotoItemSnapshot(
    val stableRef: String,
    val versionFingerprint: String,
    val status: MultiPhotoItemStatus,
    val perPhotoSourceId: String?,
    val perPhotoVersion: Int,
    val resultJson: String?,
    val errorMessage: String?,
    /** Gallery 0.5 / 0.5.1 Section 2.2: Strictly separates independent single-photo extractions and binds goal, question & model! */
    val extractionScope: String = MultiPhotoVisionEngine.SCOPE_INDEPENDENT_SINGLE,
    val goal: String = "",
    val modelFingerprint: String = "",
    val questionHash: String = ""
)

data class MultiPhotoItemOutcome(
    val pageOrder: Int,
    val stableRef: String,
    val opaquePhotoId: String,
    val versionFingerprint: String,
    val status: MultiPhotoItemStatus,
    val perPhotoSourceId: String?,
    val perPhotoVersion: Int,
    val resultJson: String?,
    val summarySnippet: String?,
    val errorMessage: String?,
    val extractionScope: String = MultiPhotoVisionEngine.SCOPE_INDEPENDENT_SINGLE,
    val goal: String = "",
    val modelFingerprint: String = "",
    val questionHash: String = ""
)

sealed interface MultiPhotoExecutionResult {
    data class Success(
        val parsed: ParsedGalleryVisionOutput,
        val items: List<MultiPhotoItemOutcome>,
        val modelReturned: String?
    ) : MultiPhotoExecutionResult

    data class PartialFailure(
        val message: String,
        val items: List<MultiPhotoItemOutcome>,
        val telemetry: MultiPhotoTelemetry
    ) : MultiPhotoExecutionResult

    data class Failed(
        val message: String,
        val cancelled: Boolean = false
    ) : MultiPhotoExecutionResult
}

/**
 * Multi-photo comprehensive understanding engine (PAOS AI Gallery 0.4).
 *
 * Capabilities & safety invariants:
 * - Bounded caps: max 8 photos, max 4.5 MB total upload bytes, max 10 model calls, max 180s wall clock.
 * - Adaptive strategy: uses `NATIVE_MULTI_IMAGE` when 2..4 photos fit under 2.2 MB and provider accepts it,
 *   automatically falling back cleanly to `BATCH_AND_SYNTHESIZE` on >4 photos, oversized batch, HTTP 400/413/422,
 *   partial-failure retry, or single-photo re-analysis!
 * - Zero duplicate upload on retry or single-photo re-analysis: already-`COMPLETED` items whose photo
 *   `versionFingerprint` is unchanged are reused directly from persisted per-photo JSON!
 * - Optional duplicate pre-screening warns the user about exact duplicate files without ever silently dropping photos.
 */
class MultiPhotoVisionEngine(
    private val visionProvider: GalleryVisionProvider,
    private val clock: () -> Long = System::currentTimeMillis
) {

    /**
     * Detects exact file duplicates among the user's selected photos (same byte size + identical SHA-256).
     * Never drops or mutates photos — returns 1-based page groups as a gentle pre-upload hint.
     */
    suspend fun detectExactDuplicates(
        orderedPhotos: List<PhotoItem>,
        sha256Provider: suspend (PhotoItem) -> String?
    ): MultiPhotoDuplicateWarning {
        if (orderedPhotos.size < 2) return MultiPhotoDuplicateWarning(emptyList())
        val bySize = orderedPhotos.mapIndexed { idx, p -> (idx + 1) to p }.groupBy { it.second.sizeBytes }
        val dupGroups = mutableListOf<List<Int>>()
        for ((size, entries) in bySize) {
            if (size <= 0L || entries.size < 2) continue
            val byHash = linkedMapOf<String, MutableList<Int>>()
            for ((page, photo) in entries) {
                val hash = sha256Provider(photo)?.takeIf { it.isNotBlank() } ?: continue
                byHash.getOrPut(hash) { mutableListOf() }.add(page)
            }
            byHash.values.filter { it.size >= 2 }.forEach { dupGroups.add(it.sorted()) }
        }
        return MultiPhotoDuplicateWarning(dupGroups.sortedBy { it.first() })
    }

    /**
     * Executes multi-photo understanding for [orderedPhotos] in explicit user-confirmed order.
     */
    suspend fun execute(
        sessionId: String,
        orderedPhotos: List<PhotoItem>,
        opaqueIdMapper: (String) -> String,
        goal: GalleryVisionGoal,
        userQuestion: String?,
        credentials: GalleryModelCredentials,
        existingItems: Map<String, PersistedMultiPhotoItemSnapshot>,
        forceReanalyzeRefs: Set<String> = emptySet(),
        forceStrategy: MultiPhotoExecutionStrategy? = null,
        encodePhoto: suspend (PhotoItem, Int, Int) -> Result<ByteArray>,
        stillAuthorized: suspend () -> Boolean,
        verifyPhotoAccessible: suspend (PhotoItem) -> Boolean = { true },
        cancelSignal: CancelSignal,
        onStageChanged: (String) -> Unit = {},
        onItemChanged: suspend (MultiPhotoItemOutcome) -> Unit = {}
    ): MultiPhotoExecutionResult {
        val tStart = clock()
        if (orderedPhotos.isEmpty()) {
            return MultiPhotoExecutionResult.Failed("Select at least one photo.")
        }
        if (orderedPhotos.size > MAX_PHOTOS) {
            return MultiPhotoExecutionResult.Failed("Too many photos selected (maximum $MAX_PHOTOS per task).")
        }
        if (!stillAuthorized() || cancelSignal.isCancelled) {
            return MultiPhotoExecutionResult.Failed("Cancelled before start.", cancelled = true)
        }

        val activeModelFingerprint = buildModelFingerprint(credentials)
        val activeQuestionHash = hashQuestion(userQuestion)
        var modelCalls = 0
        var uploadedBytes = 0L
        var promptTokens = 0
        var completionTokens = 0
        var totalTokens = 0
        var reusedCount = 0

        suspend fun checkBudget(): String? {
            if (!stillAuthorized() || cancelSignal.isCancelled) return "CANCELLED"
            if (clock() - tStart > MAX_TASK_DURATION_MS) return "Multi-photo analysis exceeded time limit (${MAX_TASK_DURATION_MS / 1000}s)."
            if (modelCalls >= MAX_MODEL_CALLS) return "Multi-photo analysis exceeded model call limit ($MAX_MODEL_CALLS)."
            return null
        }

        fun buildTelemetry(strategy: MultiPhotoExecutionStrategy) = MultiPhotoTelemetry(
            totalLatencyMs = (clock() - tStart).coerceAtLeast(0L),
            uploadedBytes = uploadedBytes,
            modelCallCount = modelCalls,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = totalTokens,
            reusedCompletedPhotos = reusedCount,
            strategy = strategy
        )

        // Gallery 0.5.1 Section 2.2: Strict cache reuse requires ALL of (fail-closed on blank/legacy metadata!):
        // (1) Independent single-photo extraction (NEVER merged-only or LEGACY_INVALIDATED 0.4 rows!),
        // (2) Exact photo versionFingerprint match,
        // (3) Non-blank exact analysis goal match,
        // (4) Non-blank exact userQuestion hash match,
        // (5) Non-blank exact model configuration fingerprint match,
        // (6) Not explicitly requested for re-analysis!
        val outcomes = orderedPhotos.mapIndexed { idx, photo ->
            val page = idx + 1
            val opaqueId = opaqueIdMapper(photo.stableRef)
            val prev = existingItems[photo.stableRef]
            val goalMatches = prev != null && prev.goal.isNotBlank() && prev.goal == goal.name
            val modelMatches = prev != null && prev.modelFingerprint.isNotBlank() && prev.modelFingerprint == activeModelFingerprint
            val questionMatches = prev != null && prev.questionHash.isNotBlank() && prev.questionHash == activeQuestionHash
            val reusable = prev != null &&
                photo.stableRef !in forceReanalyzeRefs &&
                prev.status == MultiPhotoItemStatus.COMPLETED &&
                prev.extractionScope == SCOPE_INDEPENDENT_SINGLE &&
                prev.versionFingerprint == photo.versionFingerprint &&
                goalMatches &&
                modelMatches &&
                questionMatches &&
                !prev.resultJson.isNullOrBlank() &&
                !prev.perPhotoSourceId.isNullOrBlank()
            if (reusable) {
                reusedCount++
                MultiPhotoItemOutcome(
                    pageOrder = page,
                    stableRef = photo.stableRef,
                    opaquePhotoId = opaqueId,
                    versionFingerprint = photo.versionFingerprint,
                    status = MultiPhotoItemStatus.COMPLETED,
                    perPhotoSourceId = prev!!.perPhotoSourceId,
                    perPhotoVersion = prev.perPhotoVersion.coerceAtLeast(1),
                    resultJson = prev.resultJson,
                    summarySnippet = extractSnippet(prev.resultJson),
                    errorMessage = null,
                    extractionScope = SCOPE_INDEPENDENT_SINGLE,
                    goal = goal.name,
                    modelFingerprint = activeModelFingerprint,
                    questionHash = activeQuestionHash
                )
            } else {
                MultiPhotoItemOutcome(
                    pageOrder = page,
                    stableRef = photo.stableRef,
                    opaquePhotoId = opaqueId,
                    versionFingerprint = photo.versionFingerprint,
                    status = MultiPhotoItemStatus.PENDING,
                    perPhotoSourceId = prev?.perPhotoSourceId,
                    perPhotoVersion = prev?.perPhotoVersion ?: 0,
                    resultJson = null,
                    summarySnippet = null,
                    errorMessage = null,
                    extractionScope = SCOPE_INDEPENDENT_SINGLE,
                    goal = goal.name,
                    modelFingerprint = activeModelFingerprint,
                    questionHash = activeQuestionHash
                )
            }
        }.toMutableList()

        // Single-photo fast path
        if (orderedPhotos.size == 1 && reusedCount == 0 && forceStrategy != MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE) {
            val photo = orderedPhotos.first()
            val opaqueId = opaqueIdMapper(photo.stableRef)
            onStageChanged("uploading_1_of_1")
            val uploading = outcomes[0].copy(status = MultiPhotoItemStatus.UPLOADING, errorMessage = null)
            outcomes[0] = uploading
            onItemChanged(uploading)

            val bytes = encodePhoto(photo, goal.maxEdgePx, goal.jpegQuality).getOrElse { err ->
                val failed = uploading.copy(status = MultiPhotoItemStatus.FAILED, errorMessage = err.message ?: "Encode failed.")
                outcomes[0] = failed
                onItemChanged(failed)
                return MultiPhotoExecutionResult.Failed(failed.errorMessage ?: "Encode failed.")
            }
            if (bytes.size.toLong() > MAX_TOTAL_UPLOAD_BYTES) {
                return MultiPhotoExecutionResult.Failed("Encoded image exceeds upload size limit.")
            }
            checkBudget()?.let { reason ->
                return MultiPhotoExecutionResult.Failed(reason, cancelled = reason == "CANCELLED")
            }
            if (!verifyPhotoAccessible(photo)) {
                return MultiPhotoExecutionResult.Failed("Photo is no longer accessible or was modified; upload aborted.")
            }

            uploadedBytes += bytes.size.toLong()
            modelCalls++
            val raw = visionProvider.analyzePhoto(
                GalleryVisionRequest(credentials, bytes, goal, userQuestion),
                cancelSignal
            ).getOrElse { err ->
                val cancelled = err is CancellationException || cancelSignal.isCancelled
                val failed = uploading.copy(status = MultiPhotoItemStatus.FAILED, errorMessage = err.message ?: "Upload failed.")
                outcomes[0] = failed
                onItemChanged(failed)
                return MultiPhotoExecutionResult.Failed(err.message ?: "Cloud analysis failed.", cancelled = cancelled)
            }
            if (!stillAuthorized() || cancelSignal.isCancelled || !verifyPhotoAccessible(photo)) {
                return MultiPhotoExecutionResult.Failed("Authorization or photo access revoked before persisting result.", cancelled = true)
            }
            promptTokens += raw.promptTokens
            completionTokens += raw.completionTokens
            totalTokens += raw.totalTokens

            val perSourceId = UUID.randomUUID().toString()
            val nextVer = (existingItems[photo.stableRef]?.perPhotoVersion ?: 0) + 1
            val sourceRef = MultiPhotoSourceRef(1, photo.stableRef, opaqueId, perSourceId, nextVer, photo.versionFingerprint)
            val parsedSingle = runCatching { GalleryVisionProtocol.parse(raw.rawModelText, perSourceId) }.getOrElse { err ->
                val failed = uploading.copy(status = MultiPhotoItemStatus.FAILED, errorMessage = "Malformed JSON: ${err.message}")
                outcomes[0] = failed
                onItemChanged(failed)
                return MultiPhotoExecutionResult.Failed(failed.errorMessage!!)
            }
            val normalizedFields = parsedSingle.fields.map {
                it.copy(sourcePhotoIndex = 1, sourceOpaqueId = opaqueId)
            }
            val parsed = parsedSingle.copy(
                fields = normalizedFields,
                strategy = MultiPhotoExecutionStrategy.SINGLE_PHOTO,
                sources = listOf(sourceRef),
                telemetry = buildTelemetry(MultiPhotoExecutionStrategy.SINGLE_PHOTO)
            )
            val completed = uploading.copy(
                status = MultiPhotoItemStatus.COMPLETED,
                perPhotoSourceId = perSourceId,
                perPhotoVersion = nextVer,
                resultJson = serializeSingleToCompactJson(parsedSingle),
                summarySnippet = parsedSingle.description.take(120),
                errorMessage = null
            )
            outcomes[0] = completed
            onItemChanged(completed)
            return MultiPhotoExecutionResult.Success(parsed, outcomes.toList(), raw.modelReturned)
        }

        // Decide whether NATIVE_MULTI_IMAGE is eligible (fresh multi-photo run, 2..4 photos, within native byte cap)
        val tryNativeMulti = forceStrategy != MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE &&
            reusedCount == 0 &&
            orderedPhotos.size in 2..NATIVE_MULTI_IMAGE_MAX_PHOTOS

        val nativeEdge = minOf(goal.maxEdgePx, MULTI_IMAGE_MAX_EDGE_PX)
        val encodedCache = linkedMapOf<String, ByteArray>()

        if (tryNativeMulti) {
            onStageChanged("preparing_batch")
            var nativeBytes = 0L
            var allEncoded = true
            for (i in orderedPhotos.indices) {
                if (!stillAuthorized() || cancelSignal.isCancelled) {
                    return MultiPhotoExecutionResult.Failed("Cancelled.", cancelled = true)
                }
                val photo = orderedPhotos[i]
                val enc = encodePhoto(photo, nativeEdge, goal.jpegQuality).getOrNull()
                if (enc == null) {
                    allEncoded = false
                    break
                }
                encodedCache[photo.stableRef] = enc
                nativeBytes += enc.size.toLong()
            }

            if (allEncoded && nativeBytes <= NATIVE_MULTI_IMAGE_MAX_BYTES) {
                checkBudget()?.let { reason ->
                    return MultiPhotoExecutionResult.Failed(reason, cancelled = reason == "CANCELLED")
                }
                for (p in orderedPhotos) {
                    if (!verifyPhotoAccessible(p)) {
                        return MultiPhotoExecutionResult.Failed("One or more photos lost access or changed before upload; aborted.")
                    }
                }
                onStageChanged("uploading_native_batch")
                for (i in outcomes.indices) {
                    outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.UPLOADING, errorMessage = null)
                    onItemChanged(outcomes[i])
                }
                val uploadItems = orderedPhotos.mapIndexed { idx, photo ->
                    MultiPhotoUploadItem(
                        pageOrder = idx + 1,
                        opaquePhotoId = opaqueIdMapper(photo.stableRef),
                        jpegBytes = encodedCache.getValue(photo.stableRef)
                    )
                }
                uploadedBytes += nativeBytes
                modelCalls++
                val nativeRes = visionProvider.analyzeMultiplePhotos(
                    MultiPhotoVisionRequest(credentials, uploadItems, goal, userQuestion),
                    cancelSignal
                )
                if (nativeRes.isSuccess) {
                    val raw = nativeRes.getOrThrow()
                    promptTokens += raw.promptTokens
                    completionTokens += raw.completionTokens
                    totalTokens += raw.totalTokens
                    val sourceRefs = orderedPhotos.mapIndexed { idx, photo ->
                        val prevVer = existingItems[photo.stableRef]?.perPhotoVersion ?: 0
                        MultiPhotoSourceRef(
                            pageOrder = idx + 1,
                            stableRef = photo.stableRef,
                            opaquePhotoId = opaqueIdMapper(photo.stableRef),
                            sourceId = UUID.randomUUID().toString(),
                            version = prevVer + 1,
                            versionFingerprint = photo.versionFingerprint
                        )
                    }
                    val telemetry = buildTelemetry(MultiPhotoExecutionStrategy.NATIVE_MULTI_IMAGE)
                    val parsedMulti = runCatching {
                        GalleryVisionProtocol.parseMulti(
                            raw = raw.rawModelText,
                            orderedSources = sourceRefs,
                            strategy = MultiPhotoExecutionStrategy.NATIVE_MULTI_IMAGE,
                            telemetry = telemetry
                        )
                    }
                    if (parsedMulti.isSuccess) {
                        if (!stillAuthorized() || cancelSignal.isCancelled || orderedPhotos.any { !verifyPhotoAccessible(it) }) {
                            return MultiPhotoExecutionResult.Failed("Authorization or photo access revoked before saving result.", cancelled = true)
                        }
                        val parsed = parsedMulti.getOrThrow()
                        // Gallery 0.5 / 0.5.1 Section 2.2: Strictly separate merged multi-photo output from independent per-photo cache!
                        // NEVER copy merged multi-photo OCR or description into individual per-photo resultJson!
                        for (i in outcomes.indices) {
                            val src = sourceRefs[i]
                            val pageFields = parsed.fields.filter { it.sourcePhotoIndex == src.pageOrder }
                            val snippet = pageFields.firstOrNull()?.item
                            outcomes[i] = outcomes[i].copy(
                                status = MultiPhotoItemStatus.COMPLETED,
                                perPhotoSourceId = src.sourceId,
                                perPhotoVersion = src.version,
                                resultJson = null,
                                summarySnippet = snippet,
                                errorMessage = null,
                                extractionScope = SCOPE_MERGED_ONLY,
                                goal = goal.name,
                                modelFingerprint = activeModelFingerprint,
                                questionHash = activeQuestionHash
                            )
                            onItemChanged(outcomes[i])
                        }
                        return MultiPhotoExecutionResult.Success(parsed, outcomes.toList(), raw.modelReturned)
                    }
                    // If malformed JSON on native multi-image, fall through cleanly to BATCH_AND_SYNTHESIZE!
                } else {
                    val err = nativeRes.exceptionOrNull()
                    if (err is CancellationException || cancelSignal.isCancelled) {
                        return MultiPhotoExecutionResult.Failed("Cancelled.", cancelled = true)
                    }
                    val shouldFallback = err is UnsupportedOperationException ||
                        (err is CloudApiHttpException && err.statusCode in setOf(400, 413, 422))
                    if (!shouldFallback) {
                        for (i in outcomes.indices) {
                            outcomes[i] = outcomes[i].copy(
                                status = MultiPhotoItemStatus.FAILED,
                                errorMessage = err?.message ?: "Multi-photo cloud request failed."
                            )
                            onItemChanged(outcomes[i])
                        }
                        return MultiPhotoExecutionResult.PartialFailure(
                            message = err?.message ?: "Multi-photo cloud request failed.",
                            items = outcomes.toList(),
                            telemetry = buildTelemetry(MultiPhotoExecutionStrategy.NATIVE_MULTI_IMAGE)
                        )
                    }
                }
                // Reset statuses back to PENDING before batch-and-synthesize fallback
                for (i in outcomes.indices) {
                    outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.PENDING, errorMessage = null)
                    onItemChanged(outcomes[i])
                }
            }
        }

        // BATCH_AND_SYNTHESIZE: upload ONLY pending/stale/forced items; skip already COMPLETED valid items!
        var anyFailed = false
        var lastFailureMsg: String? = null
        var lastModelReturned: String? = null

        for (i in orderedPhotos.indices) {
            if (outcomes[i].status == MultiPhotoItemStatus.COMPLETED) {
                continue // Zero re-upload of already succeeded valid photos!
            }
            val budgetErr = checkBudget()
            if (budgetErr != null) {
                val cancelled = budgetErr == "CANCELLED"
                if (cancelled) return MultiPhotoExecutionResult.Failed("Cancelled.", cancelled = true)
                anyFailed = true
                lastFailureMsg = budgetErr
                outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.FAILED, errorMessage = budgetErr)
                onItemChanged(outcomes[i])
                break
            }

            val photo = orderedPhotos[i]
            val page = i + 1
            // Gallery 0.5 Section 2: Re-verify live photo access & version right before EACH individual upload!
            if (!verifyPhotoAccessible(photo)) {
                return MultiPhotoExecutionResult.Failed("Photo #$page is no longer accessible or was modified; upload aborted.")
            }
            onStageChanged("uploading_${page}_of_${orderedPhotos.size}")
            outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.UPLOADING, errorMessage = null)
            onItemChanged(outcomes[i])

            val bytes = encodedCache[photo.stableRef] ?: run {
                val encRes = encodePhoto(photo, nativeEdge, goal.jpegQuality)
                if (encRes.isFailure) {
                    anyFailed = true
                    lastFailureMsg = encRes.exceptionOrNull()?.message ?: "Failed to encode photo $page."
                    outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.FAILED, errorMessage = lastFailureMsg)
                    onItemChanged(outcomes[i])
                    null
                } else {
                    encRes.getOrThrow()
                }
            }
            if (bytes == null) continue

            if (uploadedBytes + bytes.size.toLong() > MAX_TOTAL_UPLOAD_BYTES) {
                anyFailed = true
                lastFailureMsg = "Total upload volume limit (${MAX_TOTAL_UPLOAD_BYTES / (1024 * 1024)} MB) exceeded."
                outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.FAILED, errorMessage = lastFailureMsg)
                onItemChanged(outcomes[i])
                break
            }

            uploadedBytes += bytes.size.toLong()
            modelCalls++
            val itemQuestion = buildString {
                append("Photo $page of ${orderedPhotos.size}. ")
                if (!userQuestion.isNullOrBlank()) append(userQuestion.trim().take(300))
            }
            val singleRes = visionProvider.analyzePhoto(
                GalleryVisionRequest(credentials, bytes, goal, itemQuestion),
                cancelSignal
            )
            if (singleRes.isFailure) {
                val err = singleRes.exceptionOrNull()
                if (err is CancellationException || cancelSignal.isCancelled) {
                    return MultiPhotoExecutionResult.Failed("Cancelled.", cancelled = true)
                }
                anyFailed = true
                lastFailureMsg = err?.message ?: "Photo $page upload failed."
                outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.FAILED, errorMessage = lastFailureMsg)
                onItemChanged(outcomes[i])
                continue
            }

            val raw = singleRes.getOrThrow()
            // Gallery 0.5.1 Section 2.2: Re-check authorization & photo access BEFORE persisting per-photo result!
            if (!stillAuthorized() || cancelSignal.isCancelled || !verifyPhotoAccessible(photo)) {
                return MultiPhotoExecutionResult.Failed("Authorization or photo access revoked before persisting photo #$page.", cancelled = true)
            }
            lastModelReturned = raw.modelReturned ?: lastModelReturned
            promptTokens += raw.promptTokens
            completionTokens += raw.completionTokens
            totalTokens += raw.totalTokens

            val perSourceId = UUID.randomUUID().toString()
            val nextVer = (existingItems[photo.stableRef]?.perPhotoVersion ?: outcomes[i].perPhotoVersion) + 1
            val parsedItem = runCatching { GalleryVisionProtocol.parse(raw.rawModelText, perSourceId) }
            if (parsedItem.isFailure) {
                anyFailed = true
                lastFailureMsg = "Photo $page returned malformed JSON: ${parsedItem.exceptionOrNull()?.message}"
                outcomes[i] = outcomes[i].copy(status = MultiPhotoItemStatus.FAILED, errorMessage = lastFailureMsg)
                onItemChanged(outcomes[i])
                continue
            }

            val ok = parsedItem.getOrThrow()
            outcomes[i] = outcomes[i].copy(
                status = MultiPhotoItemStatus.COMPLETED,
                perPhotoSourceId = perSourceId,
                perPhotoVersion = nextVer,
                resultJson = serializeSingleToCompactJson(ok),
                summarySnippet = ok.description.take(120),
                errorMessage = null
            )
            onItemChanged(outcomes[i])
        }

        if (anyFailed || outcomes.any { it.status != MultiPhotoItemStatus.COMPLETED }) {
            return MultiPhotoExecutionResult.PartialFailure(
                message = lastFailureMsg ?: "Some photos failed to analyze. Retry only the failed photos.",
                items = outcomes.toList(),
                telemetry = buildTelemetry(MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE)
            )
        }

        // All per-photo items are COMPLETED -> text-only synthesis (ZERO image bytes re-uploaded!)
        // Gallery 0.5 Section 2: Re-verify live task/user authorization AND all photo versions right before synthesis!
        checkBudget()?.let { reason ->
            return MultiPhotoExecutionResult.Failed(reason, cancelled = reason == "CANCELLED")
        }
        for (p in orderedPhotos) {
            if (!verifyPhotoAccessible(p)) {
                return MultiPhotoExecutionResult.Failed("One or more photos changed or lost access before synthesis; aborted.")
            }
        }
        onStageChanged("synthesizing")
        val synthesisInputs = outcomes.map { item ->
            PerPhotoSynthesisInput(
                pageOrder = item.pageOrder,
                opaquePhotoId = item.opaquePhotoId,
                perPhotoSourceId = item.perPhotoSourceId ?: UUID.randomUUID().toString(),
                perPhotoVersion = item.perPhotoVersion.coerceAtLeast(1),
                parsedJson = item.resultJson.orEmpty()
            )
        }
        val sourceRefs = outcomes.map { item ->
            MultiPhotoSourceRef(
                pageOrder = item.pageOrder,
                stableRef = item.stableRef,
                opaquePhotoId = item.opaquePhotoId,
                sourceId = item.perPhotoSourceId ?: UUID.randomUUID().toString(),
                version = item.perPhotoVersion.coerceAtLeast(1),
                versionFingerprint = item.versionFingerprint
            )
        }

        modelCalls++
        val synthRes = visionProvider.synthesizeMultiPhotoAnalyses(
            MultiPhotoSynthesisRequest(credentials, synthesisInputs, goal, userQuestion),
            cancelSignal
        )
        if (synthRes.isFailure) {
            val err = synthRes.exceptionOrNull()
            if (err is CancellationException || cancelSignal.isCancelled) {
                return MultiPhotoExecutionResult.Failed("Cancelled.", cancelled = true)
            }
            return MultiPhotoExecutionResult.PartialFailure(
                message = "Synthesis failed (per-photo results preserved; retry will NOT re-upload photos): ${err?.message}",
                items = outcomes.toList(),
                telemetry = buildTelemetry(MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE)
            )
        }

        val synthRaw = synthRes.getOrThrow()
        // Gallery 0.5.1 Section 2.2: Re-check authorization & all photos AFTER synthesis before committing!
        if (!stillAuthorized() || cancelSignal.isCancelled || orderedPhotos.any { !verifyPhotoAccessible(it) }) {
            return MultiPhotoExecutionResult.Failed("Authorization or photo access revoked before committing synthesis.", cancelled = true)
        }
        promptTokens += synthRaw.promptTokens
        completionTokens += synthRaw.completionTokens
        totalTokens += synthRaw.totalTokens
        val telemetry = buildTelemetry(MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE)

        val parsedMerged = runCatching {
            GalleryVisionProtocol.parseMulti(
                raw = synthRaw.rawModelText,
                orderedSources = sourceRefs,
                strategy = MultiPhotoExecutionStrategy.BATCH_AND_SYNTHESIZE,
                telemetry = telemetry
            )
        }.getOrElse { err ->
            return MultiPhotoExecutionResult.PartialFailure(
                message = "Malformed synthesis JSON (per-photo results preserved): ${err.message}",
                items = outcomes.toList(),
                telemetry = telemetry
            )
        }

        return MultiPhotoExecutionResult.Success(
            parsed = parsedMerged,
            items = outcomes.toList(),
            modelReturned = synthRaw.modelReturned ?: lastModelReturned
        )
    }

    private fun serializeSingleToCompactJson(parsed: ParsedGalleryVisionOutput): String = buildJsonObject {
        put("description", parsed.description)
        put("scene", parsed.scene)
        put("objects", JsonArray(parsed.objects.map(::JsonPrimitive)))
        put("ocrText", parsed.ocrText)
        put("tags", JsonArray(parsed.tags.map(::JsonPrimitive)))
        put("uncertainty", parsed.uncertainty)
        put("fields", parsed.fieldsJsonArray)
    }.toString()

    private fun extractSnippet(resultJson: String?): String? {
        if (resultJson.isNullOrBlank()) return null
        val match = Regex(""""description"\s*:\s*"([^"]{1,120})"""").find(resultJson)
        return match?.groupValues?.getOrNull(1)
    }

    companion object {
        const val SCOPE_INDEPENDENT_SINGLE = "INDEPENDENT_SINGLE"
        const val SCOPE_MERGED_ONLY = "MERGED_ONLY"
        const val SCOPE_LEGACY_INVALIDATED = "LEGACY_INVALIDATED"
        const val MAX_PHOTOS = 8
        const val NATIVE_MULTI_IMAGE_MAX_PHOTOS = 4
        const val NATIVE_MULTI_IMAGE_MAX_BYTES = 2_200_000L
        const val MAX_TOTAL_UPLOAD_BYTES = 4_500_000L
        const val MULTI_IMAGE_MAX_EDGE_PX = 1440
        const val MAX_MODEL_CALLS = 10
        const val MAX_TASK_DURATION_MS = 180_000L

        fun buildModelFingerprint(credentials: GalleryModelCredentials): String =
            "${credentials.baseUrl.trim().trimEnd('/').lowercase()}|${credentials.modelName.trim()}"

        fun hashQuestion(userQuestion: String?): String {
            val norm = userQuestion?.trim()?.replace(Regex("""\s+"""), " ")?.lowercase().orEmpty()
            if (norm.isEmpty()) return "q_empty"
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(norm.toByteArray(Charsets.UTF_8))
            return "q_" + digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
