package com.paos.gallery.agent

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.room.withTransaction
import com.paos.gallery.data.GalleryDatabase
import com.paos.gallery.data.GalleryReceiptEntity
import com.paos.gallery.data.GalleryTaskPhase
import com.paos.gallery.data.GalleryVisionTaskEntity
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.PhotoAccessCheckResult
import com.paos.gallery.model.PhotoItem
import com.paos.protocol.AapCodec
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.AapJsonNumbers
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Transactional AAP vision-task store for PAOS AI Gallery 0.2.
 *
 * Security & 0.1-audit-fix invariants:
 * - Every write tool enforces strict `(owner, tool, idempotencyKey)` idempotency & `IDEMPOTENCY_CONFLICT`.
 * - Live grant verification queries Phone Agent's signature-verified `GrantCheckProvider` (`gallery.write` + `gallery.vision`).
 * - Tri-state live photo verification on `visionResult`:
 *   - `ACCESSIBLE_MATCH` -> return sensitive result
 *   - `DELETED_OR_REVOKED` -> cancel & wipe result immediately
 *   - `QUERY_FAILED` -> fail closed (`APP_UNAVAILABLE`) WITHOUT falsely deleting stored analyses or tasks!
 * - Optional `targetOpaquePhotoId` lets Phone Agent guide the user to a search hit without exposing URIs or auto-uploading.
 */
