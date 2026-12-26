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
import com.paos.gallery.ai.MultiPhotoItemOutcome
import com.paos.gallery.ai.MultiPhotoVisionEngine
import com.paos.gallery.ai.ParsedGalleryVisionOutput
import com.paos.gallery.ai.PersistedMultiPhotoItemSnapshot
import com.paos.gallery.model.AlbumChangeLogRecord
import com.paos.gallery.model.AnalysisRecordStatus
import com.paos.gallery.model.CategoryAssignmentSource
import com.paos.gallery.model.GalleryVisionGoal
import com.paos.gallery.model.MultiPhotoItemStatus
import com.paos.gallery.model.PhotoAnalysisRecord
import com.paos.gallery.model.PhotoCategoryAssignment
import com.paos.gallery.model.PhotoClusterGroup
import com.paos.gallery.model.PhotoClusterMember
import com.paos.gallery.model.PhotoClusterTier
import com.paos.gallery.model.PhotoEmbeddingRecord
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.PhotoLoadResult
import com.paos.gallery.model.PhotoVisualFeatureRecord
import com.paos.gallery.model.SemanticIndexRecordStatus
import com.paos.gallery.model.StructuredFieldEntry
import com.paos.gallery.model.VirtualAlbum
import com.paos.gallery.model.VirtualAlbumTheme
import com.paos.gallery.organize.SmartCategoryEngine
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
    val targetOpaquePhotoId: String? = null,
    // Gallery 0.4 multi-photo & selective cross-APP write authorization metadata
    val candidateOpaquePhotoIdsJson: String? = null,
    val maxPhotos: Int = 1,
    val allowCrossAppWrites: Boolean = false,
    val selectedPhotoRefsJson: String? = null
) {
    fun receipt(): JsonObject = buildJsonObject {
        put("taskId", id)
        put("status", phase.name)
        put("expiresAtMs", expires)
    }

    fun candidateOpaquePhotoIds(): List<String> {
        val list = runCatching {
            candidateOpaquePhotoIdsJson?.let { raw ->
                Json.parseToJsonElement(raw).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                    .filter { it.isNotEmpty() }
            }.orEmpty()
        }.getOrDefault(emptyList())
        return if (list.isNotEmpty()) list else listOfNotNull(targetOpaquePhotoId?.takeIf { it.isNotBlank() })
    }

    fun selectedPhotoVersionPairs(): List<Pair<String, String>> {
        val multi = runCatching {
            selectedPhotoRefsJson?.let { raw ->
                Json.parseToJsonElement(raw).jsonArray.mapNotNull { elem ->
                    val obj = elem.jsonObject
                    val ref = obj["ref"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val ver = obj["ver"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    ref to ver
                }
            }.orEmpty()
        }.getOrDefault(emptyList())
        if (multi.isNotEmpty()) return multi
        val singleRef = selectedPhotoRef?.takeIf { it.isNotBlank() } ?: return emptyList()
        val singleVer = selectedPhotoVersion?.takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(singleRef to singleVer)
    }
}

/**
 * Persisted per-photo extraction item for multi-photo vision sessions (Room v4).
 * Enables safe retry without re-uploading already-completed valid photos and targeted single-photo re-analysis.
 */
@Entity(tableName = "multi_photo_task_items", primaryKeys = ["sessionId", "stableRef"])
data class MultiPhotoTaskItemEntity(
    val sessionId: String,
    val pageOrder: Int,
    val stableRef: String,
    val opaquePhotoId: String,
    val versionFingerprint: String,
    val status: String,
    val perPhotoSourceId: String?,
    val perPhotoVersion: Int,
    val resultJson: String?,
    val errorMessage: String?,
    val updatedAtEpochMs: Long,
    // Gallery 0.5 / 0.5.1 Section 2.2: Strict provenance & cache reuse binding (including questionHash)
    val extractionScope: String = MultiPhotoVisionEngine.SCOPE_INDEPENDENT_SINGLE,
    val goal: String = "",
    val modelFingerprint: String = "",
    val questionHash: String = ""
)

/**
 * Persistent custom virtual album header (Room v5).
 * Manages ONLY local photo references — NEVER copies, moves, edits, or deletes original files!
 */
@Entity(tableName = "virtual_albums")
data class VirtualAlbumEntity(
    @PrimaryKey val albumId: String,
    val name: String,
    val description: String,
    val themeTag: String,
    val coverPhotoRef: String?,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val revision: Int
)

/**
 * Many-to-many virtual album membership row (one photo can belong to multiple virtual albums) (Room v5).
 */
@Entity(tableName = "virtual_album_photos", primaryKeys = ["albumId", "stableRef"])
data class VirtualAlbumPhotoEntity(
    val albumId: String,
    val stableRef: String,
    val addedAtEpochMs: Long,
    val sortOrder: Int,
    val versionAtAdd: String,
    val isManualOverride: Boolean
)

/**
 * Privacy-safe virtual album change audit log with deterministic 1-tap undo payload (Room v5).
 */
@Entity(tableName = "album_change_logs")
data class AlbumChangeLogEntity(
    @PrimaryKey val changeId: String,
    val albumId: String,
    val albumNameSnapshot: String,
    val actionType: String,
    val summary: String,
    val undoPayloadJson: String?,
    val undone: Boolean,
    val createdAtEpochMs: Long
)

@Entity(tableName = "gallery_receipts", primaryKeys = ["owner", "tool", "key"])
data class GalleryReceiptEntity(
    val owner: String,
    val tool: String,
    val key: String,
    val hash: String,
    val output: String
)

data class EmbeddingVersion(val stableRef: String, val versionFingerprint: String)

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

/**
 * Local perceptual hashes, optional exact content SHA-256, and lightweight quality metrics (v3).
 */
@Entity(tableName = "photo_visual_features")
data class PhotoVisualFeatureEntity(
    @PrimaryKey val stableRef: String,
    val versionFingerprint: String,
    val dhash64: Long,
    val ahash64: Long,
    val contentSha256: String?,
    val sharpnessScore: Float,
    val exposureScore: Float,
    val overexposedRatio: Float,
    val underexposedRatio: Float,
    val resolutionScore: Float,
    val qualityScore: Float,
    val qualityReasonCode: String,
    val updatedAtEpochMs: Long
)

/**
 * Local virtual multi-label category assignment preserving user overrides (v3).
 */
@Entity(tableName = "photo_categories", primaryKeys = ["stableRef", "categoryId"])
data class PhotoCategoryEntity(
    val stableRef: String,
    val categoryId: String,
    val versionFingerprint: String,
    val modelId: String,
    val modelVersion: String,
    val confidence: Float,
    val source: String,
    val updatedAtEpochMs: Long
)

internal enum class CategoryCleanup { KEEP, AUTO_ONLY, ALL }

/**
 * Decide each photo once, preserving first-seen order. One stale automatic label invalidates
 * all automatic labels for that photo, never the user's overrides. An absent photo loses all.
 */
internal fun categoryCleanupPlan(
    rows: List<PhotoCategoryEntity>,
    liveVersions: Map<String, String>
): Map<String, CategoryCleanup> {
    val plan = linkedMapOf<String, CategoryCleanup>()
    for (row in rows) {
        val ref = row.stableRef
        val version = liveVersions[ref]
        when {
            version == null -> plan[ref] = CategoryCleanup.ALL
            row.source == CategoryAssignmentSource.AUTO.name && row.versionFingerprint != version ->
                plan[ref] = CategoryCleanup.AUTO_ONLY
            else -> plan.putIfAbsent(ref, CategoryCleanup.KEEP)
        }
    }
    return plan
}

/**
 * Persisted similarity / duplicate cluster header (v3).
 */
@Entity(tableName = "photo_cluster_groups")
data class PhotoClusterGroupEntity(
    @PrimaryKey val groupId: String,
    val tier: String,
    val reasonCode: String,
    val recommendedBestRef: String,
    val userSelectedBestRef: String?,
    val reclaimableBytes: Long,
    val modelId: String,
    val modelVersion: String,
    val updatedAtEpochMs: Long
)

/**
 * Persisted cluster member row (v3).
 */
@Entity(tableName = "photo_cluster_members", primaryKeys = ["groupId", "stableRef"])
data class PhotoClusterMemberEntity(
    val groupId: String,
    val stableRef: String,
    val versionFingerprint: String,
    val similarityToBest: Float,
    val dhashHammingToBest: Int,
    val qualityScore: Float,
    val qualityReasonCode: String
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

    @Query("SELECT * FROM gallery_tasks WHERE (selectedPhotoRef IS NOT NULL OR selectedPhotoRefsJson IS NOT NULL) AND phase = 'COMPLETED'")
    suspend fun listCompletedTasksWithPhoto(): List<GalleryVisionTaskEntity>

    @Query("SELECT * FROM gallery_tasks WHERE selectedPhotoRef = :stableRef AND phase = 'COMPLETED'")
    suspend fun listCompletedTasksForPhoto(stableRef: String): List<GalleryVisionTaskEntity>

    @Query("UPDATE gallery_tasks SET phase = 'EXPIRED', intent = '', resultJson = NULL, attempt = NULL, selectedPhotoRef = NULL, selectedPhotoVersion = NULL, selectedPhotoRefsJson = NULL WHERE expires <= :now AND phase IN ('PENDING_HANDOFF','WAITING_SELECTION','ANALYZING','COMPLETED')")
    suspend fun expireTasks(now: Long): Int

    // Multi-Photo Task Items (v4)
    @Query("SELECT * FROM multi_photo_task_items WHERE sessionId = :sessionId ORDER BY pageOrder ASC")
    suspend fun listMultiPhotoItems(sessionId: String): List<MultiPhotoTaskItemEntity>

    @Query("SELECT * FROM multi_photo_task_items")
    suspend fun listAllMultiPhotoItems(): List<MultiPhotoTaskItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMultiPhotoItem(entity: MultiPhotoTaskItemEntity)

    @Query("DELETE FROM multi_photo_task_items WHERE sessionId = :sessionId")
    suspend fun deleteMultiPhotoItemsForSession(sessionId: String): Int

    @Query("DELETE FROM multi_photo_task_items WHERE stableRef = :stableRef")
    suspend fun deleteMultiPhotoItemsForPhoto(stableRef: String): Int

    @Query("DELETE FROM multi_photo_task_items")
    suspend fun deleteAllMultiPhotoItems(): Int

    @Insert
    suspend fun insertReceipt(receipt: GalleryReceiptEntity)

    @Query("SELECT * FROM gallery_receipts WHERE owner = :owner AND tool = :tool AND `key` = :key")
    suspend fun getReceipt(owner: String, tool: String, key: String): GalleryReceiptEntity?

    // Local Semantic Embeddings (v2)
    @Query("SELECT * FROM photo_embeddings WHERE modelId = :modelId AND modelVersion = :modelVersion AND status = 'INDEXED'")
    suspend fun listValidEmbeddingsForModel(modelId: String, modelVersion: String): List<PhotoEmbeddingEntity>

    // Match EmbeddingCodec.decodeFloatArray's nonempty-vector check without reading the BLOB.
    @Query("""
        SELECT stableRef, versionFingerprint FROM photo_embeddings
        WHERE modelId = :modelId AND modelVersion = :modelVersion AND status = 'INDEXED'
          AND dimensions > 0 AND length(embeddingBlob) = 4 * dimensions
    """)
    suspend fun listValidEmbeddingVersions(modelId: String, modelVersion: String): List<EmbeddingVersion>

    @Query("SELECT stableRef, versionFingerprint FROM photo_embeddings")
    suspend fun listAllEmbeddingVersions(): List<EmbeddingVersion>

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

    // Visual Features (dHash / aHash / Quality / lazy content SHA-256) (v3)
    @Query("SELECT * FROM photo_visual_features")
    suspend fun listAllVisualFeatures(): List<PhotoVisualFeatureEntity>

    @Query("SELECT * FROM photo_visual_features WHERE stableRef = :stableRef")
    suspend fun getVisualFeature(stableRef: String): PhotoVisualFeatureEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVisualFeature(entity: PhotoVisualFeatureEntity)

    @Query("DELETE FROM photo_visual_features WHERE stableRef = :stableRef")
    suspend fun deleteVisualFeature(stableRef: String): Int

    @Query("DELETE FROM photo_visual_features")
    suspend fun deleteAllVisualFeatures(): Int

    // Smart Categories (v3)
    @Query("SELECT * FROM photo_categories")
    fun observeAllCategories(): Flow<List<PhotoCategoryEntity>>

    @Query("SELECT * FROM photo_categories")
    suspend fun listAllCategories(): List<PhotoCategoryEntity>

    @Query("SELECT * FROM photo_categories WHERE stableRef = :stableRef")
    suspend fun listCategoriesForPhoto(stableRef: String): List<PhotoCategoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCategory(entity: PhotoCategoryEntity)

    @Query("DELETE FROM photo_categories WHERE stableRef = :stableRef AND source = 'AUTO'")
    suspend fun deleteAutoCategoriesForPhoto(stableRef: String): Int

    @Query("DELETE FROM photo_categories WHERE stableRef = :stableRef")
    suspend fun deleteAllCategoriesForPhoto(stableRef: String): Int

    @Query("DELETE FROM photo_categories WHERE source = 'AUTO' AND (modelId != :modelId OR modelVersion != :modelVersion)")
    suspend fun deleteAutoCategoriesNotMatchingModel(modelId: String, modelVersion: String): Int

    @Query("DELETE FROM photo_categories WHERE source = 'AUTO'")
    suspend fun deleteAllAutoCategories(): Int

    @Query("DELETE FROM photo_categories")
    suspend fun deleteAllCategories(): Int

    // Similarity & Duplicate Cluster Groups (v3)
    @Query("SELECT * FROM photo_cluster_groups ORDER BY updatedAtEpochMs DESC, groupId ASC")
    fun observeClusterGroups(): Flow<List<PhotoClusterGroupEntity>>

    @Query("SELECT * FROM photo_cluster_groups ORDER BY updatedAtEpochMs DESC, groupId ASC")
    suspend fun listClusterGroups(): List<PhotoClusterGroupEntity>

    @Query("SELECT * FROM photo_cluster_members")
    fun observeClusterMembers(): Flow<List<PhotoClusterMemberEntity>>

    @Query("SELECT * FROM photo_cluster_members")
    suspend fun listClusterMembers(): List<PhotoClusterMemberEntity>

    @Query("SELECT * FROM photo_cluster_members WHERE groupId = :groupId")
    suspend fun listClusterMembersForGroup(groupId: String): List<PhotoClusterMemberEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertClusterGroup(entity: PhotoClusterGroupEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertClusterMembers(entities: List<PhotoClusterMemberEntity>)

    @Query("UPDATE photo_cluster_groups SET userSelectedBestRef = :bestRef WHERE groupId = :groupId")
    suspend fun updateUserSelectedBestForGroup(groupId: String, bestRef: String?): Int

    @Query("DELETE FROM photo_cluster_members")
    suspend fun deleteAllClusterMembers(): Int

    @Query("DELETE FROM photo_cluster_groups")
    suspend fun deleteAllClusterGroups(): Int

    // Custom Virtual Albums & Audit Log (v5)
    @Query("SELECT * FROM virtual_albums ORDER BY updatedAtEpochMs DESC, name ASC")
    fun observeVirtualAlbums(): Flow<List<VirtualAlbumEntity>>

    @Query("SELECT * FROM virtual_albums ORDER BY updatedAtEpochMs DESC, name ASC")
    suspend fun listVirtualAlbums(): List<VirtualAlbumEntity>

    @Query("SELECT * FROM virtual_albums WHERE albumId = :albumId")
    suspend fun getVirtualAlbum(albumId: String): VirtualAlbumEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVirtualAlbum(entity: VirtualAlbumEntity)

    @Query("DELETE FROM virtual_albums WHERE albumId = :albumId")
    suspend fun deleteVirtualAlbum(albumId: String): Int

    @Query("SELECT * FROM virtual_album_photos ORDER BY sortOrder ASC, addedAtEpochMs ASC")
    fun observeAllVirtualAlbumPhotos(): Flow<List<VirtualAlbumPhotoEntity>>

    @Query("SELECT * FROM virtual_album_photos ORDER BY sortOrder ASC, addedAtEpochMs ASC")
    suspend fun listAllVirtualAlbumPhotos(): List<VirtualAlbumPhotoEntity>

    @Query("SELECT * FROM virtual_album_photos WHERE albumId = :albumId ORDER BY sortOrder ASC, addedAtEpochMs ASC")
    suspend fun listVirtualAlbumPhotos(albumId: String): List<VirtualAlbumPhotoEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVirtualAlbumPhotos(entities: List<VirtualAlbumPhotoEntity>)

    @Query("DELETE FROM virtual_album_photos WHERE albumId = :albumId AND stableRef IN (:refs)")
    suspend fun deleteVirtualAlbumPhotos(albumId: String, refs: List<String>): Int

    @Query("DELETE FROM virtual_album_photos WHERE albumId = :albumId")
    suspend fun deleteAllPhotosForAlbum(albumId: String): Int

    @Query("SELECT * FROM album_change_logs ORDER BY createdAtEpochMs DESC LIMIT :limit")
    fun observeRecentAlbumChangeLogs(limit: Int = 30): Flow<List<AlbumChangeLogEntity>>

    @Query("SELECT * FROM album_change_logs ORDER BY createdAtEpochMs DESC LIMIT :limit")
    suspend fun listRecentAlbumChangeLogs(limit: Int = 30): List<AlbumChangeLogEntity>

    @Query("SELECT * FROM album_change_logs WHERE changeId = :changeId")
    suspend fun getAlbumChangeLog(changeId: String): AlbumChangeLogEntity?

    @Query("SELECT * FROM album_change_logs WHERE albumId = :albumId ORDER BY createdAtEpochMs DESC, rowid DESC")
    suspend fun listAlbumChangeLogsForAlbum(albumId: String): List<AlbumChangeLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlbumChangeLog(entity: AlbumChangeLogEntity)

    @Query("UPDATE album_change_logs SET undone = 1 WHERE changeId = :changeId")
    suspend fun markAlbumChangeUndone(changeId: String): Int
}

@Database(
    entities = [
        PhotoAnalysisEntity::class,
        GalleryVisionTaskEntity::class,
        GalleryReceiptEntity::class,
        PhotoEmbeddingEntity::class,
        PersistedPickerUriEntity::class,
        PhotoVisualFeatureEntity::class,
        PhotoCategoryEntity::class,
        PhotoClusterGroupEntity::class,
        PhotoClusterMemberEntity::class,
        MultiPhotoTaskItemEntity::class,
        VirtualAlbumEntity::class,
        VirtualAlbumPhotoEntity::class,
        AlbumChangeLogEntity::class
    ],
    version = 6,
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

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `photo_visual_features` (
                        `stableRef` TEXT NOT NULL,
                        `versionFingerprint` TEXT NOT NULL,
                        `dhash64` INTEGER NOT NULL,
                        `ahash64` INTEGER NOT NULL,
                        `contentSha256` TEXT,
                        `sharpnessScore` REAL NOT NULL,
                        `exposureScore` REAL NOT NULL,
                        `overexposedRatio` REAL NOT NULL,
                        `underexposedRatio` REAL NOT NULL,
                        `resolutionScore` REAL NOT NULL,
                        `qualityScore` REAL NOT NULL,
                        `qualityReasonCode` TEXT NOT NULL,
                        `updatedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`stableRef`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `photo_categories` (
                        `stableRef` TEXT NOT NULL,
                        `categoryId` TEXT NOT NULL,
                        `versionFingerprint` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `modelVersion` TEXT NOT NULL,
                        `confidence` REAL NOT NULL,
                        `source` TEXT NOT NULL,
                        `updatedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`stableRef`, `categoryId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `photo_cluster_groups` (
                        `groupId` TEXT NOT NULL,
                        `tier` TEXT NOT NULL,
                        `reasonCode` TEXT NOT NULL,
                        `recommendedBestRef` TEXT NOT NULL,
                        `userSelectedBestRef` TEXT,
                        `reclaimableBytes` INTEGER NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `modelVersion` TEXT NOT NULL,
                        `updatedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`groupId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `photo_cluster_members` (
                        `groupId` TEXT NOT NULL,
                        `stableRef` TEXT NOT NULL,
                        `versionFingerprint` TEXT NOT NULL,
                        `similarityToBest` REAL NOT NULL,
                        `dhashHammingToBest` INTEGER NOT NULL,
                        `qualityScore` REAL NOT NULL,
                        `qualityReasonCode` TEXT NOT NULL,
                        PRIMARY KEY(`groupId`, `stableRef`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE gallery_tasks ADD COLUMN candidateOpaquePhotoIdsJson TEXT")
                db.execSQL("ALTER TABLE gallery_tasks ADD COLUMN maxPhotos INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE gallery_tasks ADD COLUMN allowCrossAppWrites INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE gallery_tasks ADD COLUMN selectedPhotoRefsJson TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `multi_photo_task_items` (
                        `sessionId` TEXT NOT NULL,
                        `pageOrder` INTEGER NOT NULL,
                        `stableRef` TEXT NOT NULL,
                        `opaquePhotoId` TEXT NOT NULL,
                        `versionFingerprint` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `perPhotoSourceId` TEXT,
                        `perPhotoVersion` INTEGER NOT NULL,
                        `resultJson` TEXT,
                        `errorMessage` TEXT,
                        `updatedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`sessionId`, `stableRef`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Gallery 0.5.1 Section 2.2: Legacy v4 rows cannot prove independent single-photo origin (may contain merged 0.4 OCR);
                // mark them LEGACY_INVALIDATED and clear resultJson rather than labeling them INDEPENDENT_SINGLE!
                db.execSQL("ALTER TABLE multi_photo_task_items ADD COLUMN extractionScope TEXT NOT NULL DEFAULT 'LEGACY_INVALIDATED'")
                db.execSQL("ALTER TABLE multi_photo_task_items ADD COLUMN goal TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE multi_photo_task_items ADD COLUMN modelFingerprint TEXT NOT NULL DEFAULT ''")
                db.execSQL("UPDATE multi_photo_task_items SET resultJson = NULL WHERE extractionScope = 'LEGACY_INVALIDATED'")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `virtual_albums` (
                        `albumId` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `description` TEXT NOT NULL,
                        `themeTag` TEXT NOT NULL,
                        `coverPhotoRef` TEXT,
                        `createdAtEpochMs` INTEGER NOT NULL,
                        `updatedAtEpochMs` INTEGER NOT NULL,
                        `revision` INTEGER NOT NULL,
                        PRIMARY KEY(`albumId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `virtual_album_photos` (
                        `albumId` TEXT NOT NULL,
                        `stableRef` TEXT NOT NULL,
                        `addedAtEpochMs` INTEGER NOT NULL,
                        `sortOrder` INTEGER NOT NULL,
                        `versionAtAdd` TEXT NOT NULL,
                        `isManualOverride` INTEGER NOT NULL,
                        PRIMARY KEY(`albumId`, `stableRef`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `album_change_logs` (
                        `changeId` TEXT NOT NULL,
                        `albumId` TEXT NOT NULL,
                        `albumNameSnapshot` TEXT NOT NULL,
                        `actionType` TEXT NOT NULL,
                        `summary` TEXT NOT NULL,
                        `undoPayloadJson` TEXT,
                        `undone` INTEGER NOT NULL,
                        `createdAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`changeId`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE multi_photo_task_items ADD COLUMN questionHash TEXT NOT NULL DEFAULT ''")
                // Gallery 0.5.1 Section 2.2: Invalidate ALL historical multi-photo cache rows lacking full
                // independent-origin + goal + modelFingerprint + questionHash proof (including 0.4/0.5 upgrades!).
                // NEVER touches virtual_albums, virtual_album_photos, album_change_logs, or original photos!
                db.execSQL(
                    """
                    UPDATE multi_photo_task_items
                    SET extractionScope = 'LEGACY_INVALIDATED', resultJson = NULL
                    WHERE extractionScope != 'INDEPENDENT_SINGLE'
                       OR goal = ''
                       OR modelFingerprint = ''
                       OR questionHash = ''
                    """.trimIndent()
                )
            }
        }

        fun build(context: Context, dbName: String = "gallery-data.db"): GalleryDatabase =
            Room.databaseBuilder(context.applicationContext, GalleryDatabase::class.java, dbName)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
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

    // Monotonic clear/invalidation epochs (0.2 Audit Fix #7):
    // Late commits captured before a clear/delete/model-switch are rejected atomically inside transactions!
    private val analysisEpoch = AtomicLong(1L)
    private val indexEpoch = AtomicLong(1L)
    private val clusterEpoch = AtomicLong(1L)

    fun currentAnalysisEpoch(): Long = analysisEpoch.get()
    fun currentIndexEpoch(): Long = indexEpoch.get()
    fun currentClusterEpoch(): Long = clusterEpoch.get()

    /**
     * 0.3 Audit Fix #5: Immediately invalidate any in-flight indexing, on-demand encoding, or organize writes
     * when the user disables local semantic indexing permission or resets state.
     */
    fun bumpIndexAndClusterEpochs() {
        indexEpoch.incrementAndGet()
        clusterEpoch.incrementAndGet()
    }

    fun observeValidAnalyses(): Flow<Map<String, PhotoAnalysisRecord>> =
        dao.observeAllAnalyses().map { list ->
            list.filter { it.status == AnalysisRecordStatus.ANALYZED.name }
                .associate { it.stableRef to it.toDomain() }
        }

    // Invalidate even on replacements that leave the row count unchanged.
    fun observeEmbeddingChanges() = db.invalidationTracker.createFlow("photo_embeddings")

    suspend fun listValidEmbeddingVersions(modelId: String, modelVersion: String): List<EmbeddingVersion> =
        dao.listValidEmbeddingVersions(modelId, modelVersion)

    fun observeAllCategories(): Flow<List<PhotoCategoryEntity>> = dao.observeAllCategories()
    fun observeClusterGroups(): Flow<List<PhotoClusterGroupEntity>> = dao.observeClusterGroups()
    fun observeClusterMembers(): Flow<List<PhotoClusterMemberEntity>> = dao.observeClusterMembers()
    fun observeVirtualAlbums(): Flow<List<VirtualAlbumEntity>> = dao.observeVirtualAlbums()
    fun observeAllVirtualAlbumPhotos(): Flow<List<VirtualAlbumPhotoEntity>> = dao.observeAllVirtualAlbumPhotos()
    fun observeRecentAlbumChangeLogs(): Flow<List<AlbumChangeLogEntity>> = dao.observeRecentAlbumChangeLogs()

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
    ): PhotoAnalysisRecord = requireNotNull(
        saveAnalysisAndCommitTask(
            photo = photo,
            goal = goal,
            parsed = parsed,
            modelName = modelName,
            taskId = null,
            attemptToken = null,
            canCommitTask = { false }
        ).first
    )

    /**
     * Atomically saves the version-bound local analysis record AND (when linked to an active AAP task
     * whose attempt/grant/expiry are still valid) commits the privacy-safe AAP result in ONE SQLite transaction.
     *
     * 0.2 Audit Fix #7: Re-verifies [expectedAnalysisEpoch] and [canCommitAnalysis] INSIDE `db.withTransaction`
     * so late responses after a clear, cancellation, permission revocation, or photo change NEVER re-write!
     */
    suspend fun saveAnalysisAndCommitTask(
        photo: PhotoItem,
        goal: GalleryVisionGoal,
        parsed: ParsedGalleryVisionOutput,
        modelName: String,
        taskId: String?,
        attemptToken: String?,
        canCommitTask: (GalleryVisionTaskEntity) -> Boolean,
        expectedAnalysisEpoch: Long? = null,
        canCommitAnalysis: () -> Boolean = { true },
        userConfirmedCrossAppWrites: Boolean = false
    ): Pair<PhotoAnalysisRecord?, Boolean> = db.withTransaction {
        if ((expectedAnalysisEpoch != null && analysisEpoch.get() != expectedAnalysisEpoch) || !canCommitAnalysis()) {
            if (!taskId.isNullOrBlank() && !attemptToken.isNullOrBlank()) {
                val task = dao.getTask(taskId)
                if (task != null && task.phase == GalleryTaskPhase.ANALYZING && task.attempt == attemptToken) {
                    dao.updateTask(
                        task.copy(
                            phase = GalleryTaskPhase.WAITING_SELECTION,
                            resultJson = null,
                            attempt = null
                        )
                    )
                }
            }
            return@withTransaction null to false
        }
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
                    val grantWrites = task.allowCrossAppWrites && userConfirmedCrossAppWrites
                    val aapJson = parsed.toAapVisionResultJson(
                        version = nextTaskVersion,
                        allowCrossAppWrites = grantWrites
                    )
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
            dao.deleteAllVisualFeatures()
            dao.deleteAllCategories()
            dao.deleteAllClusterMembers()
            dao.deleteAllClusterGroups()
            dao.deleteAllMultiPhotoItems()
        } else {
            val allStored = dao.listAllAnalyses()
            for (row in allStored) {
                val liveVer = liveVersions[row.stableRef]
                if (liveVer == null || liveVer != row.versionFingerprint) {
                    removed += dao.deleteAnalysis(row.stableRef)
                }
            }
            val allMultiItems = dao.listAllMultiPhotoItems()
            for (mi in allMultiItems) {
                val liveVer = liveVersions[mi.stableRef]
                if (liveVer == null || liveVer != mi.versionFingerprint) {
                    dao.deleteMultiPhotoItemsForPhoto(mi.stableRef)
                }
            }
            val allEmbeddings = dao.listAllEmbeddingVersions()
            for (emb in allEmbeddings) {
                val liveVer = liveVersions[emb.stableRef]
                if (liveVer == null || liveVer != emb.versionFingerprint) {
                    dao.deleteEmbedding(emb.stableRef)
                }
            }
            val allVisual = dao.listAllVisualFeatures()
            for (vf in allVisual) {
                val liveVer = liveVersions[vf.stableRef]
                if (liveVer == null || liveVer != vf.versionFingerprint) {
                    dao.deleteVisualFeature(vf.stableRef)
                }
            }
            for ((ref, action) in categoryCleanupPlan(dao.listAllCategories(), liveVersions)) {
                when (action) {
                    CategoryCleanup.KEEP -> Unit
                    CategoryCleanup.AUTO_ONLY -> dao.deleteAutoCategoriesForPhoto(ref)
                    CategoryCleanup.ALL -> dao.deleteAllCategoriesForPhoto(ref)
                }
            }
            val allMembers = dao.listClusterMembers()
            val hasStaleClusterMember = allMembers.any { m ->
                val liveVer = liveVersions[m.stableRef]
                liveVer == null || liveVer != m.versionFingerprint
            }
            if (hasStaleClusterMember) {
                dao.deleteAllClusterMembers()
                dao.deleteAllClusterGroups()
            }
        }
        val completedTasks = dao.listCompletedTasksWithPhoto()
        for (task in completedTasks) {
            val pairs = task.selectedPhotoVersionPairs()
            if (pairs.isEmpty()) continue
            val anyInvalid = pairs.any { (ref, ver) ->
                val liveVer = liveVersions[ref]
                liveVer == null || liveVer != ver
            }
            if (anyInvalid) {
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
        removed
    }

    suspend fun deleteAnalysis(stableRef: String): Int = deleteAnalysisAndInvalidateTasks(stableRef)

    /** Atomically removes local analysis record AND wipes any completed AAP task backed by that photo. */
    suspend fun deleteAnalysisAndInvalidateTasks(stableRef: String): Int = db.withTransaction {
        analysisEpoch.incrementAndGet()
        val deleted = dao.deleteAnalysis(stableRef)
        dao.deleteMultiPhotoItemsForPhoto(stableRef)
        val completedTasks = dao.listCompletedTasksWithPhoto()
        for (task in completedTasks) {
            if (task.selectedPhotoVersionPairs().any { it.first == stableRef }) {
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
        deleted
    }

    suspend fun clearAllAnalyses(): Int = clearAllAnalysesAndInvalidateTasks()

    /** Atomically clears all local analysis records AND wipes all photo-backed completed AAP tasks. */
    suspend fun clearAllAnalysesAndInvalidateTasks(): Int = db.withTransaction {
        analysisEpoch.incrementAndGet()
        val count = dao.deleteAllAnalyses()
        dao.deleteAllMultiPhotoItems()
        val completedTasks = dao.listCompletedTasksWithPhoto()
        for (task in completedTasks) {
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
        count
    }

    // =========================================================================
    // Multi-Photo Vision Session Persistence & Atomic AAP Commit (Gallery 0.4)
    // =========================================================================

    suspend fun listMultiPhotoItems(sessionId: String): Map<String, PersistedMultiPhotoItemSnapshot> =
        dao.listMultiPhotoItems(sessionId).associate { e ->
            e.stableRef to PersistedMultiPhotoItemSnapshot(
                stableRef = e.stableRef,
                versionFingerprint = e.versionFingerprint,
                status = runCatching { MultiPhotoItemStatus.valueOf(e.status) }.getOrDefault(MultiPhotoItemStatus.PENDING),
                perPhotoSourceId = e.perPhotoSourceId,
                perPhotoVersion = e.perPhotoVersion,
                resultJson = e.resultJson,
                errorMessage = e.errorMessage,
                extractionScope = e.extractionScope,
                goal = e.goal,
                modelFingerprint = e.modelFingerprint,
                questionHash = e.questionHash
            )
        }

    suspend fun upsertMultiPhotoItem(
        sessionId: String,
        outcome: MultiPhotoItemOutcome,
        expectedAnalysisEpoch: Long? = null,
        canCommit: () -> Boolean = { true }
    ): Boolean = db.withTransaction {
        if ((expectedAnalysisEpoch != null && analysisEpoch.get() != expectedAnalysisEpoch) || !canCommit()) {
            return@withTransaction false
        }
        dao.upsertMultiPhotoItem(
            MultiPhotoTaskItemEntity(
                sessionId = sessionId,
                pageOrder = outcome.pageOrder,
                stableRef = outcome.stableRef,
                opaquePhotoId = outcome.opaquePhotoId,
                versionFingerprint = outcome.versionFingerprint,
                status = outcome.status.name,
                perPhotoSourceId = outcome.perPhotoSourceId,
                perPhotoVersion = outcome.perPhotoVersion,
                resultJson = outcome.resultJson,
                errorMessage = outcome.errorMessage,
                updatedAtEpochMs = clock(),
                extractionScope = outcome.extractionScope,
                goal = outcome.goal,
                modelFingerprint = outcome.modelFingerprint,
                questionHash = outcome.questionHash
            )
        )
        true
    }

    suspend fun clearMultiPhotoSessionItems(sessionId: String): Int = db.withTransaction {
        analysisEpoch.incrementAndGet()
        dao.deleteMultiPhotoItemsForSession(sessionId)
    }

    // =========================================================================
    // Persistent Custom Virtual Albums & Undoable Change Audit Log (Gallery 0.5)
    // =========================================================================

    class AlbumUndoConflictException(message: String) : IllegalStateException(message)

    data class AlbumMutationResult(
        val album: VirtualAlbum?,
        val changeId: String,
        val addedCount: Int = 0,
        val removedCount: Int = 0,
        val skippedCount: Int = 0,
        val undoAvailable: Boolean = true
    )

    suspend fun listVirtualAlbums(
        photosByRef: Map<String, PhotoItem>,
        opaqueIdMapper: (String) -> String
    ): List<VirtualAlbum> {
        val albums = dao.listVirtualAlbums()
        if (albums.isEmpty()) return emptyList()
        val membersByAlbum = dao.listAllVirtualAlbumPhotos().groupBy { it.albumId }
        return albums.map { a -> toVirtualAlbumDomain(a, membersByAlbum[a.albumId].orEmpty(), photosByRef, opaqueIdMapper) }
    }

    suspend fun getVirtualAlbum(
        albumId: String,
        photosByRef: Map<String, PhotoItem>,
        opaqueIdMapper: (String) -> String
    ): VirtualAlbum? {
        val album = dao.getVirtualAlbum(albumId) ?: return null
        val members = dao.listVirtualAlbumPhotos(albumId)
        return toVirtualAlbumDomain(album, members, photosByRef, opaqueIdMapper)
    }

    suspend fun listRecentAlbumChangeLogs(limit: Int = 30): List<AlbumChangeLogRecord> =
        dao.listRecentAlbumChangeLogs(limit).map {
            AlbumChangeLogRecord(
                changeId = it.changeId,
                albumId = it.albumId,
                albumNameSnapshot = it.albumNameSnapshot,
                actionType = it.actionType,
                summary = it.summary,
                undoAvailable = !it.undone && !it.undoPayloadJson.isNullOrBlank(),
                undone = it.undone,
                createdAtEpochMs = it.createdAtEpochMs
            )
        }

    suspend fun createVirtualAlbum(
        name: String,
        description: String = "",
        theme: VirtualAlbumTheme = VirtualAlbumTheme.CUSTOM,
        initialPhotos: List<PhotoItem> = emptyList(),
        isManualOverride: Boolean = true,
        photosByRef: Map<String, PhotoItem> = initialPhotos.associateBy { it.stableRef },
        opaqueIdMapper: (String) -> String = { it }
    ): AlbumMutationResult = db.withTransaction {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 80) { "Album name must be 1..80 characters." }
        val cleanDesc = description.trim().take(300)
        val now = clock()
        val albumId = UUID.randomUUID().toString()
        val uniquePhotos = initialPhotos.distinctBy { it.stableRef }
        val entity = VirtualAlbumEntity(
            albumId = albumId,
            name = cleanName,
            description = cleanDesc,
            themeTag = theme.id,
            coverPhotoRef = uniquePhotos.firstOrNull()?.stableRef,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            revision = 1
        )
        dao.upsertVirtualAlbum(entity)
        val memberRows = uniquePhotos.mapIndexed { idx, p ->
            VirtualAlbumPhotoEntity(
                albumId = albumId,
                stableRef = p.stableRef,
                addedAtEpochMs = now,
                sortOrder = idx,
                versionAtAdd = p.versionFingerprint,
                isManualOverride = isManualOverride
            )
        }
        if (memberRows.isNotEmpty()) dao.upsertVirtualAlbumPhotos(memberRows)

        val changeId = UUID.randomUUID().toString()
        val undoJson = buildJsonObject {
            put("op", "DELETE_CREATED")
            put("albumId", albumId)
            put("baseRevision", 0)
            put("resultRevision", entity.revision)
            put("initialRefs", JsonArray(memberRows.map { JsonPrimitive(it.stableRef) }))
        }.toString()
        dao.upsertAlbumChangeLog(
            AlbumChangeLogEntity(
                changeId = changeId,
                albumId = albumId,
                albumNameSnapshot = cleanName,
                actionType = "CREATE_ALBUM",
                summary = "Created album '$cleanName' (${memberRows.size} photo refs)",
                undoPayloadJson = undoJson,
                undone = false,
                createdAtEpochMs = now
            )
        )
        val mergedPhotos = photosByRef + uniquePhotos.associateBy { it.stableRef }
        AlbumMutationResult(
            album = toVirtualAlbumDomain(entity, memberRows, mergedPhotos, opaqueIdMapper),
            changeId = changeId,
            addedCount = memberRows.size,
            undoAvailable = true
        )
    }

    suspend fun updateVirtualAlbum(
        albumId: String,
        newName: String? = null,
        newDescription: String? = null,
        newTheme: VirtualAlbumTheme? = null,
        expectedRevision: Int? = null,
        photosByRef: Map<String, PhotoItem> = emptyMap(),
        opaqueIdMapper: (String) -> String = { it }
    ): AlbumMutationResult = db.withTransaction {
        val existing = dao.getVirtualAlbum(albumId) ?: throw IllegalArgumentException("Unknown albumId: $albumId")
        if (expectedRevision != null && existing.revision != expectedRevision) {
            throw IllegalStateException("Revision mismatch: expected $expectedRevision but current is ${existing.revision}")
        }
        val cleanName = newName?.trim()?.also {
            require(it.isNotEmpty() && it.length <= 80) { "Album name must be 1..80 characters." }
        } ?: existing.name
        val cleanDesc = newDescription?.trim()?.take(300) ?: existing.description
        val cleanTheme = newTheme?.id ?: existing.themeTag
        val now = clock()
        val updated = existing.copy(
            name = cleanName,
            description = cleanDesc,
            themeTag = cleanTheme,
            updatedAtEpochMs = now,
            revision = existing.revision + 1
        )
        dao.upsertVirtualAlbum(updated)

        val changeId = UUID.randomUUID().toString()
        val undoJson = buildJsonObject {
            put("op", "RESTORE_META")
            put("albumId", albumId)
            put("baseRevision", existing.revision)
            put("resultRevision", updated.revision)
            put("prevName", existing.name)
            put("prevDescription", existing.description)
            put("prevThemeTag", existing.themeTag)
        }.toString()
        dao.upsertAlbumChangeLog(
            AlbumChangeLogEntity(
                changeId = changeId,
                albumId = albumId,
                albumNameSnapshot = cleanName,
                actionType = "UPDATE_ALBUM",
                summary = "Updated album '${existing.name}' -> '$cleanName'",
                undoPayloadJson = undoJson,
                undone = false,
                createdAtEpochMs = now
            )
        )
        val members = dao.listVirtualAlbumPhotos(albumId)
        AlbumMutationResult(
            album = toVirtualAlbumDomain(updated, members, photosByRef, opaqueIdMapper),
            changeId = changeId,
            undoAvailable = true
        )
    }

    suspend fun deleteVirtualAlbum(
        albumId: String,
        expectedRevision: Int? = null
    ): AlbumMutationResult = db.withTransaction {
        val existing = dao.getVirtualAlbum(albumId) ?: throw IllegalArgumentException("Unknown albumId: $albumId")
        if (expectedRevision != null && existing.revision != expectedRevision) {
            throw IllegalStateException("Revision mismatch: expected $expectedRevision but current is ${existing.revision}")
        }
        val members = dao.listVirtualAlbumPhotos(albumId)
        val now = clock()
        val undoJson = buildJsonObject {
            put("op", "RESTORE_DELETED")
            put("albumId", existing.albumId)
            put("baseRevision", existing.revision)
            put("deletedRevision", existing.revision)
            put("name", existing.name)
            put("description", existing.description)
            put("themeTag", existing.themeTag)
            existing.coverPhotoRef?.let { put("coverPhotoRef", it) }
            put("createdAtEpochMs", existing.createdAtEpochMs)
            put("revision", existing.revision)
            put("members", buildJsonArray {
                members.forEach { m ->
                    add(buildJsonObject {
                        put("ref", m.stableRef)
                        put("ver", m.versionAtAdd)
                        put("order", m.sortOrder)
                        put("manual", m.isManualOverride)
                    })
                }
            })
        }.toString()

        dao.deleteAllPhotosForAlbum(albumId)
        dao.deleteVirtualAlbum(albumId)
        val changeId = UUID.randomUUID().toString()
        dao.upsertAlbumChangeLog(
            AlbumChangeLogEntity(
                changeId = changeId,
                albumId = albumId,
                albumNameSnapshot = existing.name,
                actionType = "DELETE_ALBUM",
                summary = "Deleted virtual album '${existing.name}' (${members.size} refs; original photos untouched)",
                undoPayloadJson = undoJson,
                undone = false,
                createdAtEpochMs = now
            )
        )
        AlbumMutationResult(
            album = null,
            changeId = changeId,
            removedCount = members.size,
            undoAvailable = true
        )
    }

    suspend fun addPhotosToVirtualAlbum(
        albumId: String,
        photosToAdd: List<PhotoItem>,
        isManualOverride: Boolean = true,
        photosByRef: Map<String, PhotoItem> = photosToAdd.associateBy { it.stableRef },
        opaqueIdMapper: (String) -> String = { it }
    ): AlbumMutationResult = db.withTransaction {
        val existing = dao.getVirtualAlbum(albumId) ?: throw IllegalArgumentException("Unknown albumId: $albumId")
        val currentMembers = dao.listVirtualAlbumPhotos(albumId)
        val currentRefs = currentMembers.map { it.stableRef }.toSet()
        val maxOrder = currentMembers.maxOfOrNull { it.sortOrder } ?: -1
        val now = clock()
        val newlyAdded = mutableListOf<VirtualAlbumPhotoEntity>()
        var skipped = 0
        var nextOrder = maxOrder + 1
        for (p in photosToAdd.distinctBy { it.stableRef }) {
            if (p.stableRef in currentRefs) {
                skipped++
            } else {
                newlyAdded.add(
                    VirtualAlbumPhotoEntity(
                        albumId = albumId,
                        stableRef = p.stableRef,
                        addedAtEpochMs = now,
                        sortOrder = nextOrder++,
                        versionAtAdd = p.versionFingerprint,
                        isManualOverride = isManualOverride
                    )
                )
            }
        }
        val updated = if (newlyAdded.isNotEmpty()) {
            dao.upsertVirtualAlbumPhotos(newlyAdded)
            existing.copy(
                coverPhotoRef = existing.coverPhotoRef ?: newlyAdded.first().stableRef,
                updatedAtEpochMs = now,
                revision = existing.revision + 1
            ).also { dao.upsertVirtualAlbum(it) }
        } else {
            existing
        }
        val changeId = UUID.randomUUID().toString()
        val undoJson = if (newlyAdded.isNotEmpty()) {
            buildJsonObject {
                put("op", "REMOVE_ADDED_REFS")
                put("albumId", albumId)
                put("baseRevision", existing.revision)
                put("resultRevision", updated.revision)
                put("refs", JsonArray(newlyAdded.map { JsonPrimitive(it.stableRef) }))
            }.toString()
        } else {
            null
        }
        dao.upsertAlbumChangeLog(
            AlbumChangeLogEntity(
                changeId = changeId,
                albumId = albumId,
                albumNameSnapshot = updated.name,
                actionType = "ADD_PHOTOS",
                summary = "Added ${newlyAdded.size} photo ref(s) to '${updated.name}' (skipped $skipped duplicate)",
                undoPayloadJson = undoJson,
                undone = false,
                createdAtEpochMs = now
            )
        )
        val allMembers = dao.listVirtualAlbumPhotos(albumId)
        val mergedPhotos = photosByRef + photosToAdd.associateBy { it.stableRef }
        AlbumMutationResult(
            album = toVirtualAlbumDomain(updated, allMembers, mergedPhotos, opaqueIdMapper),
            changeId = changeId,
            addedCount = newlyAdded.size,
            skippedCount = skipped,
            undoAvailable = undoJson != null
        )
    }

    suspend fun removePhotosFromVirtualAlbum(
        albumId: String,
        refsToRemove: List<String>,
        photosByRef: Map<String, PhotoItem> = emptyMap(),
        opaqueIdMapper: (String) -> String = { it }
    ): AlbumMutationResult = db.withTransaction {
        val existing = dao.getVirtualAlbum(albumId) ?: throw IllegalArgumentException("Unknown albumId: $albumId")
        val currentMembers = dao.listVirtualAlbumPhotos(albumId)
        val removeSet = refsToRemove.distinct().toSet()
        val actuallyRemoved = currentMembers.filter { it.stableRef in removeSet }
        val skipped = (removeSet.size - actuallyRemoved.size).coerceAtLeast(0)
        val now = clock()
        val updated = if (actuallyRemoved.isNotEmpty()) {
            dao.deleteVirtualAlbumPhotos(albumId, actuallyRemoved.map { it.stableRef })
            val remaining = dao.listVirtualAlbumPhotos(albumId)
            val newCover = if (existing.coverPhotoRef in removeSet) remaining.firstOrNull()?.stableRef else existing.coverPhotoRef
            existing.copy(
                coverPhotoRef = newCover,
                updatedAtEpochMs = now,
                revision = existing.revision + 1
            ).also { dao.upsertVirtualAlbum(it) }
        } else {
            existing
        }
        val changeId = UUID.randomUUID().toString()
        val undoJson = if (actuallyRemoved.isNotEmpty()) {
            buildJsonObject {
                put("op", "RESTORE_REMOVED_REFS")
                put("albumId", albumId)
                put("baseRevision", existing.revision)
                put("resultRevision", updated.revision)
                put("members", buildJsonArray {
                    actuallyRemoved.forEach { m ->
                        add(buildJsonObject {
                            put("ref", m.stableRef)
                            put("ver", m.versionAtAdd)
                            put("order", m.sortOrder)
                            put("manual", m.isManualOverride)
                        })
                    }
                })
            }.toString()
        } else {
            null
        }
        dao.upsertAlbumChangeLog(
            AlbumChangeLogEntity(
                changeId = changeId,
                albumId = albumId,
                albumNameSnapshot = updated.name,
                actionType = "REMOVE_PHOTOS",
                summary = "Removed ${actuallyRemoved.size} photo ref(s) from '${updated.name}' (original files untouched)",
                undoPayloadJson = undoJson,
                undone = false,
                createdAtEpochMs = now
            )
        )
        val remainingMembers = dao.listVirtualAlbumPhotos(albumId)
        AlbumMutationResult(
            album = toVirtualAlbumDomain(updated, remainingMembers, photosByRef, opaqueIdMapper),
            changeId = changeId,
            removedCount = actuallyRemoved.size,
            skippedCount = skipped,
            undoAvailable = undoJson != null
        )
    }

    suspend fun undoAlbumChange(
        changeId: String,
        photosByRef: Map<String, PhotoItem> = emptyMap(),
        opaqueIdMapper: (String) -> String = { it }
    ): AlbumMutationResult = db.withTransaction {
        val log = dao.getAlbumChangeLog(changeId) ?: throw IllegalArgumentException("Unknown changeId: $changeId")
        if (log.undone) throw IllegalStateException("Change '$changeId' has already been undone.")
        val payloadRaw = log.undoPayloadJson?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Change '$changeId' does not support undo.")
        val payload = json.parseToJsonElement(payloadRaw).jsonObject
        val op = payload["op"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val now = clock()
        var restoredAlbum: VirtualAlbum? = null

        // Gallery 0.5.1 Section 2.3: Strictly verify album revision, original operation revision, and subsequent changes
        // so undoing an older operation NEVER overwrites later edits, deletes later-added photos, or revives stale state!
        val albumLogs = dao.listAlbumChangeLogsForAlbum(log.albumId)
        val targetLogIdx = albumLogs.indexOfFirst { it.changeId == changeId }
        val newerNonUndoneMutations = if (targetLogIdx > 0) {
            albumLogs.subList(0, targetLogIdx).filter { it.actionType != "UNDO" && !it.undone }
        } else {
            emptyList()
        }
        if (newerNonUndoneMutations.isNotEmpty()) {
            val latest = newerNonUndoneMutations.first()
            throw AlbumUndoConflictException(
                "Undo rejected (revision conflict): album '${log.albumNameSnapshot}' has newer change '${latest.actionType}' (${latest.changeId.take(8)}). Undo newer changes first to avoid overwriting later edits."
            )
        }

        suspend fun requireLiveAlbumAtExpectedRevision(aid: String): VirtualAlbumEntity {
            val expectedResultRev = payload["resultRevision"]?.jsonPrimitive?.intOrNull
                ?: throw AlbumUndoConflictException(
                    "Undo rejected: change '$changeId' lacks revision binding metadata; refusing unsafe rollback."
                )
            val cur = dao.getVirtualAlbum(aid)
                ?: throw AlbumUndoConflictException(
                    "Undo rejected: album '${log.albumNameSnapshot}' no longer exists."
                )
            if (cur.revision != expectedResultRev) {
                throw AlbumUndoConflictException(
                    "Undo rejected (revision conflict): expected album revision $expectedResultRev for '${cur.name}', but current revision is ${cur.revision}. Album was modified after this change."
                )
            }
            return cur
        }

        when (op) {
            "DELETE_CREATED" -> {
                val aid = payload["albumId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cur = requireLiveAlbumAtExpectedRevision(aid)
                val expectedInitialRefs = payload["initialRefs"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()
                val currentMemberRefs = dao.listVirtualAlbumPhotos(aid).map { it.stableRef }.toSet()
                if (expectedInitialRefs != null && currentMemberRefs != expectedInitialRefs) {
                    throw AlbumUndoConflictException(
                        "Undo rejected (content conflict): album '${cur.name}' membership changed after creation; refusing to delete newer photo references."
                    )
                }
                dao.deleteAllPhotosForAlbum(aid)
                dao.deleteVirtualAlbum(aid)
            }
            "RESTORE_META" -> {
                val aid = payload["albumId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cur = requireLiveAlbumAtExpectedRevision(aid)
                val reverted = cur.copy(
                    name = payload["prevName"]?.jsonPrimitive?.contentOrNull ?: cur.name,
                    description = payload["prevDescription"]?.jsonPrimitive?.contentOrNull ?: cur.description,
                    themeTag = payload["prevThemeTag"]?.jsonPrimitive?.contentOrNull ?: cur.themeTag,
                    updatedAtEpochMs = now,
                    revision = cur.revision + 1
                )
                dao.upsertVirtualAlbum(reverted)
                restoredAlbum = toVirtualAlbumDomain(reverted, dao.listVirtualAlbumPhotos(aid), photosByRef, opaqueIdMapper)
            }
            "RESTORE_DELETED" -> {
                val aid = payload["albumId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (dao.getVirtualAlbum(aid) != null) {
                    throw AlbumUndoConflictException(
                        "Undo rejected (revision conflict): album '${log.albumNameSnapshot}' already exists and cannot be overwritten by an older delete undo."
                    )
                }
                val deletedRev = payload["deletedRevision"]?.jsonPrimitive?.intOrNull
                    ?: payload["revision"]?.jsonPrimitive?.intOrNull
                    ?: throw AlbumUndoConflictException("Undo rejected: deleted album record lacks revision metadata.")
                val recreated = VirtualAlbumEntity(
                    albumId = aid,
                    name = payload["name"]?.jsonPrimitive?.contentOrNull ?: log.albumNameSnapshot,
                    description = payload["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    themeTag = payload["themeTag"]?.jsonPrimitive?.contentOrNull ?: VirtualAlbumTheme.CUSTOM.id,
                    coverPhotoRef = payload["coverPhotoRef"]?.jsonPrimitive?.contentOrNull,
                    createdAtEpochMs = payload["createdAtEpochMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: now,
                    updatedAtEpochMs = now,
                    revision = deletedRev + 1
                )
                dao.upsertVirtualAlbum(recreated)
                val restoredMembers = payload["members"]?.jsonArray?.mapNotNull { elem ->
                    val o = elem.jsonObject
                    val ref = o["ref"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    VirtualAlbumPhotoEntity(
                        albumId = aid,
                        stableRef = ref,
                        addedAtEpochMs = now,
                        sortOrder = o["order"]?.jsonPrimitive?.intOrNull ?: 0,
                        versionAtAdd = o["ver"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        isManualOverride = o["manual"]?.jsonPrimitive?.booleanOrNull ?: true
                    )
                }.orEmpty()
                if (restoredMembers.isNotEmpty()) dao.upsertVirtualAlbumPhotos(restoredMembers)
                restoredAlbum = toVirtualAlbumDomain(recreated, restoredMembers, photosByRef, opaqueIdMapper)
            }
            "REMOVE_ADDED_REFS" -> {
                val aid = payload["albumId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cur = requireLiveAlbumAtExpectedRevision(aid)
                val refs = payload["refs"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                if (refs.isNotEmpty()) dao.deleteVirtualAlbumPhotos(aid, refs)
                val rem = dao.listVirtualAlbumPhotos(aid)
                val updated = cur.copy(
                    coverPhotoRef = if (cur.coverPhotoRef in refs) rem.firstOrNull()?.stableRef else cur.coverPhotoRef,
                    updatedAtEpochMs = now,
                    revision = cur.revision + 1
                )
                dao.upsertVirtualAlbum(updated)
                restoredAlbum = toVirtualAlbumDomain(updated, rem, photosByRef, opaqueIdMapper)
            }
            "RESTORE_REMOVED_REFS" -> {
                val aid = payload["albumId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cur = requireLiveAlbumAtExpectedRevision(aid)
                val restoredMembers = payload["members"]?.jsonArray?.mapNotNull { elem ->
                    val o = elem.jsonObject
                    val ref = o["ref"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    VirtualAlbumPhotoEntity(
                        albumId = aid,
                        stableRef = ref,
                        addedAtEpochMs = now,
                        sortOrder = o["order"]?.jsonPrimitive?.intOrNull ?: 0,
                        versionAtAdd = o["ver"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        isManualOverride = o["manual"]?.jsonPrimitive?.booleanOrNull ?: true
                    )
                }.orEmpty()
                if (restoredMembers.isNotEmpty()) dao.upsertVirtualAlbumPhotos(restoredMembers)
                val updated = cur.copy(
                    coverPhotoRef = cur.coverPhotoRef ?: restoredMembers.firstOrNull()?.stableRef,
                    updatedAtEpochMs = now,
                    revision = cur.revision + 1
                )
                dao.upsertVirtualAlbum(updated)
                restoredAlbum = toVirtualAlbumDomain(updated, dao.listVirtualAlbumPhotos(aid), photosByRef, opaqueIdMapper)
            }
            else -> throw IllegalStateException("Unsupported undo op: $op")
        }

        dao.markAlbumChangeUndone(changeId)
        val undoLogId = UUID.randomUUID().toString()
        dao.upsertAlbumChangeLog(
            AlbumChangeLogEntity(
                changeId = undoLogId,
                albumId = log.albumId,
                albumNameSnapshot = restoredAlbum?.name ?: log.albumNameSnapshot,
                actionType = "UNDO",
                summary = "Undid ${log.actionType} on '${log.albumNameSnapshot}'",
                undoPayloadJson = null,
                undone = false,
                createdAtEpochMs = now
            )
        )
        AlbumMutationResult(
            album = restoredAlbum,
            changeId = undoLogId,
            undoAvailable = false
        )
    }

    private fun toVirtualAlbumDomain(
        entity: VirtualAlbumEntity,
        members: List<VirtualAlbumPhotoEntity>,
        photosByRef: Map<String, PhotoItem>,
        opaqueIdMapper: (String) -> String
    ): VirtualAlbum {
        val livePhotos = mutableListOf<PhotoItem>()
        var missing = 0
        for (m in members) {
            val p = photosByRef[m.stableRef]
            if (p != null) livePhotos.add(p) else missing++
        }
        val cover = entity.coverPhotoRef?.let { photosByRef[it] } ?: livePhotos.firstOrNull()
        return VirtualAlbum(
            albumId = entity.albumId,
            name = entity.name,
            description = entity.description,
            theme = VirtualAlbumTheme.fromId(entity.themeTag),
            coverPhoto = cover,
            coverOpaquePhotoId = cover?.let { opaqueIdMapper(it.stableRef) },
            photoCount = livePhotos.size,
            missingPhotoCount = missing,
            revision = entity.revision,
            createdAtEpochMs = entity.createdAtEpochMs,
            updatedAtEpochMs = entity.updatedAtEpochMs,
            photos = livePhotos
        )
    }

    /**
     * Atomically commits a completed multi-photo analysis into its bound AAP task (when present and authorized).
     * Sets `readOnlyVisionOnly = false` ONLY when `task.allowCrossAppWrites == true` AND [userConfirmedCrossAppWrites] == true!
     */
    suspend fun commitMultiPhotoResultToTask(
        orderedPhotos: List<PhotoItem>,
        parsed: ParsedGalleryVisionOutput,
        taskId: String?,
        attemptToken: String?,
        userConfirmedCrossAppWrites: Boolean,
        canCommitTask: (GalleryVisionTaskEntity) -> Boolean,
        expectedAnalysisEpoch: Long? = null,
        canCommitAnalysis: () -> Boolean = { true }
    ): Pair<Boolean, Int> = db.withTransaction {
        if ((expectedAnalysisEpoch != null && analysisEpoch.get() != expectedAnalysisEpoch) || !canCommitAnalysis()) {
            if (!taskId.isNullOrBlank() && !attemptToken.isNullOrBlank()) {
                val task = dao.getTask(taskId)
                if (task != null && task.phase == GalleryTaskPhase.ANALYZING && task.attempt == attemptToken) {
                    dao.updateTask(task.copy(phase = GalleryTaskPhase.WAITING_SELECTION, resultJson = null, attempt = null))
                }
            }
            return@withTransaction false to 0
        }
        if (taskId.isNullOrBlank() || attemptToken.isNullOrBlank()) {
            return@withTransaction false to 1
        }
        val task = dao.getTask(taskId) ?: return@withTransaction false to 0
        if (task.phase != GalleryTaskPhase.ANALYZING || task.attempt != attemptToken) {
            return@withTransaction false to 0
        }
        val now = clock()
        if (now >= task.expires || !canCommitTask(task)) {
            dao.updateTask(task.copy(phase = GalleryTaskPhase.WAITING_SELECTION, resultJson = null, attempt = null))
            return@withTransaction false to 0
        }
        val nextTaskVersion = task.visionVersion + 1
        val grantWrites = task.allowCrossAppWrites && userConfirmedCrossAppWrites
        val aapJson = parsed.toAapVisionResultJson(
            version = nextTaskVersion,
            allowCrossAppWrites = grantWrites
        )
        val refsJson = buildJsonArray {
            orderedPhotos.forEach { p ->
                add(buildJsonObject {
                    put("ref", p.stableRef)
                    put("ver", p.versionFingerprint)
                })
            }
        }.toString()
        val primary = orderedPhotos.firstOrNull()
        dao.updateTask(
            task.copy(
                phase = GalleryTaskPhase.COMPLETED,
                resultJson = aapJson.toString(),
                attempt = null,
                visionVersion = nextTaskVersion,
                selectedPhotoRef = primary?.stableRef,
                selectedPhotoVersion = primary?.versionFingerprint,
                selectedPhotoRefsJson = refsJson
            )
        )
        true to nextTaskVersion
    }

    // =========================================================================
    // Semantic Embedding Vector Persistence (Gallery 0.2)
    // =========================================================================

    suspend fun upsertEmbedding(
        photo: PhotoItem,
        modelId: String,
        modelVersion: String,
        vector: FloatArray,
        expectedIndexEpoch: Long? = null,
        canCommit: () -> Boolean = { true }
    ): Boolean = db.withTransaction {
        if ((expectedIndexEpoch != null && indexEpoch.get() != expectedIndexEpoch) || !canCommit()) {
            return@withTransaction false
        }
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
        true
    }

    suspend fun markEmbeddingFailed(
        photo: PhotoItem,
        modelId: String,
        modelVersion: String,
        expectedIndexEpoch: Long? = null,
        canCommit: () -> Boolean = { true }
    ): Boolean = db.withTransaction {
        if ((expectedIndexEpoch != null && indexEpoch.get() != expectedIndexEpoch) || !canCommit()) {
            return@withTransaction false
        }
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
        true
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
        db.withTransaction {
            val removed = dao.deleteEmbeddingsNotMatchingModel(activeModelId, activeModelVersion)
            dao.deleteAutoCategoriesNotMatchingModel(activeModelId, activeModelVersion)
            val groups = dao.listClusterGroups()
            if (groups.any { it.modelId != activeModelId || it.modelVersion != activeModelVersion }) {
                dao.deleteAllClusterMembers()
                dao.deleteAllClusterGroups()
            }
            if (removed > 0) indexEpoch.incrementAndGet()
            removed
        }

    suspend fun clearAllEmbeddings(): Int = db.withTransaction {
        indexEpoch.incrementAndGet()
        clusterEpoch.incrementAndGet()
        dao.deleteAllAutoCategories()
        dao.deleteAllClusterMembers()
        dao.deleteAllClusterGroups()
        dao.deleteAllEmbeddings()
    }

    suspend fun countValidEmbeddings(modelId: String, modelVersion: String): Int =
        dao.countValidEmbeddingsForModel(modelId, modelVersion)

    // =========================================================================
    // Visual Features (dHash / aHash / Quality / Lazy Content SHA-256) (v3)
    // =========================================================================

    suspend fun upsertVisualFeature(
        record: PhotoVisualFeatureRecord,
        expectedEpoch: Long? = null,
        canCommit: () -> Boolean = { true }
    ): Boolean = db.withTransaction {
        if ((expectedEpoch != null && clusterEpoch.get() != expectedEpoch) || !canCommit()) {
            return@withTransaction false
        }
        dao.upsertVisualFeature(
            PhotoVisualFeatureEntity(
                stableRef = record.stableRef,
                versionFingerprint = record.versionFingerprint,
                dhash64 = record.dhash64,
                ahash64 = record.ahash64,
                contentSha256 = record.contentSha256,
                sharpnessScore = record.sharpnessScore,
                exposureScore = record.exposureScore,
                overexposedRatio = record.overexposedRatio,
                underexposedRatio = record.underexposedRatio,
                resolutionScore = record.resolutionScore,
                qualityScore = record.qualityScore,
                qualityReasonCode = record.qualityReasonCode,
                updatedAtEpochMs = record.updatedAtEpochMs
            )
        )
        true
    }

    suspend fun listVisualFeatures(): Map<String, PhotoVisualFeatureRecord> =
        dao.listAllVisualFeatures().associate { e ->
            e.stableRef to PhotoVisualFeatureRecord(
                stableRef = e.stableRef,
                versionFingerprint = e.versionFingerprint,
                dhash64 = e.dhash64,
                ahash64 = e.ahash64,
                contentSha256 = e.contentSha256,
                sharpnessScore = e.sharpnessScore,
                exposureScore = e.exposureScore,
                overexposedRatio = e.overexposedRatio,
                underexposedRatio = e.underexposedRatio,
                resolutionScore = e.resolutionScore,
                qualityScore = e.qualityScore,
                qualityReasonCode = e.qualityReasonCode,
                updatedAtEpochMs = e.updatedAtEpochMs
            )
        }

    // =========================================================================
    // Smart Categories & User Overrides (v3)
    // =========================================================================

    suspend fun listCategoryAssignments(): List<PhotoCategoryAssignment> =
        dao.listAllCategories().map { it.toDomain() }

    /**
     * Replaces ONLY `AUTO` category labels for [photo] while preserving `USER_ADDED` and `USER_REMOVED` overrides!
     */
    suspend fun replaceAutoCategoriesForPhoto(
        photo: PhotoItem,
        modelId: String,
        modelVersion: String,
        autoCategories: List<Pair<String, Float>>,
        expectedIndexEpoch: Long? = null,
        canCommit: () -> Boolean = { true }
    ): Boolean = db.withTransaction {
        if ((expectedIndexEpoch != null && indexEpoch.get() != expectedIndexEpoch) || !canCommit()) {
            return@withTransaction false
        }
        val existing = dao.listCategoriesForPhoto(photo.stableRef)
        val userLocked = existing.filter {
            it.source == CategoryAssignmentSource.USER_ADDED.name ||
                it.source == CategoryAssignmentSource.USER_REMOVED.name
        }.map { it.categoryId }.toSet()

        dao.deleteAutoCategoriesForPhoto(photo.stableRef)
        val now = clock()
        var insertedReal = 0
        for ((catId, conf) in autoCategories) {
            if (catId in userLocked) continue
            dao.upsertCategory(
                PhotoCategoryEntity(
                    stableRef = photo.stableRef,
                    categoryId = catId,
                    versionFingerprint = photo.versionFingerprint,
                    modelId = modelId,
                    modelVersion = modelVersion,
                    confidence = conf,
                    source = CategoryAssignmentSource.AUTO.name,
                    updatedAtEpochMs = now
                )
            )
            insertedReal++
        }
        // 0.3 Audit Fix #7: Persist an evaluated sentinel when a photo has zero auto-categories
        // so incremental organize scans don't endlessly re-classify uncategorized photos!
        if (insertedReal == 0) {
            dao.upsertCategory(
                PhotoCategoryEntity(
                    stableRef = photo.stableRef,
                    categoryId = SmartCategoryEngine.UNCATEGORIZED_MARKER_ID,
                    versionFingerprint = photo.versionFingerprint,
                    modelId = modelId,
                    modelVersion = modelVersion,
                    confidence = 0f,
                    source = CategoryAssignmentSource.AUTO.name,
                    updatedAtEpochMs = now
                )
            )
        }
        true
    }

    suspend fun setUserCategoryOverride(
        photo: PhotoItem,
        categoryId: String,
        include: Boolean
    ) = db.withTransaction {
        dao.upsertCategory(
            PhotoCategoryEntity(
                stableRef = photo.stableRef,
                categoryId = categoryId,
                versionFingerprint = photo.versionFingerprint,
                modelId = "user",
                modelVersion = "manual",
                confidence = if (include) 1f else 0f,
                source = if (include) CategoryAssignmentSource.USER_ADDED.name else CategoryAssignmentSource.USER_REMOVED.name,
                updatedAtEpochMs = clock()
            )
        )
    }

    suspend fun clearAllAutoCategories(): Int = db.withTransaction {
        indexEpoch.incrementAndGet()
        dao.deleteAllAutoCategories()
    }

    // =========================================================================
    // Similarity & Duplicate Cluster Persistence (v3)
    // =========================================================================

    suspend fun replaceClusters(
        groups: List<PhotoClusterGroup>,
        versionByRef: Map<String, String>,
        expectedClusterEpoch: Long? = null,
        canCommit: () -> Boolean = { true }
    ): Boolean = db.withTransaction {
        if ((expectedClusterEpoch != null && clusterEpoch.get() != expectedClusterEpoch) || !canCommit()) {
            return@withTransaction false
        }
        // Preserve previous user-selected best photo when a group's member set is still compatible
        val prevGroups = dao.listClusterGroups()
        val prevUserPicks = prevGroups.mapNotNull { g ->
            g.userSelectedBestRef?.let { g.groupId to it }
        }.toMap()

        dao.deleteAllClusterMembers()
        dao.deleteAllClusterGroups()
        for (g in groups) {
            val keptPick = g.userSelectedBestRef
                ?: prevUserPicks[g.groupId]?.takeIf { pick -> g.members.any { it.stableRef == pick } }
            dao.upsertClusterGroup(
                PhotoClusterGroupEntity(
                    groupId = g.groupId,
                    tier = g.tier.name,
                    reasonCode = g.reasonCode,
                    recommendedBestRef = g.recommendedBestRef,
                    userSelectedBestRef = keptPick,
                    reclaimableBytes = g.reclaimableBytes,
                    modelId = g.modelId,
                    modelVersion = g.modelVersion,
                    updatedAtEpochMs = g.updatedAtEpochMs
                )
            )
            dao.upsertClusterMembers(
                g.members.map { m ->
                    PhotoClusterMemberEntity(
                        groupId = g.groupId,
                        stableRef = m.stableRef,
                        versionFingerprint = m.photo?.versionFingerprint ?: versionByRef[m.stableRef].orEmpty(),
                        similarityToBest = m.similarityToBest,
                        dhashHammingToBest = m.dhashHammingToBest,
                        qualityScore = m.qualityScore,
                        qualityReasonCode = m.qualityReasonCode
                    )
                }
            )
        }
        true
    }

    suspend fun listPersistedClusterGroups(
        photosByRef: Map<String, PhotoItem>,
        opaqueIdMapper: (String) -> String
    ): List<PhotoClusterGroup> {
        val groups = dao.listClusterGroups()
        if (groups.isEmpty()) return emptyList()
        val membersByGroup = dao.listClusterMembers().groupBy { it.groupId }
        return groups.mapNotNull { ge ->
            val tier = runCatching { PhotoClusterTier.valueOf(ge.tier) }.getOrNull() ?: return@mapNotNull null
            val rawMembers = membersByGroup[ge.groupId].orEmpty()
            val liveMembers = rawMembers.mapNotNull { me ->
                val photo = photosByRef[me.stableRef] ?: return@mapNotNull null
                if (me.versionFingerprint.isNotEmpty() && photo.versionFingerprint != me.versionFingerprint) {
                    return@mapNotNull null
                }
                PhotoClusterMember(
                    groupId = ge.groupId,
                    stableRef = me.stableRef,
                    photo = photo,
                    opaquePhotoId = opaqueIdMapper(me.stableRef),
                    similarityToBest = me.similarityToBest,
                    dhashHammingToBest = me.dhashHammingToBest,
                    qualityScore = me.qualityScore,
                    qualityReasonCode = me.qualityReasonCode,
                    isRecommendedBest = me.stableRef == ge.recommendedBestRef,
                    isUserSelectedBest = me.stableRef == ge.userSelectedBestRef
                )
            }.sortedWith(
                compareByDescending<PhotoClusterMember> { it.isUserSelectedBest }
                    .thenByDescending { it.isRecommendedBest }
                    .thenByDescending { it.qualityScore }
                    .thenBy { it.stableRef }
            )
            if (liveMembers.size < 2) return@mapNotNull null
            val validUserPick = ge.userSelectedBestRef?.takeIf { pick -> liveMembers.any { it.stableRef == pick } }
            val validRecBest = ge.recommendedBestRef.takeIf { rec -> liveMembers.any { it.stableRef == rec } }
                ?: liveMembers.first().stableRef
            val activeBest = validUserPick ?: validRecBest
            // 0.3 Audit Fix #6: Dynamically recompute potential reclaimable bytes from LIVE valid members
            // minus whichever photo is actively kept (`userSelectedBestRef ?: recommendedBestRef`)!
            val dynamicReclaimable = if (tier == PhotoClusterTier.EXACT_DUPLICATE || tier == PhotoClusterTier.NEAR_DUPLICATE) {
                liveMembers
                    .filter { it.stableRef != activeBest }
                    .sumOf { (it.photo?.sizeBytes ?: 0L).coerceAtLeast(0L) }
            } else {
                0L
            }
            PhotoClusterGroup(
                groupId = ge.groupId,
                tier = tier,
                reasonCode = ge.reasonCode,
                recommendedBestRef = validRecBest,
                userSelectedBestRef = validUserPick,
                reclaimableBytes = dynamicReclaimable,
                modelId = ge.modelId,
                modelVersion = ge.modelVersion,
                updatedAtEpochMs = ge.updatedAtEpochMs,
                members = liveMembers
            )
        }
    }

    suspend fun setUserBestPhotoForGroup(groupId: String, stableRef: String?): Int =
        dao.updateUserSelectedBestForGroup(groupId, stableRef)

    suspend fun clearAllClusters(): Int = db.withTransaction {
        clusterEpoch.incrementAndGet()
        dao.deleteAllClusterMembers()
        dao.deleteAllClusterGroups()
    }

    private fun PhotoCategoryEntity.toDomain(): PhotoCategoryAssignment = PhotoCategoryAssignment(
        stableRef = stableRef,
        categoryId = categoryId,
        versionFingerprint = versionFingerprint,
        modelId = modelId,
        modelVersion = modelVersion,
        confidence = confidence,
        source = runCatching { CategoryAssignmentSource.valueOf(source) }.getOrDefault(CategoryAssignmentSource.AUTO),
        updatedAtEpochMs = updatedAtEpochMs
    )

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
                    due = obj["due"]?.jsonPrimitive?.contentOrNull,
                    sourcePhotoIndex = obj["sourcePhotoIndex"]?.jsonPrimitive?.intOrNull,
                    sourceOpaqueId = obj["sourceOpaqueId"]?.jsonPrimitive?.contentOrNull,
                    conflict = obj["conflict"]?.jsonPrimitive?.booleanOrNull ?: false,
                    itemId = obj["itemId"]?.jsonPrimitive?.contentOrNull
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
