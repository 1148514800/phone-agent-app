package com.paos.camera.agent

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import com.paos.camera.ai.AiAnalysisStatus
import com.paos.camera.control.ControlVerificationSnapshot
import androidx.room.migration.Migration
import com.paos.camera.model.CaptureMetadataStatus
import com.paos.camera.model.CapturedPhotoInfo
import com.paos.protocol.*
import java.util.UUID
import kotlinx.serialization.json.*

enum class Phase {
    PENDING_HANDOFF, WAITING_ANALYSIS, ANALYZING, WAITING_CAPTURE, COMPLETED, CANCELLED, FAILED, EXPIRED
}

@Entity
data class PhotoTask(
    @PrimaryKey val id: String, val owner: String, val intent: String,
    val expires: Long, val phase: Phase = Phase.PENDING_HANDOFF,
    val result: String? = null,
    val visionGoal: String? = null, val instance: String? = null,
    val issued: Long? = null, val attempt: String? = null,
    val visionVersion: Int = 0
) {
    fun receipt() = buildJsonObject {
        put("taskId", id)
        put("status", phase.name)
        put("expiresAtMs", expires)
    }
}

@Entity(primaryKeys = ["owner","tool","key"])
data class Receipt(val owner: String, val tool: String, val key: String, val hash: String, val output: String)

enum class CommandStatus { WAITING_FOREGROUND, WAITING_AUTHORIZATION, EXECUTING, VERIFYING, APPLIED, PARTIAL, FAILED, CANCELLED, EXPIRED }

@Entity
data class PhotoCommand(
    @PrimaryKey val commandId: String, val taskId: String, val instance: String,
    val issued: Long, val tool: String, val args: String,
    val status: CommandStatus = CommandStatus.WAITING_FOREGROUND,
    val session: String = "", val detail: String = ""
) {
    val analysis get() = tool == "camera.analyze_scene"
    val permission get() = if (analysis) "camera.analyze" else "camera.control"
    fun summary() = buildJsonObject {
        put("commandId", commandId)
        put("commandStatus", status.name)
        put("tool", tool)
        put("detail", detail)
        put("session", session)
    }
}

@Dao
interface TaskDao {
    @Insert suspend fun enqueue(row: PhotoCommand)
    @Update suspend fun update(row: PhotoCommand)
    @Query("SELECT * FROM PhotoCommand WHERE taskId=:id ORDER BY rowid")
    suspend fun commands(id: String): List<PhotoCommand>
    @Query("UPDATE PhotoCommand SET status=:status, args='' WHERE taskId=:id AND status IN ('WAITING_FOREGROUND','WAITING_AUTHORIZATION','EXECUTING','VERIFYING')")
    suspend fun stop(id: String, status: CommandStatus)
    @Query("UPDATE PhotoCommand SET status='EXPIRED', args='' WHERE taskId IN (SELECT id FROM PhotoTask WHERE phase='EXPIRED') AND status IN ('WAITING_FOREGROUND','WAITING_AUTHORIZATION','EXECUTING','VERIFYING')")
    suspend fun expireCommands()

    @Insert suspend fun insert(task: PhotoTask)
    @Insert suspend fun record(row: Receipt)
    @Update suspend fun update(task: PhotoTask)
    @Query("SELECT * FROM Receipt WHERE owner=:owner AND tool=:tool AND `key`=:key")
    suspend fun receipt(owner: String, tool: String, key: String): Receipt?
    @Query("SELECT * FROM PhotoTask WHERE id=:id") suspend fun get(id: String): PhotoTask?
    @Query("SELECT * FROM PhotoTask WHERE phase IN ('PENDING_HANDOFF','WAITING_ANALYSIS','ANALYZING','WAITING_CAPTURE') ORDER BY (phase='PENDING_HANDOFF'), rowid LIMIT 1")
    suspend fun first(): PhotoTask?
    @Query("UPDATE PhotoTask SET phase='EXPIRED', intent='', result=NULL, attempt=NULL WHERE expires<=:now AND (phase IN ('PENDING_HANDOFF','WAITING_ANALYSIS','ANALYZING','WAITING_CAPTURE') OR (visionGoal IS NOT NULL AND phase='COMPLETED'))")
    suspend fun expire(now: Long): Int
}