class GalleryTasks(
    context: Context,
    private val db: GalleryDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val grantCheckerOverride: ((instance: String, issued: Long, permission: String) -> Boolean)? = null,
    private val photoAccessValidator: suspend (stableRef: String, versionFingerprint: String) -> PhotoAccessCheckResult = { _, _ ->
        PhotoAccessCheckResult.ACCESSIBLE_MATCH
    }
) {
    private val app = context.applicationContext
    private val dao = db.galleryDao()

    @Volatile
    var onTaskChanged: () -> Unit = {}

    fun checkLiveGrant(instance: String, issued: Long, permission: String): Boolean {
        grantCheckerOverride?.let { return it(instance, issued, permission) }
        return runCatching {
            val provider = app.packageManager.resolveContentProvider("com.paos.phoneagent.grants", 0)
            if (provider?.packageName != "com.paos.phoneagent" ||
                app.packageManager.checkSignatures(app.packageName, provider.packageName) != PackageManager.SIGNATURE_MATCH
            ) {
                return false
            }
            val extras = Bundle().apply {
                putString("instance", instance)
                putString("base", "gallery.write")
                putLong("issued", issued)
            }
            app.contentResolver.call(
                Uri.parse("content://com.paos.phoneagent.grants"),
                "check",
                permission,
                extras
            )?.getBoolean("allowed") == true
        }.getOrDefault(false)
    }

    fun isVisionGranted(task: GalleryVisionTaskEntity): Boolean =
        task.instance.isNotBlank() && checkLiveGrant(task.instance, task.issued, "gallery.vision")

    private suspend fun <T> transaction(block: suspend () -> T): T = db.withTransaction {
        dao.expireTasks(clock())
        block()
    }

    private suspend fun owned(id: String, owner: String): GalleryVisionTaskEntity =
        dao.getTask(id)?.takeIf { it.owner == owner }
            ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Unknown task")

    suspend fun nextActiveTask(): GalleryVisionTaskEntity? = transaction {
        val candidate = dao.firstActiveTask() ?: return@transaction null
        if (!isVisionGranted(candidate)) {
            dao.updateTask(
                candidate.copy(
                    phase = GalleryTaskPhase.CANCELLED,
                    intent = "",
                    resultJson = null,
                    attempt = null,
                    selectedPhotoRef = null,
                    selectedPhotoVersion = null
                )
            )
            return@transaction null
        }
        candidate
    }

    suspend fun getTask(id: String): GalleryVisionTaskEntity? = transaction { dao.getTask(id) }

    suspend fun write(ctx: ToolExecutionContext, instance: String = ""): ToolExecutionOutcome {
        val owner = ctx.caller.callerId
        val key = ctx.idempotencyKey
            ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotency key")

        val outcome = transaction {
            dao.getReceipt(owner, ctx.toolName, key)?.let { existing ->
                if (existing.hash != ctx.canonicalArgsHash) {
                    throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT, "Different arguments for existing idempotency key")
                }
                return@transaction ToolExecutionOutcome(
                    AapCodec.json.parseToJsonElement(existing.output).jsonObject,
                    replayed = true
                )
            }

            val output: JsonObject = when (ctx.toolName) {
                "gallery.prepare_vision" -> {
                    val intent = ctx.arguments["intent"]?.jsonPrimitive?.content?.trim().orEmpty()
                    if (intent.isBlank()) throw AapException(AapErrorType.INVALID_ARGUMENTS, "Blank intent")
                    val rawGoal = ctx.arguments["goal"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val goal = runCatching { GalleryVisionGoal.valueOf(rawGoal) }.getOrElse {
                        throw AapException(AapErrorType.INVALID_ARGUMENTS, "Unsupported vision goal: $rawGoal")
                    }
                    val targetOpaque = ctx.arguments["opaquePhotoId"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                    val candidateList = ctx.arguments["candidateOpaquePhotoIds"]?.jsonArray?.mapNotNull { elem ->
                        elem.jsonPrimitive.content.trim().takeIf { it.isNotEmpty() }
                    }?.distinct().orEmpty()
                    if (candidateList.size > MAX_PHOTOS_PER_TASK) {
                        throw AapException(AapErrorType.INVALID_ARGUMENTS, "candidateOpaquePhotoIds exceeds maximum $MAX_PHOTOS_PER_TASK")
                    }
                    val mergedCandidates = (listOfNotNull(targetOpaque) + candidateList).distinct().take(MAX_PHOTOS_PER_TASK)
                    val requestedMax = ctx.arguments["maxPhotos"]?.let { AapJsonNumbers.requireStrictInt(it, "maxPhotos") }
                        ?: maxOf(1, mergedCandidates.size)
                    val boundedMax = requestedMax.coerceIn(1, MAX_PHOTOS_PER_TASK)
                    val allowCrossAppWrites = ctx.arguments["allowCrossAppWrites"]?.jsonPrimitive?.booleanOrNull ?: false
                    if (instance.isBlank()) {
                        throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing app instance generation")
                    }
                    val now = clock()
                    val task = GalleryVisionTaskEntity(
                        id = UUID.randomUUID().toString(),
                        owner = owner,
                        intent = intent,
                        visionGoal = goal.name,
                        expires = now + TASK_TTL_MS,
                        phase = GalleryTaskPhase.PENDING_HANDOFF,
                        instance = instance,
                        issued = now,
                        targetOpaquePhotoId = mergedCandidates.firstOrNull(),
                        candidateOpaquePhotoIdsJson = if (mergedCandidates.isNotEmpty()) {
                            JsonArray(mergedCandidates.map(::JsonPrimitive)).toString()
                        } else {
                            null
                        },
                        maxPhotos = boundedMax,
                        allowCrossAppWrites = allowCrossAppWrites
                    )
                    dao.insertTask(task)
                    JsonObject(task.receipt() + ("resultTool" to JsonPrimitive("gallery.get_vision_result")))
                }
                "gallery.cancel_task" -> {
                    val taskId = ctx.arguments["taskId"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val existing = owned(taskId, owner)
                    if ("gallery.vision" !in ctx.caller.grantedPermissions) {
                        throw AapException(AapErrorType.PERMISSION_DENIED, "gallery.vision permission required")
                    }
                    val updated = if (existing.phase in setOf(GalleryTaskPhase.CANCELLED, GalleryTaskPhase.EXPIRED)) {
                        existing
                    } else {
                        dao.deleteMultiPhotoItemsForSession(existing.id)
                        existing.copy(
                            phase = GalleryTaskPhase.CANCELLED,
                            intent = "",
                            resultJson = null,
                            attempt = null,
                            selectedPhotoRef = null,
                            selectedPhotoVersion = null,
                            selectedPhotoRefsJson = null
                        ).also { dao.updateTask(it) }
                    }
                    updated.receipt()
                }
                else -> throw AapException(AapErrorType.TOOL_NOT_FOUND, "Unsupported write tool: ${ctx.toolName}")
            }

            dao.insertReceipt(
                GalleryReceiptEntity(
                    owner = owner,
                    tool = ctx.toolName,
                    key = key,
                    hash = ctx.canonicalArgsHash,
                    output = output.toString()
                )
            )
            ToolExecutionOutcome(output)
        }
        onTaskChanged()
        return outcome
    }

    suspend fun claim(id: String? = null): GalleryVisionTaskEntity? = transaction {
        val target = (if (id.isNullOrBlank()) dao.firstActiveTask() else dao.getTask(id)) ?: return@transaction null
        if (target.phase in terminalExceptReanalyzable) return@transaction null
        if (!isVisionGranted(target)) {
            dao.updateTask(
                target.copy(
                    phase = GalleryTaskPhase.CANCELLED,
                    intent = "",
                    resultJson = null,
                    attempt = null,
                    selectedPhotoRef = null,
                    selectedPhotoVersion = null
                )
            )
            return@transaction null
        }
        if (target.phase == GalleryTaskPhase.PENDING_HANDOFF) {
            target.copy(phase = GalleryTaskPhase.WAITING_SELECTION).also { dao.updateTask(it) }
        } else {
            target
        }
    }

    suspend fun beginVision(id: String, token: String): Boolean = transaction {
        val task = dao.getTask(id) ?: return@transaction false
        if (task.phase !in setOf(GalleryTaskPhase.WAITING_SELECTION, GalleryTaskPhase.COMPLETED, GalleryTaskPhase.ANALYZING) ||
            !isVisionGranted(task) ||
            clock() >= task.expires
        ) {
            return@transaction false
        }
        dao.updateTask(task.copy(phase = GalleryTaskPhase.ANALYZING, attempt = token, resultJson = null))
        true
    }

    suspend fun abortVisionAttempt(id: String, token: String) = transaction {
        val task = dao.getTask(id) ?: return@transaction
        if (task.phase == GalleryTaskPhase.ANALYZING && task.attempt == token) {
            dao.updateTask(
                task.copy(
                    phase = GalleryTaskPhase.WAITING_SELECTION,
                    resultJson = null,
                    attempt = null
                )
            )
        }
    }

    suspend fun validVision(id: String, token: String? = null): Boolean = transaction {
        val task = dao.getTask(id) ?: return@transaction false
        task.phase in setOf(GalleryTaskPhase.WAITING_SELECTION, GalleryTaskPhase.ANALYZING, GalleryTaskPhase.COMPLETED) &&
            (token == null || task.attempt == token) &&
            clock() < task.expires &&
            isVisionGranted(task)
    }

    suspend fun finishVision(
        id: String,
        token: String,
        photo: PhotoItem,
        value: JsonObject?,
        stillCurrent: () -> Boolean
    ): Boolean = transaction {
        val task = dao.getTask(id) ?: return@transaction false
        if (task.phase != GalleryTaskPhase.ANALYZING || task.attempt != token) return@transaction false
        val saved = value != null && isVisionGranted(task) && stillCurrent() && clock() < task.expires
        val updated = if (saved) {
            task.copy(
                phase = GalleryTaskPhase.COMPLETED,
                resultJson = value.toString(),
                attempt = null,
                visionVersion = task.visionVersion + 1,
                selectedPhotoRef = photo.stableRef,
                selectedPhotoVersion = photo.versionFingerprint
            )
        } else {
            task.copy(
                phase = GalleryTaskPhase.WAITING_SELECTION,
                resultJson = null,
                attempt = null
            )
        }
        dao.updateTask(updated)
        saved
    }

    suspend fun cancelFromUi(id: String) {
        transaction {
            val task = dao.getTask(id) ?: return@transaction
            dao.deleteMultiPhotoItemsForSession(id)
            if (task.phase !in setOf(GalleryTaskPhase.CANCELLED, GalleryTaskPhase.EXPIRED)) {
                dao.updateTask(
                    task.copy(
                        phase = GalleryTaskPhase.CANCELLED,
                        intent = "",
                        resultJson = null,
                        attempt = null,
                        selectedPhotoRef = null,
                        selectedPhotoVersion = null,
                        selectedPhotoRefsJson = null
                    )
                )
            }
        }
        onTaskChanged()
    }

    /**
     * Gallery 0.5: Unified transactional idempotency wrapper for virtual album write tools,
     * sharing `gallery_receipts` `(owner, tool, idempotencyKey)` and `IDEMPOTENCY_CONFLICT` enforcement!
     */
    suspend fun executeIdempotentWrite(
        ctx: ToolExecutionContext,
        block: suspend () -> JsonObject
    ): ToolExecutionOutcome {
        val owner = ctx.caller.callerId
        val key = ctx.idempotencyKey
            ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotency key")
        return transaction {
            dao.getReceipt(owner, ctx.toolName, key)?.let { existing ->
                if (existing.hash != ctx.canonicalArgsHash) {
                    throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT, "Different arguments for existing idempotency key")
                }
                return@transaction ToolExecutionOutcome(
                    AapCodec.json.parseToJsonElement(existing.output).jsonObject,
                    replayed = true
                )
            }
            val output = block()
            dao.insertReceipt(
                GalleryReceiptEntity(
                    owner = owner,
                    tool = ctx.toolName,
                    key = key,
                    hash = ctx.canonicalArgsHash,
                    output = output.toString()
                )
            )
            ToolExecutionOutcome(output)
        }
    }

    /**
     * Re-verifies task ownership, expiry, live Phone Agent grant, AND live photo access/version
     * right before returning sensitive vision results.
     */
    suspend fun visionResult(id: String, owner: String): JsonObject {
        val initial = transaction {
            val task = owned(id, owner)
            if (task.phase !in setOf(GalleryTaskPhase.CANCELLED, GalleryTaskPhase.EXPIRED) && !isVisionGranted(task)) {
                dao.deleteMultiPhotoItemsForSession(task.id)
                val cancelled = task.copy(
                    phase = GalleryTaskPhase.CANCELLED,
                    intent = "",
                    resultJson = null,
                    attempt = null,
                    selectedPhotoRef = null,
                    selectedPhotoVersion = null,
                    selectedPhotoRefsJson = null
                )
                dao.updateTask(cancelled)
                cancelled
            } else {
                task
            }
        }

        val photoPairs = initial.selectedPhotoVersionPairs()
        val live = if (initial.phase == GalleryTaskPhase.COMPLETED && photoPairs.isNotEmpty()) {
            var worstState = PhotoAccessCheckResult.ACCESSIBLE_MATCH
            for ((ref, ver) in photoPairs) {
                val state = runCatching {
                    photoAccessValidator(ref, ver)
                }.getOrDefault(PhotoAccessCheckResult.QUERY_FAILED)
                if (state == PhotoAccessCheckResult.DELETED_OR_REVOKED) {
                    worstState = PhotoAccessCheckResult.DELETED_OR_REVOKED
                    break
                } else if (state == PhotoAccessCheckResult.QUERY_FAILED) {
                    worstState = PhotoAccessCheckResult.QUERY_FAILED
                }
            }

            when (worstState) {
                PhotoAccessCheckResult.ACCESSIBLE_MATCH -> {
                    // Re-check live grant and expiry one final time after photo verification
                    transaction {
                        val fresh = dao.getTask(id) ?: initial
                        if (fresh.phase == GalleryTaskPhase.COMPLETED &&
                            clock() < fresh.expires &&
                            isVisionGranted(fresh)
                        ) {
                            fresh
                        } else {
                            fresh.copy(
                                phase = GalleryTaskPhase.CANCELLED,
                                intent = "",
                                resultJson = null,
                                attempt = null,
                                selectedPhotoRef = null,
                                selectedPhotoVersion = null,
                                selectedPhotoRefsJson = null
                            ).also { dao.updateTask(it) }
                        }
                    }
                }
                PhotoAccessCheckResult.DELETED_OR_REVOKED -> {
                    transaction {
                        val fresh = dao.getTask(id) ?: initial
                        fresh.copy(
                            phase = GalleryTaskPhase.CANCELLED,
                            intent = "",
                            resultJson = null,
                            attempt = null,
                            selectedPhotoRef = null,
                            selectedPhotoVersion = null,
                            selectedPhotoRefsJson = null
                        ).also { dao.updateTask(it) }
                    }
                }
                PhotoAccessCheckResult.QUERY_FAILED -> {
                    // Fail closed without falsely deleting stored records on transient MediaStore failure!
                    throw AapException(
                        AapErrorType.APP_UNAVAILABLE,
                        "Unable to verify live photo access right now; retry after gallery access recovers."
                    )
                }
            }
        } else {
            initial
        }

        val parsedResult = live.resultJson?.let { Json.parseToJsonElement(it).jsonObject } ?: emptyMap()
        val versionEntry = if (live.phase == GalleryTaskPhase.COMPLETED && live.visionVersion > 0) {
            mapOf("version" to JsonPrimitive(live.visionVersion))
        } else {
            emptyMap()
        }
        return JsonObject(live.receipt() + parsedResult + versionEntry)
    }

    companion object {
        const val TASK_TTL_MS: Long = 30L * 60_000L
        const val MAX_PHOTOS_PER_TASK: Int = 8
        private val terminalExceptReanalyzable = setOf(
            GalleryTaskPhase.CANCELLED,
            GalleryTaskPhase.FAILED,
            GalleryTaskPhase.EXPIRED
        )
    }
}
