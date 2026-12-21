package com.paos.gallery.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.paos.gallery.ai.ParsedGalleryVisionOutput
import com.paos.gallery.model.AnalysisRecordStatus
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.StructuredFieldEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

enum class GalleryTaskPhase {
    PENDING_HANDOFF,
    WAITING_SELECTION,
    ANALYZING,
    COMPLETED,
    CANCELLED,
    FAILED,
    EXPIRED
}

@Entity(tableName = "photo_analyses")
data class PhotoAnalysisEntity(
    @PrimaryKey val stableRef: String,
    val versionFingerprint: String,
    val goal: String,
    val status: String,
    val description: String,
    val scene: String,
    val objectsJson: String,
    val ocrText: String,
    val tagsJson: String,
    val fieldsJson: String,
    val uncertainty: String,
    val needsConfirmation: Boolean,
    val modelName: String,
    val analyzedAtEpochMs: Long,
    val sourceId: String,
    val analysisVersion: Int
)

@Entity(tableName = "gallery_tasks")
data class GalleryVisionTaskEntity(
    @PrimaryKey val id: String,
    val owner: String,
    val intent: String,
    val visionGoal: String,
    val expires: Long,
    val phase: GalleryTaskPhase = GalleryTaskPhase.PENDING_HANDOFF,
    val resultJson: String? = null,
    val instance: String,
    val issued: Long,
    val attempt: String? = null,
    val visionVersion: Int = 0,
    val selectedPhotoRef: String? = null,
    val selectedPhotoVersion: String? = null
) {
    fun receipt(): JsonObject = buildJsonObject {
        put("taskId", id)
        put("status", phase.name)
        put("expiresAtMs", expires)
    }
}

@Entity(tableName = "gallery_receipts", primaryKeys = ["owner", "tool", "key"])
data class GalleryReceiptEntity(
    val owner: String,
    val tool: String,
    val key: String,
    val hash: String,
    val output: String
)

@Dao
interface GalleryDao {
    @Query("SELECT * FROM photo_analyses ORDER BY analyzedAtEpochMs DESC")
    fun observeAllAnalyses(): Flow<List<PhotoAnalysisEntity>>

    @Query("SELECT * FROM photo_analyses ORDER BY analyzedAtEpochMs DESC")
    suspend fun listAllAnalyses(): List<PhotoAnalysisEntity>

    @Query("SELECT * FROM photo_analyses WHERE stableRef = :stableRef")
    suspend fun getAnalysis(stableRef: String): PhotoAnalysisEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAnalysis(entity: PhotoAnalysisEntity)

    @Query("DELETE FROM photo_analyses WHERE stableRef = :stableRef")
    suspend fun deleteAnalysis(stableRef: String): Int

    @Query("DELETE FROM photo_analyses WHERE stableRef NOT IN (:validRefs)")
    suspend fun deleteAnalysesNotIn(validRefs: List<String>): Int

    @Query("DELETE FROM photo_analyses")
    suspend fun deleteAllAnalyses(): Int

    // AAP Vision Tasks & Idempotency Receipts
    @Insert
    suspend fun insertTask(task: GalleryVisionTaskEntity)

    @Update
    suspend fun updateTask(task: GalleryVisionTaskEntity)

    @Query("SELECT * FROM gallery_tasks WHERE id = :id")
    suspend fun getTask(id: String): GalleryVisionTaskEntity?

    @Query("SELECT * FROM gallery_tasks WHERE phase IN ('PENDING_HANDOFF','WAITING_SELECTION','ANALYZING') ORDER BY (phase='PENDING_HANDOFF'), rowid LIMIT 1")
    suspend fun firstActiveTask(): GalleryVisionTaskEntity?

    @Query("SELECT * FROM gallery_tasks WHERE selectedPhotoRef IS NOT NULL AND phase = 'COMPLETED'")
    suspend fun listCompletedTasksWithPhoto(): List<GalleryVisionTaskEntity>

    @Query("UPDATE gallery_tasks SET phase = 'EXPIRED', intent = '', resultJson = NULL, attempt = NULL WHERE expires <= :now AND phase IN ('PENDING_HANDOFF','WAITING_SELECTION','ANALYZING','COMPLETED')")
    suspend fun expireTasks(now: Long): Int

