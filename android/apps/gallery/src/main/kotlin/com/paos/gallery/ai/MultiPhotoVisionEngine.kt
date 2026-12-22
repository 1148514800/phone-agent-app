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
    val errorMessage: String?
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
    val errorMessage: String?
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
        stillAuthorized: () -> Boolean,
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

        var modelCalls = 0
        var uploadedBytes = 0L
        var promptTokens = 0
        var completionTokens = 0
        var totalTokens = 0
        var reusedCount = 0

        fun checkBudget(): String? {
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

        // Classify which photos already have valid persisted per-photo extractions vs need upload
        val outcomes = orderedPhotos.mapIndexed { idx, photo ->
            val page = idx + 1
            val opaqueId = opaqueIdMapper(photo.stableRef)
            val prev = existingItems[photo.stableRef]
            val reusable = prev != null &&
                photo.stableRef !in forceReanalyzeRefs &&
                prev.status == MultiPhotoItemStatus.COMPLETED &&
                prev.versionFingerprint == photo.versionFingerprint &&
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
                    errorMessage = null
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
                    errorMessage = null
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
                        val parsed = parsedMulti.getOrThrow()
                        for (i in outcomes.indices) {
                            val src = sourceRefs[i]
                            val pageFields = parsed.fields.filter { it.sourcePhotoIndex == src.pageOrder }
                            val snippet = pageFields.firstOrNull()?.item ?: parsed.description.take(100)
                            val perJson = buildPerPhotoSliceJson(src.pageOrder, parsed, pageFields)
                            outcomes[i] = outcomes[i].copy(
                                status = MultiPhotoItemStatus.COMPLETED,
                                perPhotoSourceId = src.sourceId,
                                perPhotoVersion = src.version,
                                resultJson = perJson,
                                summarySnippet = snippet,
                                errorMessage = null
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
        checkBudget()?.let { reason ->
            return MultiPhotoExecutionResult.Failed(reason, cancelled = reason == "CANCELLED")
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

    private fun buildPerPhotoSliceJson(
        pageOrder: Int,
        merged: ParsedGalleryVisionOutput,
        pageFields: List<com.paos.gallery.model.StructuredFieldEntry>
    ): String = buildJsonObject {
        put("description", merged.description.take(800))
        put("scene", merged.scene)
        put("objects", JsonArray(merged.objects.take(8).map(::JsonPrimitive)))
        put("ocrText", merged.ocrText.take(1500))
        put("tags", JsonArray(merged.tags.take(8).map(::JsonPrimitive)))
        put("uncertainty", merged.uncertainty)
        put("pageOrder", pageOrder)
        put("fields", JsonArray(pageFields.map { f ->
            buildJsonObject {
                put("item", f.item)
                f.date?.let { put("date", it) }
                f.time?.let { put("time", it) }
                f.end?.let { put("end", it) }
                f.location?.let { put("location", it) }
                f.zone?.let { put("zone", it) }
                f.due?.let { put("due", it) }
            }
        }))
    }.toString()

    private fun extractSnippet(resultJson: String?): String? {
        if (resultJson.isNullOrBlank()) return null
        val match = Regex(""""description"\s*:\s*"([^"]{1,120})"""").find(resultJson)
        return match?.groupValues?.getOrNull(1)
    }

    companion object {
        const val MAX_PHOTOS = 8
        const val NATIVE_MULTI_IMAGE_MAX_PHOTOS = 4
        const val NATIVE_MULTI_IMAGE_MAX_BYTES = 2_200_000L
        const val MAX_TOTAL_UPLOAD_BYTES = 4_500_000L
        const val MULTI_IMAGE_MAX_EDGE_PX = 1440
        const val MAX_MODEL_CALLS = 10
        const val MAX_TASK_DURATION_MS = 180_000L
    }
}
