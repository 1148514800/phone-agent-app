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
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.paos.gallery.ai.ParsedGalleryVisionOutput
import com.paos.gallery.model.AnalysisRecordStatus
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoLoadResult
import com.paos.gallery.model.SemanticIndexRecordStatus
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
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
    val selectedPhotoVersion: String? = null,
    val targetOpaquePhotoId: String? = null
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

/**
 * Local semantic embedding vector persisted in Room (v2).
 * Private local data — NEVER uploaded without explicit user authorization.
 */
@Entity(tableName = "photo_embeddings")
data class PhotoEmbeddingEntity(
    @PrimaryKey val stableRef: String,
    val versionFingerprint: String,
    val modelId: String,
    val modelVersion: String,
    val dimensions: Int,
    val embeddingBlob: ByteArray,
    val status: String,
    val updatedAtEpochMs: Long,
    val photoDateTakenMs: Long,
    val photoWidth: Int,
    val photoHeight: Int
)

/**
 * Persisted System Photo Picker URI grants restored cleanly across process restarts (v2).
 */
@Entity(tableName = "persisted_picker_uris")
data class PersistedPickerUriEntity(
    @PrimaryKey val uri: String,
    val addedAtEpochMs: Long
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

    @Query("SELECT * FROM gallery_tasks WHERE selectedPhotoRef = :stableRef AND phase = 'COMPLETED'")
    suspend fun listCompletedTasksForPhoto(stableRef: String): List<GalleryVisionTaskEntity>

    @Query("UPDATE gallery_tasks SET phase = 'EXPIRED', intent = '', resultJson = NULL, attempt = NULL, selectedPhotoRef = NULL, selectedPhotoVersion = NULL WHERE expires <= :now AND phase IN ('PENDING_HANDOFF','WAITING_SELECTION','ANALYZING','COMPLETED')")
    suspend fun expireTasks(now: Long): Int

    @Insert
    suspend fun insertReceipt(receipt: GalleryReceiptEntity)

    @Query("SELECT * FROM gallery_receipts WHERE owner = :owner AND tool = :tool AND `key` = :key")
    suspend fun getReceipt(owner: String, tool: String, key: String): GalleryReceiptEntity?

    // Local Semantic Embeddings (v2)
    @Query("SELECT * FROM photo_embeddings ORDER BY updatedAtEpochMs DESC")
    fun observeAllEmbeddings(): Flow<List<PhotoEmbeddingEntity>>

    @Query("SELECT * FROM photo_embeddings WHERE modelId = :modelId AND modelVersion = :modelVersion AND status = 'INDEXED'")
    suspend fun listValidEmbeddingsForModel(modelId: String, modelVersion: String): List<PhotoEmbeddingEntity>

    @Query("SELECT * FROM photo_embeddings")
    suspend fun listAllEmbeddings(): List<PhotoEmbeddingEntity>

    @Query("SELECT * FROM photo_embeddings WHERE stableRef = :stableRef")
    suspend fun getEmbedding(stableRef: String): PhotoEmbeddingEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEmbedding(entity: PhotoEmbeddingEntity)

    @Query("DELETE FROM photo_embeddings WHERE stableRef = :stableRef")
    suspend fun deleteEmbedding(stableRef: String): Int

    @Query("DELETE FROM photo_embeddings WHERE modelId != :modelId OR modelVersion != :modelVersion")
    suspend fun deleteEmbeddingsNotMatchingModel(modelId: String, modelVersion: String): Int

    @Query("DELETE FROM photo_embeddings")
    suspend fun deleteAllEmbeddings(): Int

    @Query("SELECT COUNT(*) FROM photo_embeddings WHERE modelId = :modelId AND modelVersion = :modelVersion AND status = 'INDEXED'")
    suspend fun countValidEmbeddingsForModel(modelId: String, modelVersion: String): Int

    // Persisted System Photo Picker URIs (v2)
    @Query("SELECT * FROM persisted_picker_uris ORDER BY addedAtEpochMs DESC")
    suspend fun listPersistedPickerUris(): List<PersistedPickerUriEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPersistedPickerUri(entity: PersistedPickerUriEntity)

    @Query("DELETE FROM persisted_picker_uris WHERE uri = :uri")
    suspend fun deletePersistedPickerUri(uri: String): Int

    @Query("DELETE FROM persisted_picker_uris")
    suspend fun deleteAllPersistedPickerUris(): Int
}

