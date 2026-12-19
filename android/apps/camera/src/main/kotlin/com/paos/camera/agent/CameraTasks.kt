package com.paos.camera.agent

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import com.paos.camera.ai.AiAnalysisStatus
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
    val result: String? = null
) {
    fun receipt() = buildJsonObject {
        put("taskId", id)
        put("status", phase.name)
        put("expiresAtMs", expires)
    }
}

@Entity(primaryKeys = ["owner","tool","key"])
data class Receipt(val owner: String, val tool: String, val key: String, val hash: String, val output: String)

@Dao
interface TaskDao {
    @Insert suspend fun insert(task: PhotoTask)
    @Insert suspend fun record(row: Receipt)
    @Update suspend fun update(task: PhotoTask)
    @Query("SELECT * FROM Receipt WHERE owner=:owner AND tool=:tool AND `key`=:key")
    suspend fun receipt(owner: String, tool: String, key: String): Receipt?
    @Query("SELECT * FROM PhotoTask WHERE id=:id") suspend fun get(id: String): PhotoTask?
    @Query("SELECT * FROM PhotoTask WHERE phase IN ('PENDING_HANDOFF','WAITING_ANALYSIS','ANALYZING','WAITING_CAPTURE') ORDER BY rowid LIMIT 1")
    suspend fun first(): PhotoTask?
    @Query("UPDATE PhotoTask SET phase='EXPIRED', intent='' WHERE expires<=:now AND phase IN ('PENDING_HANDOFF','WAITING_ANALYSIS','ANALYZING','WAITING_CAPTURE')")
    suspend fun expire(now: Long)
}

@Database(entities = [PhotoTask::class, Receipt::class], version = 1, exportSchema = false)
abstract class TaskDatabase : RoomDatabase() {
    abstract fun tasks(): TaskDao
}

class CameraTasks(
    context: Context,
    databaseName: String = "camera-tasks.db",
    private val clock: () -> Long = System::currentTimeMillis
) : AutoCloseable {
    private val db = Room.databaseBuilder(context.applicationContext, TaskDatabase::class.java, databaseName)
        .addCallback(object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                // A fresh process cannot inherit verified controls or an in-flight upload.
                db.execSQL("UPDATE PhotoTask SET phase='WAITING_ANALYSIS' WHERE phase IN ('ANALYZING','WAITING_CAPTURE')")
            }
        }).build()
    private val dao by lazy { db.tasks() }
    @Volatile var onClosed: (String) -> Unit = {}

    override fun close() = db.close()

    private suspend fun <T> transaction(block: suspend () -> T): T = db.withTransaction {
        dao.expire(clock())
        block()
    }

    suspend fun next() = transaction { dao.first() }

    suspend fun claim(accept: (PhotoTask) -> Boolean) = transaction {
        val task = dao.first() ?: return@transaction
        if (accept(task)) dao.update(task.copy(phase = Phase.WAITING_ANALYSIS))
    }

    suspend fun result(id: String, owner: String) = transaction {
        val t = owned(id, owner)
        t.result?.let { AapCodec.json.parseToJsonElement(it).jsonObject } ?: t.receipt()
    }

    private suspend fun owned(id: String, owner: String) = dao.get(id)?.takeIf { it.owner == owner }
        ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Unknown task")

    suspend fun write(ctx: ToolExecutionContext): ToolExecutionOutcome {
        val owner = ctx.caller.callerId
        val key = ctx.idempotencyKey ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing key")
        val out = transaction {
            dao.receipt(owner, ctx.toolName, key)?.let {
                if (it.hash != ctx.canonicalArgsHash) throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT, "Different arguments")
                return@transaction ToolExecutionOutcome(AapCodec.json.parseToJsonElement(it.output).jsonObject, true)
            }
            val t = if (ctx.toolName == "camera.prepare") {
                val intent = ctx.arguments.getValue("intent").jsonPrimitive.content.trim()
                if (intent.isBlank()) throw AapException(AapErrorType.INVALID_ARGUMENTS, "Blank intent")
                PhotoTask(UUID.randomUUID().toString(), owner, intent, clock() + 30 * 60_000L).also { dao.insert(it) }
            } else {
                val old = owned(ctx.arguments.getValue("taskId").jsonPrimitive.content, owner)
                if (old.phase in terminal) old else old.copy(phase = Phase.CANCELLED, intent = "").also { dao.update(it) }
            }
            val output = t.receipt()
            dao.record(Receipt(owner, ctx.toolName, key, ctx.canonicalArgsHash, output.toString()))
            ToolExecutionOutcome(output)
        }
        if (out.output["status"]?.jsonPrimitive?.content in listOf("CANCELLED","EXPIRED"))
            onClosed(out.output.getValue("taskId").jsonPrimitive.content)
        return out
    }

    suspend fun transition(id: String, phase: Phase, photo: CapturedPhotoInfo? = null, ai: AiAnalysisStatus = AiAnalysisStatus.IDLE, edited: Boolean = false) {
        require((phase == Phase.COMPLETED) == (photo != null))
        val closed = transaction {
            val t = dao.get(id) ?: return@transaction true
            if (t.phase in terminal) return@transaction true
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
            dao.update(next.copy(result = result))
            phase in terminal
        }
        if (closed) onClosed(id)
    }

    private val terminal = setOf(Phase.COMPLETED, Phase.CANCELLED, Phase.FAILED, Phase.EXPIRED)
}