@Database(entities = [PhotoTask::class, Receipt::class, PhotoCommand::class], version = 4, exportSchema = false)
abstract class TaskDatabase : RoomDatabase() {
    abstract fun tasks(): TaskDao
}

class CameraTasks(
    context: Context,
    databaseName: String = "camera-tasks.db",
    private val clock: () -> Long = System::currentTimeMillis
) : AutoCloseable {
    private val app = context.applicationContext
    fun authorized(c: PhotoCommand) = checkGrant(c.instance, c.issued, c.permission)
    private fun checkGrant(instance: String, issued: Long, permission: String): Boolean = runCatching {
        val provider = app.packageManager.resolveContentProvider("com.paos.phoneagent.grants", 0)
        if (provider?.packageName != "com.paos.phoneagent" ||
            app.packageManager.checkSignatures(app.packageName, provider.packageName) !=
                android.content.pm.PackageManager.SIGNATURE_MATCH) return false
        val extras = android.os.Bundle().apply {
            putString("instance", instance)
            putString("base", "camera.write")
            putLong("issued", issued)
        }
        app.contentResolver.call(android.net.Uri.parse("content://com.paos.phoneagent.grants"),
            "check", permission, extras)?.getBoolean("allowed") == true
    }.getOrDefault(false)

    private val db = Room.databaseBuilder(context.applicationContext, TaskDatabase::class.java, databaseName)
        .addMigrations(object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE PhotoCommand (commandId TEXT NOT NULL PRIMARY KEY,
                    taskId TEXT NOT NULL, instance TEXT NOT NULL, issued INTEGER NOT NULL, tool TEXT NOT NULL,
                    args TEXT NOT NULL, status TEXT NOT NULL, session TEXT NOT NULL, detail TEXT NOT NULL)""")
            }
        })
        .addMigrations(object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (name in listOf("visionGoal", "instance", "attempt"))
                    db.execSQL("ALTER TABLE PhotoTask ADD COLUMN $name TEXT")
                db.execSQL("ALTER TABLE PhotoTask ADD COLUMN issued INTEGER")
            }
        })
        .addMigrations(object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE PhotoTask ADD COLUMN visionVersion INTEGER NOT NULL DEFAULT 0")
            }
        })
        .addCallback(object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE PhotoCommand SET status='CANCELLED', args='', detail='restart' WHERE status IN ('EXECUTING','VERIFYING','WAITING_AUTHORIZATION')")
                // A fresh process cannot inherit verified controls or an in-flight upload.
                db.execSQL("UPDATE PhotoTask SET phase='WAITING_ANALYSIS' WHERE phase IN ('ANALYZING','WAITING_CAPTURE')")
            }
        }).build()
    private val dao by lazy { db.tasks() }
    @Volatile var onQueued: () -> Unit = {}
    @Volatile var onClosed: (String) -> Unit = {}

    override fun close() = db.close()

    private suspend fun <T> transaction(block: suspend () -> T): T = db.withTransaction {
        if (dao.expire(clock()) > 0) dao.expireCommands()
        block()
    }

    suspend fun next() = transaction { dao.first() }

    suspend fun pending(id: String) = transaction {
        dao.commands(id).firstOrNull { it.status == CommandStatus.WAITING_FOREGROUND }
    }

    suspend fun failCommand(c: PhotoCommand, session: String) = transaction {
        val live = dao.commands(c.taskId).firstOrNull { it.commandId == c.commandId } ?: return@transaction
        if (live.session == session && live.status in setOf(CommandStatus.EXECUTING, CommandStatus.VERIFYING))
            dao.update(live.copy(status = CommandStatus.FAILED, args = "", detail = "invalid"))
    }

    suspend fun advance(c: PhotoCommand, status: CommandStatus, session: String, detail: String = "") = transaction {
        val task = dao.get(c.taskId) ?: return@transaction null
        if (task.phase in terminal || task.phase == Phase.PENDING_HANDOFF ||
            dao.commands(c.taskId).none { it == c } || c.session.isNotEmpty() && c.session != session) return@transaction null
        val valid = when (c.status) {
            CommandStatus.WAITING_FOREGROUND -> status in setOf(CommandStatus.EXECUTING, CommandStatus.WAITING_AUTHORIZATION,
                CommandStatus.CANCELLED, CommandStatus.EXPIRED)
            CommandStatus.WAITING_AUTHORIZATION -> status in setOf(CommandStatus.EXECUTING, CommandStatus.CANCELLED)
            CommandStatus.EXECUTING, CommandStatus.VERIFYING -> status in setOf(CommandStatus.VERIFYING,
                CommandStatus.APPLIED, CommandStatus.PARTIAL, CommandStatus.FAILED, CommandStatus.CANCELLED)
            else -> false
        }
        if (!valid || session.isBlank()) return@transaction null
        val done = status !in setOf(CommandStatus.EXECUTING, CommandStatus.VERIFYING, CommandStatus.WAITING_AUTHORIZATION)
        c.copy(status = status, session = session, detail = detail, args = if (done) "" else c.args).also { dao.update(it) }
    }

    suspend fun claim(id: String? = null, accept: (PhotoTask) -> Boolean) = transaction {
        val task = (if (id == null) dao.first() else dao.get(id)) ?: return@transaction false
        val previous = dao.first()
        if (task.phase in terminal) return@transaction false
        if (task.visionGoal != null && !visionGranted(task)) {
            dao.update(task.copy(phase = Phase.CANCELLED, intent = "", result = null, attempt = null))
            return@transaction false
        }
        if (!accept(task)) return@transaction false
        if (previous != null && previous.id != task.id && previous.phase != Phase.PENDING_HANDOFF) {
            dao.update(previous.copy(phase = Phase.PENDING_HANDOFF))
            dao.stop(previous.id, CommandStatus.CANCELLED)
        }
        dao.update(task.copy(phase = Phase.WAITING_ANALYSIS))
        true
    }

    suspend fun result(id: String, owner: String) = transaction {
        val t = owned(id, owner)
        if (t.visionGoal != null) throw AapException(AapErrorType.INVALID_ARGUMENTS, "Use get_vision_result")
        val base = t.result?.let { AapCodec.json.parseToJsonElement(it).jsonObject } ?: t.receipt()
        val save = when (t.phase) {
            Phase.COMPLETED -> "SAVED"
            Phase.FAILED -> "CAPTURE_OR_SAVE_FAILED"
            else -> "NOT_SAVED"
        }
        JsonObject(base + mapOf("saveStatus" to JsonPrimitive(save),
            "commands" to JsonArray(dao.commands(id).map { it.summary() })))
    }

    private suspend fun owned(id: String, owner: String) = dao.get(id)?.takeIf { it.owner == owner }
        ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Unknown task")

    suspend fun write(ctx: ToolExecutionContext, instance: String = ""): ToolExecutionOutcome {
        val owner = ctx.caller.callerId
        val key = ctx.idempotencyKey ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing key")
        val out = transaction {
            dao.receipt(owner, ctx.toolName, key)?.let {
                if (it.hash != ctx.canonicalArgsHash) throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT, "Different arguments")
                return@transaction ToolExecutionOutcome(AapCodec.json.parseToJsonElement(it.output).jsonObject, true)
            }
            if (ctx.toolName in commandTools) {
                val t = owned(ctx.arguments.getValue("taskId").jsonPrimitive.content, owner)
                if (t.visionGoal != null || t.phase in terminal || instance.isBlank() || dao.commands(t.id).size >= 16)
                    throw AapException(AapErrorType.INVALID_ARGUMENTS, "Inactive task or command limit")
                validateCommand(ctx.toolName, ctx.arguments)
                val cmd = PhotoCommand(UUID.randomUUID().toString(), t.id, instance, clock(), ctx.toolName, ctx.arguments.toString())
                dao.enqueue(cmd)
                val receipt = JsonObject(t.receipt() + mapOf("status" to JsonPrimitive(cmd.status.name), "commandId" to JsonPrimitive(cmd.commandId)))
                dao.record(Receipt(owner, ctx.toolName, key, ctx.canonicalArgsHash, receipt.toString()))
                return@transaction ToolExecutionOutcome(receipt)
            }
            val vision = ctx.toolName == "camera.prepare_vision"
            val t = if (vision || ctx.toolName == "camera.prepare") {
                val intent = ctx.arguments.getValue("intent").jsonPrimitive.content.trim()
                if (intent.isBlank()) throw AapException(AapErrorType.INVALID_ARGUMENTS, "Blank intent")
                val now = clock()
                val task = PhotoTask(UUID.randomUUID().toString(), owner, intent, now + 30 * 60_000L)
                (if (vision) task.copy(visionGoal = ctx.arguments.getValue("goal").jsonPrimitive.content,
                    instance = instance, issued = now) else task).also { dao.insert(it) }
            } else {
                val old = owned(ctx.arguments.getValue("taskId").jsonPrimitive.content, owner)
                if (old.visionGoal != null && "camera.vision" !in ctx.caller.grantedPermissions)
                    throw AapException(AapErrorType.PERMISSION_DENIED, "Vision permission required")
                if (old.phase in terminal && !(old.visionGoal != null && old.phase == Phase.COMPLETED)) old
                else old.copy(phase = Phase.CANCELLED, intent = "", result = null, attempt = null).also {
                    dao.update(it)
                    dao.stop(it.id, CommandStatus.CANCELLED)
                }
            }
            val output = if (vision) JsonObject(t.receipt() + ("resultTool" to JsonPrimitive("camera.get_vision_result")))
                else t.receipt()
            dao.record(Receipt(owner, ctx.toolName, key, ctx.canonicalArgsHash, output.toString()))
            ToolExecutionOutcome(output)
        }
        if (out.output["status"]?.jsonPrimitive?.content in listOf("CANCELLED","EXPIRED"))
            onClosed(out.output.getValue("taskId").jsonPrimitive.content)
        if (!out.replayed && ctx.toolName in commandTools) onQueued()
        return out
    }

    suspend fun transition(id: String, phase: Phase, photo: CapturedPhotoInfo? = null, ai: AiAnalysisStatus = AiAnalysisStatus.IDLE, edited: Boolean = false, verification: ControlVerificationSnapshot? = null) {
        require((phase == Phase.COMPLETED) == (photo != null))
        val closed = transaction {
            val t = dao.get(id) ?: return@transaction true
            if (t.visionGoal != null && phase != Phase.CANCELLED) return@transaction false
            if (t.phase in terminal && !(t.visionGoal != null && t.phase == Phase.COMPLETED)) return@transaction true
            if (phase == Phase.PENDING_HANDOFF || t.phase == Phase.PENDING_HANDOFF || t.phase == phase) return@transaction false
            val next = t.copy(phase = phase, intent = if (phase in terminal) "" else t.intent)
            val result = photo?.let {
                buildJsonObject {
                    next.receipt().forEach { (k,v) -> put(k,v) }
                    put("photoId", it.displayName)
                    put("capturedAt", it.capturedAtIso)
                    put("aiStatus", ai.name)
                    put("manuallyEdited", edited)
                    put("metadataStatus", it.captureMetadataStatus.name)
                    put("saveStatus", "SAVED")
                    put("stillVerification", if (it.captureMetadataStatus == CaptureMetadataStatus.MATCHED_EXACT)
                        verification?.compactSummaryWithEv() ?: "UNVERIFIED" else "UNVERIFIED")
                    if (it.captureMetadataStatus == CaptureMetadataStatus.MATCHED_EXACT) {
                        val m = it.captureMetadata
                        m?.sensorExposureTimeNs?.let { v -> put("shutterNs", v) }
                        m?.sensorSensitivityIso?.let { v -> put("iso", v) }
                        m?.lensFocusDistanceDiopters?.takeIf { v -> v.isFinite() }?.let { v -> put("focusDiopters", v) }
                        m?.awbMode?.let { v -> put("whiteBalance", v) }
                        m?.aeExposureCompensation?.let { v -> put("evSteps", v) }
                    }
                }.toString()
            }
            if (phase in terminal) dao.stop(id, CommandStatus.CANCELLED)
            dao.update(next.copy(result = result, attempt = null))
            phase in terminal
        }
        if (closed) onClosed(id)
    }

    private fun visionGranted(t: PhotoTask) = t.instance != null && t.issued != null &&
        checkGrant(t.instance, t.issued, "camera.vision")

    suspend fun visionResult(id: String, owner: String) = transaction {
        val task = owned(id, owner)
        if (task.visionGoal == null) throw AapException(AapErrorType.INVALID_ARGUMENTS, "Not a vision task")
        val live = if (task.phase !in setOf(Phase.CANCELLED, Phase.EXPIRED) && !visionGranted(task))
            task.copy(phase = Phase.CANCELLED, intent = "", result = null, attempt = null).also { dao.update(it) }
        else task
        val parsedResult = live.result?.let { Json.parseToJsonElement(it).jsonObject } ?: emptyMap()
        val versionEntry = if (live.phase == Phase.COMPLETED && live.visionVersion > 0) {
            mapOf("version" to JsonPrimitive(live.visionVersion))
        } else {
            emptyMap()
        }
        JsonObject(live.receipt() + parsedResult + versionEntry)
    }

    suspend fun validCommand(c: PhotoCommand) = transaction {
        dao.get(c.taskId)?.phase in setOf(Phase.ANALYZING, Phase.WAITING_ANALYSIS, Phase.WAITING_CAPTURE) &&
            dao.commands(c.taskId).any { it.commandId == c.commandId && it.session == c.session &&
                it.status in setOf(CommandStatus.EXECUTING, CommandStatus.VERIFYING) } && authorized(c)
    }

    suspend fun beginVision(id: String, token: String) = transaction {
        val t = dao.get(id) ?: return@transaction false
        if (t.visionGoal == null || t.phase !in setOf(Phase.WAITING_ANALYSIS, Phase.COMPLETED, Phase.ANALYZING) ||
            !visionGranted(t)) return@transaction false
        dao.update(t.copy(phase = Phase.ANALYZING, attempt = token, result = null))
        true
    }

    suspend fun validVision(id: String, token: String? = null) = transaction {
        val task = dao.get(id) ?: return@transaction false
        task.visionGoal != null && task.phase in setOf(Phase.WAITING_ANALYSIS, Phase.ANALYZING, Phase.COMPLETED) &&
            (token == null || task.attempt == token) && visionGranted(task)
    }

    suspend fun finishVision(id: String, token: String, value: JsonObject?, current: () -> Boolean) = transaction {
        val task = dao.get(id) ?: return@transaction false
        if (task.visionGoal == null || task.phase != Phase.ANALYZING || task.attempt != token) return@transaction false
        val saved = value != null && visionGranted(task) && current() && clock() < task.expires
        dao.update(task.copy(
            phase = if (saved) Phase.COMPLETED else Phase.WAITING_ANALYSIS,
            result = if (saved) value.toString() else null,
            attempt = null,
            visionVersion = if (saved) task.visionVersion + 1 else task.visionVersion
        ))
        saved
    }

    private val terminal = setOf(Phase.COMPLETED, Phase.CANCELLED, Phase.FAILED, Phase.EXPIRED)
}