@Database(
    entities = [
        PhotoAnalysisEntity::class,
        GalleryVisionTaskEntity::class,
        GalleryReceiptEntity::class,
        PhotoEmbeddingEntity::class,
        PersistedPickerUriEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class GalleryDatabase : RoomDatabase() {
    abstract fun galleryDao(): GalleryDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE gallery_tasks ADD COLUMN targetOpaquePhotoId TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `photo_embeddings` (
                        `stableRef` TEXT NOT NULL,
                        `versionFingerprint` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `modelVersion` TEXT NOT NULL,
                        `dimensions` INTEGER NOT NULL,
                        `embeddingBlob` BLOB NOT NULL,
                        `status` TEXT NOT NULL,
                        `updatedAtEpochMs` INTEGER NOT NULL,
                        `photoDateTakenMs` INTEGER NOT NULL,
                        `photoWidth` INTEGER NOT NULL,
                        `photoHeight` INTEGER NOT NULL,
                        PRIMARY KEY(`stableRef`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `persisted_picker_uris` (
                        `uri` TEXT NOT NULL,
                        `addedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`uri`)
                    )
                    """.trimIndent()
                )
            }
        }

        fun build(context: Context, dbName: String = "gallery-data.db"): GalleryDatabase =
            Room.databaseBuilder(context.applicationContext, GalleryDatabase::class.java, dbName)
                .addMigrations(MIGRATION_1_2)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        // A fresh process cannot inherit an in-flight cloud upload.
                        db.execSQL("UPDATE gallery_tasks SET phase = 'WAITING_SELECTION', attempt = NULL WHERE phase = 'ANALYZING'")
                    }
                })
                .build()
    }
}

object EmbeddingCodec {
    fun encodeFloatArray(vector: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in vector) buf.putFloat(v)
        return buf.array()
    }

    fun decodeFloatArray(bytes: ByteArray, expectedDim: Int): FloatArray {
        if (bytes.size != expectedDim * 4) return FloatArray(0)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(expectedDim) { buf.getFloat() }
    }
}

/**
 * Unified local analysis, semantic vector, picker-URI, and atomic AAP-task reconciliation repository.
 *
 * Security & 0.1-audit-fix invariants:
 * - Analysis persistence, AAP task commit, and clearing run atomically inside `db.withTransaction`.
 * - Reconciliation ONLY prunes records on [PhotoLoadResult.Complete] — NEVER on [PhotoLoadResult.QueryFailed]
 *   or [PhotoLoadResult.Partial], preventing accidental history erasure on transient MediaStore errors!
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

    fun observeAllEmbeddings(): Flow<List<PhotoEmbeddingEntity>> = dao.observeAllEmbeddings()

    suspend fun listValidAnalyses(): List<PhotoAnalysisRecord> =
        dao.listAllAnalyses()
            .filter { it.status == AnalysisRecordStatus.ANALYZED.name }
            .map { it.toDomain() }

    suspend fun getValidAnalysisFor(photo: PhotoItem): PhotoAnalysisRecord? {
        val entity = dao.getAnalysis(photo.stableRef) ?: return null
        if (entity.status != AnalysisRecordStatus.ANALYZED.name) return null
        if (entity.versionFingerprint != photo.versionFingerprint) {
            deleteAnalysisAndInvalidateTasks(photo.stableRef)
            return null
        }
        return entity.toDomain()
    }

    suspend fun saveAnalysis(
        photo: PhotoItem,
        goal: GalleryVisionGoal,
        parsed: ParsedGalleryVisionOutput,
        modelName: String
    ): PhotoAnalysisRecord = saveAnalysisAndCommitTask(
        photo = photo,
        goal = goal,
        parsed = parsed,
        modelName = modelName,
        taskId = null,
        attemptToken = null,
        canCommitTask = { false }
    ).first

    /**
     * Atomically saves the version-bound local analysis record AND (when linked to an active AAP task
     * whose attempt/grant/expiry are still valid) commits the privacy-safe AAP result in ONE SQLite transaction.
     */
    suspend fun saveAnalysisAndCommitTask(
        photo: PhotoItem,
        goal: GalleryVisionGoal,
        parsed: ParsedGalleryVisionOutput,
        modelName: String,
        taskId: String?,
        attemptToken: String?,
        canCommitTask: (GalleryVisionTaskEntity) -> Boolean
    ): Pair<PhotoAnalysisRecord, Boolean> = db.withTransaction {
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

        var taskCommitted = false
        if (!taskId.isNullOrBlank() && !attemptToken.isNullOrBlank()) {
            val task = dao.getTask(taskId)
            if (task != null && task.phase == GalleryTaskPhase.ANALYZING && task.attempt == attemptToken) {
                val now = clock()
                if (now < task.expires && canCommitTask(task)) {
                    val nextTaskVersion = task.visionVersion + 1
                    val aapJson = parsed.toAapVisionResultJson(version = nextTaskVersion)
                    dao.updateTask(
                        task.copy(
                            phase = GalleryTaskPhase.COMPLETED,
                            resultJson = aapJson.toString(),
                            attempt = null,
                            visionVersion = nextTaskVersion,
                            selectedPhotoRef = photo.stableRef,
                            selectedPhotoVersion = photo.versionFingerprint
                        )
                    )
                    taskCommitted = true
                } else {
                    dao.updateTask(
                        task.copy(
                            phase = GalleryTaskPhase.WAITING_SELECTION,
                            resultJson = null,
                            attempt = null
                        )
                    )
                }
            }
        }
        entity.toDomain() to taskCommitted
    }

    /**
     * Reconciles stored local analyses, semantic embeddings, and completed AAP tasks STRICTLY when
     * given an authoritative [PhotoLoadResult.Complete] snapshot.
     *
     * CRITICAL 0.1 FIX: On [PhotoLoadResult.QueryFailed] or [PhotoLoadResult.Partial], performs ZERO
     * deletions so transient MediaStore failures or paginated loads NEVER wipe historical user records!
     */
    suspend fun reconcileWithSnapshot(snapshot: PhotoLoadResult): Int {
        if (snapshot !is PhotoLoadResult.Complete) return 0
        return reconcileWithAccessiblePhotos(snapshot.photos)
    }

    /**
     * Reconciles against a COMPLETE authoritative list of currently accessible photos.
     * Invalidates analyses, semantic vectors, and completed AAP tasks for deleted, modified, or revoked photos.
     */
    suspend fun reconcileWithAccessiblePhotos(accessiblePhotos: List<PhotoItem>): Int = db.withTransaction {
        val liveVersions = accessiblePhotos.associate { it.stableRef to it.versionFingerprint }
        var removed = 0
        if (liveVersions.isEmpty()) {
            removed += dao.deleteAllAnalyses()
            dao.deleteAllEmbeddings()
        } else {
            val allStored = dao.listAllAnalyses()
            for (row in allStored) {
                val liveVer = liveVersions[row.stableRef]
                if (liveVer == null || liveVer != row.versionFingerprint) {
                    removed += dao.deleteAnalysis(row.stableRef)
                }
            }
            val allEmbeddings = dao.listAllEmbeddings()
            for (emb in allEmbeddings) {
                val liveVer = liveVersions[emb.stableRef]
                if (liveVer == null || liveVer != emb.versionFingerprint) {
                    dao.deleteEmbedding(emb.stableRef)
                }
            }
        }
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

    suspend fun deleteAnalysis(stableRef: String): Int = deleteAnalysisAndInvalidateTasks(stableRef)

    /** Atomically removes local analysis record AND wipes any completed AAP task backed by that photo. */
    suspend fun deleteAnalysisAndInvalidateTasks(stableRef: String): Int = db.withTransaction {
        val deleted = dao.deleteAnalysis(stableRef)
        val linkedTasks = dao.listCompletedTasksForPhoto(stableRef)
        for (task in linkedTasks) {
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
        deleted
    }

    suspend fun clearAllAnalyses(): Int = clearAllAnalysesAndInvalidateTasks()

    /** Atomically clears all local analysis records AND wipes all photo-backed completed AAP tasks. */
    suspend fun clearAllAnalysesAndInvalidateTasks(): Int = db.withTransaction {
        val count = dao.deleteAllAnalyses()
        val completedTasks = dao.listCompletedTasksWithPhoto()
        for (task in completedTasks) {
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
        count
    }

    // =========================================================================
    // Semantic Embedding Vector Persistence (Gallery 0.2)
    // =========================================================================

    suspend fun upsertEmbedding(
        photo: PhotoItem,
        modelId: String,
        modelVersion: String,
        vector: FloatArray
    ) {
        dao.upsertEmbedding(
            PhotoEmbeddingEntity(
                stableRef = photo.stableRef,
                versionFingerprint = photo.versionFingerprint,
                modelId = modelId,
                modelVersion = modelVersion,
                dimensions = vector.size,
                embeddingBlob = EmbeddingCodec.encodeFloatArray(vector),
                status = SemanticIndexRecordStatus.INDEXED.name,
                updatedAtEpochMs = clock(),
                photoDateTakenMs = photo.dateTakenEpochMs,
                photoWidth = photo.width,
                photoHeight = photo.height
            )
        )
    }

    suspend fun markEmbeddingFailed(photo: PhotoItem, modelId: String, modelVersion: String) {
        dao.upsertEmbedding(
            PhotoEmbeddingEntity(
                stableRef = photo.stableRef,
                versionFingerprint = photo.versionFingerprint,
                modelId = modelId,
                modelVersion = modelVersion,
                dimensions = 0,
                embeddingBlob = ByteArray(0),
                status = SemanticIndexRecordStatus.FAILED.name,
                updatedAtEpochMs = clock(),
                photoDateTakenMs = photo.dateTakenEpochMs,
                photoWidth = photo.width,
                photoHeight = photo.height
            )
        )
    }

    suspend fun listValidEmbeddings(modelId: String, modelVersion: String): List<PhotoEmbeddingRecord> =
        dao.listValidEmbeddingsForModel(modelId, modelVersion).mapNotNull { entity ->
            val vec = EmbeddingCodec.decodeFloatArray(entity.embeddingBlob, entity.dimensions)
            if (vec.isEmpty()) return@mapNotNull null
            PhotoEmbeddingRecord(
                stableRef = entity.stableRef,
                versionFingerprint = entity.versionFingerprint,
                modelId = entity.modelId,
                modelVersion = entity.modelVersion,
                dimensions = entity.dimensions,
                vector = vec,
                status = SemanticIndexRecordStatus.INDEXED,
                updatedAtEpochMs = entity.updatedAtEpochMs,
                photoDateTakenMs = entity.photoDateTakenMs,
                photoWidth = entity.photoWidth,
                photoHeight = entity.photoHeight
            )
        }

    suspend fun invalidateEmbeddingsForModelChange(activeModelId: String, activeModelVersion: String): Int =
        dao.deleteEmbeddingsNotMatchingModel(activeModelId, activeModelVersion)

    suspend fun clearAllEmbeddings(): Int = dao.deleteAllEmbeddings()

    suspend fun countValidEmbeddings(modelId: String, modelVersion: String): Int =
        dao.countValidEmbeddingsForModel(modelId, modelVersion)

    // =========================================================================
    // Persisted System Photo Picker URI Grants (0.1 Audit Fix)
    // =========================================================================

    suspend fun listPersistedPickerUris(): List<String> =
        dao.listPersistedPickerUris().map { it.uri }

    suspend fun savePersistedPickerUris(uris: List<String>) {
        val now = clock()
        for (uri in uris) {
            if (uri.isNotBlank()) {
                dao.insertPersistedPickerUri(PersistedPickerUriEntity(uri = uri, addedAtEpochMs = now))
            }
        }
    }

    suspend fun removePersistedPickerUris(uris: Collection<String>) {
        for (uri in uris) {
            dao.deletePersistedPickerUri(uri)
        }
    }

    /**
     * Exact/token text filter over analyzed records (preserved for backward compatibility & fallback mode).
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
