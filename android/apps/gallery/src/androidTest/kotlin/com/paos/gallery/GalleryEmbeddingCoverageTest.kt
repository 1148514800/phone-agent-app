package com.paos.gallery

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.gallery.data.EmbeddingVersion
import com.paos.gallery.data.GalleryAnalysisRepository
import com.paos.gallery.data.GalleryDatabase
import com.paos.gallery.data.PhotoEmbeddingEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GalleryEmbeddingCoverageTest {
    @Test
    fun versionsMatchDecodedVectorsAndTrackReplacement() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GalleryDatabase::class.java).build()
        try {
            val repo = GalleryAnalysisRepository(db)
            val dao = db.galleryDao()
            val row = PhotoEmbeddingEntity(
                "a", "v1", "model", "1", 2, ByteArray(8), "INDEXED", 1, 1, 1, 1
            )
            val rows = listOf(
                row, row.copy(stableRef = "b", dimensions = 1),
                row.copy(stableRef = "c", dimensions = 0, embeddingBlob = ByteArray(0)),
                row.copy(stableRef = "d", modelVersion = "2"),
                row.copy(stableRef = "e", modelId = "other"),
                row.copy(stableRef = "f", status = "FAILED")
            )
            db.withTransaction { rows.forEach { dao.upsertEmbedding(it) } }
            val expected = repo.listValidEmbeddings("model", "1").map { EmbeddingVersion(it.stableRef, it.versionFingerprint) }
            assertEquals(listOf(EmbeddingVersion("a", "v1")), expected)
            assertEquals(expected, repo.listValidEmbeddingVersions("model", "1"))
            assertEquals(rows.size, dao.listAllEmbeddingVersions().size)
            withTimeout(10_000) {
                repo.observeEmbeddingChanges().map {
                    repo.listValidEmbeddingVersions("model", "1").single()
                }.first { version ->
                    if (version.versionFingerprint == "v1") dao.upsertEmbedding(row.copy(versionFingerprint = "v2"))
                    version == EmbeddingVersion("a", "v2")
                }
            }

            if (System.getenv("PAOS_BENCH_ROOM") == "1") {
                val vector = row.copy(dimensions = 768, embeddingBlob = ByteArray(768 * 4))
                db.withTransaction {
                    dao.deleteAllEmbeddings()
                    repeat(2000) { dao.upsertEmbedding(vector.copy(stableRef = "photo-$it")) }
                }
                compareReads(repo)
            }
        } finally {
            db.close()
        }
    }

    private suspend fun compareReads(repo: GalleryAnalysisRepository) {
        val samples = listOf(mutableListOf<Long>(), mutableListOf<Long>())
        val expected = repo.listValidEmbeddingVersions("model", "1").toSet()
        assertEquals(2000, expected.size)
        repeat(12) { round ->
            for (i in listOf(round % 2, 1 - round % 2)) {
                val start = System.nanoTime()
                val rows = if (i == 0) {
                    repo.listValidEmbeddings("model", "1").map { EmbeddingVersion(it.stableRef, it.versionFingerprint) }
                } else {
                    repo.listValidEmbeddingVersions("model", "1")
                }
                val elapsed = System.nanoTime() - start
                assertEquals(expected, rows.toSet())
                if (round >= 3) samples[i].add(elapsed)
            }
        }
        samples.forEachIndexed { index, values ->
            println("room_embedding projected=${index == 1} samples_ns=${values.sorted()}")
        }
    }
}
