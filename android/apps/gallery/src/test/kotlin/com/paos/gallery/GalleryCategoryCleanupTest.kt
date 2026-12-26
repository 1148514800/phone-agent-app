package com.paos.gallery

import com.paos.gallery.data.CategoryCleanup
import com.paos.gallery.data.PhotoCategoryEntity
import com.paos.gallery.data.categoryCleanupPlan
import com.paos.gallery.model.CategoryAssignmentSource
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class GalleryCategoryCleanupTest {
    private fun row(ref: String, category: String, version: String, source: String) =
        PhotoCategoryEntity(ref, category, version, "model", "1", 0.8f, source, 0L)

    // Compare only the ordered DAO operations. Timing excludes Room and actual deletions.
    private fun reference(rows: List<PhotoCategoryEntity>, live: Map<String, String>) = buildList<Pair<String, CategoryCleanup>> {
        val refs = rows.map { it.stableRef }.toSet()
        for (ref in refs) {
            val version = live[ref]
            if (version == null) {
                add(ref to CategoryCleanup.ALL)
            } else if (rows.any {
                    it.stableRef == ref && it.source == CategoryAssignmentSource.AUTO.name &&
                        it.versionFingerprint != version
                }
            ) {
                add(ref to CategoryCleanup.AUTO_ONLY)
            }
        }
    }

    private fun actual(rows: List<PhotoCategoryEntity>, live: Map<String, String>) = buildList<Pair<String, CategoryCleanup>> {
        for ((ref, action) in categoryCleanupPlan(rows, live)) {
            if (action != CategoryCleanup.KEEP) add(ref to action)
        }
    }

    @Test
    fun preservesOverridesAndDoesNotLoseStaleFlagsOnLaterRows() {
        val rows = listOf(
            row("a", "1", "old", "USER_ADDED"),
            row("b", "1", "old", "USER_REMOVED"),
            row("c", "1", "old", "USER_ADDED"),
            row("a", "2", "old", "AUTO"),
            row("b", "2", "old", "AUTO"),
            row("a", "3", "new", "AUTO"),
            row("a", "4", "old", "USER_REMOVED"),
            row("c", "2", "new", "AUTO")
        )
        val live = mapOf("a" to "new", "c" to "new")
        assertEquals(listOf("a" to CategoryCleanup.AUTO_ONLY, "b" to CategoryCleanup.ALL), actual(rows, live))
    }

    @Test
    fun matchesPreviousDecisionsAndOrderAcrossMixedSnapshots() {
        val random = Random(137)
        val sources = listOf("AUTO", "USER_ADDED", "USER_REMOVED", "UNKNOWN")
        repeat(40) {
            val live = (0..60).filter { random.nextBoolean() }.associate { "ms:$it" to "v1" }
            val rows = List(random.nextInt(250)) { index ->
                row("ms:${random.nextInt(61)}", "$index", "v${random.nextInt(2)}", sources.random(random))
            }
            assertEquals(reference(rows, live), actual(rows, live))
        }
    }

    @Test
    fun unchangedGalleryVisitsEachCategoryRowOnce() {
        val count = if (System.getenv("PAOS_BENCH_GALLERY") == "1") 5_000 else 100
        val live = (0 until count).associate { "ms:$it" to "v1" }
        val rows = List(count * 2) { row("ms:${it / 2}", "${it % 2}", "v1", "AUTO") }
        var reads = 0
        val observed = object : AbstractList<PhotoCategoryEntity>() {
            override val size = rows.size
            override fun get(index: Int): PhotoCategoryEntity {
                reads++
                return rows[index]
            }
        }
        val expected = emptyList<Pair<String, CategoryCleanup>>()
        assertEquals(expected, actual(observed, live))
        assertEquals(rows.size, reads)
        if (System.getenv("PAOS_BENCH_GALLERY") == "1") {
            compareGalleryImplementations(
                "gallery_categories photos=$count rows=${rows.size}", expected,
                old = { reference(rows, live) }, current = { actual(rows, live) }
            )
        }
    }
}