    @Insert
    suspend fun insertReceipt(receipt: GalleryReceiptEntity)

    @Query("SELECT * FROM gallery_receipts WHERE owner = :owner AND tool = :tool AND `key` = :key")
    suspend fun getReceipt(owner: String, tool: String, key: String): GalleryReceiptEntity?
}

@Database(
    entities = [PhotoAnalysisEntity::class, GalleryVisionTaskEntity::class, GalleryReceiptEntity::class],
    version = 1,
    exportSchema = false
)
abstract class GalleryDatabase : RoomDatabase() {
    abstract fun galleryDao(): GalleryDao

    companion object {
        fun build(context: Context, dbName: String = "gallery-data.db"): GalleryDatabase =
            Room.databaseBuilder(context.applicationContext, GalleryDatabase::class.java, dbName)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        // A fresh process cannot inherit an in-flight cloud upload.
                        db.execSQL("UPDATE gallery_tasks SET phase = 'WAITING_SELECTION', attempt = NULL WHERE phase = 'ANALYZING'")
                    }
                })
                .build()
    }
}

/**
 * Local analysis record repository managing version-bound AI photo analyses,
 * automatic invalidation on photo deletion/modification/permission revocation,
 * and honest local text/tag search over analyzed records only.
 */
class GalleryAnalysisRepository(
    private val db: GalleryDatabase,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val dao = db.galleryDao()
    private val json = Json { ignoreUnknownKeys = true }

    fun observeValidAnalyses(): Flow<Map<String, PhotoAnalysisRecord>> =
        dao.observeAllAnalyses().map { list ->
            list.filter { it.status == AnalysisRecordStatus.ANALYZED.name }
                .associate { it.stableRef to it.toDomain() }
        }

    suspend fun listValidAnalyses(): List<PhotoAnalysisRecord> =
        dao.listAllAnalyses()
            .filter { it.status == AnalysisRecordStatus.ANALYZED.name }
            .map { it.toDomain() }

    suspend fun getValidAnalysisFor(photo: PhotoItem): PhotoAnalysisRecord? {
        val entity = dao.getAnalysis(photo.stableRef) ?: return null
        if (entity.status != AnalysisRecordStatus.ANALYZED.name) return null
        if (entity.versionFingerprint != photo.versionFingerprint) {
            dao.deleteAnalysis(photo.stableRef)
            return null
        }
        return entity.toDomain()
    }

    suspend fun saveAnalysis(
        photo: PhotoItem,
        goal: GalleryVisionGoal,
        parsed: ParsedGalleryVisionOutput,
        modelName: String
    ): PhotoAnalysisRecord = db.withTransaction {
        val prev = dao.getAnalysis(photo.stableRef)
        val nextVersion = if (prev != null && prev.versionFingerprint == photo.versionFingerprint) {
            prev.analysisVersion + 1
        } else {
            1
        }
        val entity = PhotoAnalysisEntity(
            stableRef = photo.stableRef,
            versionFingerprint = photo.versionFingerprint,
            goal = goal.name,
            status = AnalysisRecordStatus.ANALYZED.name,
            description = parsed.description,
            scene = parsed.scene,
            objectsJson = JsonArray(parsed.objects.map(::JsonPrimitive)).toString(),
            ocrText = parsed.ocrText,
            tagsJson = JsonArray(parsed.tags.map(::JsonPrimitive)).toString(),
            fieldsJson = parsed.fieldsJsonArray.toString(),
            uncertainty = parsed.uncertainty,
            needsConfirmation = parsed.needsConfirmation,
            modelName = modelName.trim(),
            analyzedAtEpochMs = clock(),
            sourceId = parsed.sourceId,
            analysisVersion = nextVersion
        )
        dao.upsertAnalysis(entity)
        entity.toDomain()
    }

    /**
     * Reconciles stored local analyses and completed AAP vision tasks against currently accessible photos.
     * Immediately removes/invalidates records for any photo that was deleted, modified (version changed),
     * or lost access permission (revoked or removed from partial photo selection)!
     */
    suspend fun reconcileWithAccessiblePhotos(accessiblePhotos: List<PhotoItem>): Int = db.withTransaction {
        val liveVersions = accessiblePhotos.associate { it.stableRef to it.versionFingerprint }
        var removed = 0
        if (liveVersions.isEmpty()) {
            removed = dao.deleteAllAnalyses()
        } else {
            val allStored = dao.listAllAnalyses()
            for (row in allStored) {
                val liveVer = liveVersions[row.stableRef]
                if (liveVer == null || liveVer != row.versionFingerprint) {
                    removed += dao.deleteAnalysis(row.stableRef)
                }
            }
        }
        // Also invalidate any completed AAP vision task whose backing photo was deleted/modified/revoked!
        val completedTasks = dao.listCompletedTasksWithPhoto()
        for (task in completedTasks) {
            val ref = task.selectedPhotoRef ?: continue
            val liveVer = liveVersions[ref]
            if (liveVer == null || liveVer != task.selectedPhotoVersion) {
                dao.updateTask(
                    task.copy(
                        phase = GalleryTaskPhase.CANCELLED,
                        intent = "",
                        resultJson = null,
                        attempt = null,
                        selectedPhotoRef = null,
                        selectedPhotoVersion = null
                    )
                )
            }
        }
        removed
    }

    suspend fun deleteAnalysis(stableRef: String): Int = dao.deleteAnalysis(stableRef)

    suspend fun clearAllAnalyses(): Int = dao.deleteAllAnalyses()

    /**
     * Searches strictly across currently valid analyzed records (description, scene, objects, ocrText, tags).
     * Never matches unanalyzed photos!
     */
    fun filterAnalyzedPhotos(
        query: String,
        accessiblePhotos: List<PhotoItem>,
        analysesByRef: Map<String, PhotoAnalysisRecord>
    ): List<PhotoItem> {
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return accessiblePhotos
        return accessiblePhotos.filter { photo ->
            val rec = analysesByRef[photo.stableRef] ?: return@filter false
            if (rec.status != AnalysisRecordStatus.ANALYZED || rec.versionFingerprint != photo.versionFingerprint) {
                return@filter false
            }
            val haystack = buildString {
                append(rec.description).append(' ')
                append(rec.scene).append(' ')
                append(rec.ocrText).append(' ')
                append(rec.tags.joinToString(" ")).append(' ')
                append(rec.objects.joinToString(" ")).append(' ')
                append(rec.fields.joinToString(" ") { it.item })
            }.lowercase()
            tokens.all { it in haystack }
        }
    }

    private fun PhotoAnalysisEntity.toDomain(): PhotoAnalysisRecord {
        fun decodeStrings(raw: String): List<String> = runCatching {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
        }.getOrDefault(emptyList())

        val decodedFields = runCatching {
            json.parseToJsonElement(fieldsJson).jsonArray.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val item = obj["item"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                StructuredFieldEntry(
                    item = item,
                    date = obj["date"]?.jsonPrimitive?.contentOrNull,
                    time = obj["time"]?.jsonPrimitive?.contentOrNull,
                    end = obj["end"]?.jsonPrimitive?.contentOrNull,
                    location = obj["location"]?.jsonPrimitive?.contentOrNull,
                    zone = obj["zone"]?.jsonPrimitive?.contentOrNull,
                    due = obj["due"]?.jsonPrimitive?.contentOrNull
                )
            }
        }.getOrDefault(emptyList())

        return PhotoAnalysisRecord(
            stableRef = stableRef,
            versionFingerprint = versionFingerprint,
            goal = runCatching { GalleryVisionGoal.valueOf(goal) }.getOrDefault(GalleryVisionGoal.DESCRIBE),
            status = runCatching { AnalysisRecordStatus.valueOf(status) }.getOrDefault(AnalysisRecordStatus.ANALYZED),
            description = description,
            scene = scene,
            objects = decodeStrings(objectsJson),
            ocrText = ocrText,
            tags = decodeStrings(tagsJson),
            fields = decodedFields,
            uncertainty = uncertainty,
            needsConfirmation = needsConfirmation,
            modelName = modelName,
            analyzedAtEpochMs = analyzedAtEpochMs,
            sourceId = sourceId,
            analysisVersion = analysisVersion
        )
    }
}
