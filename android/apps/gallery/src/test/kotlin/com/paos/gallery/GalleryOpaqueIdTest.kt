package com.paos.gallery

import com.paos.gallery.model.PhotoItem
import com.paos.gallery.semantic.OpaquePhotoTokenMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.security.MessageDigest

class GalleryOpaqueIdTest {
    private val salt = "unit-test-install"
    private val mapper = OpaquePhotoTokenMapper(salt)

    private fun photo(index: Int) = PhotoItem(
        stableRef = "ms:$index", contentUri = "content://test/$index",
        displayName = "IMG_$index.jpg", mimeType = "image/jpeg",
        width = 1200, height = 900, sizeBytes = 200_000L,
        dateTakenEpochMs = 0, dateModifiedEpochSec = 0, versionFingerprint = "v1"
    )

    // Reference implementation from fac1283, including the original per-byte formatting.
    private fun referenceId(ref: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$salt|$ref".toByteArray())
        val hex = digest.take(10).joinToString("") { "%02x".format(it) }
        return "ph_$hex"
    }

    @Test
    fun tokenFormatRemainsCompatibleWithExistingAlbums() {
        val refs = List(256) { "ms:$it" } + listOf("", "picker:相册/壁纸", "a|b", "📷")
        for (ref in refs) assertEquals(referenceId(ref), mapper.toOpaqueId(ref))
    }

    @Test
    fun resolvesFirstVisiblePhotoInRequestOrderWithoutLeakingAcrossSnapshots() {
        val first = photo(1)
        val second = photo(2)
        val later = first.copy(versionFingerprint = "v2")
        val photos = listOf(first, later, second)
        val a = referenceId(first.stableRef)
        val b = referenceId(second.stableRef)
        val foreign = OpaquePhotoTokenMapper("different-install").toOpaqueId(first.stableRef)
        val ids = listOf(b, a, foreign, a, "missing")
        assertEquals(listOf(second, first, first), mapper.resolveStableRefs(ids, photos))
        assertEquals(listOf(second), mapper.resolveStableRefs(ids, listOf(second)))
        assertEquals(listOf(later, later), mapper.resolveStableRefs(ids, listOf(later)))
        assertEquals(emptyList<PhotoItem>(), mapper.resolveStableRefs(ids, emptyList()))
        assertEquals(emptyList<PhotoItem>(), mapper.resolveStableRefs(emptyList(), photos))
        assertSame(first, mapper.resolveStableRef(a, photos))
        assertSame(first, mapper.resolveStableRefs(listOf(a), photos).single())
    }

    @Test
    fun onePassStopsAsSoonAsEveryRequestedIdHasBeenFound() {
        val accessed = mutableListOf<Int>()
        val photos = object : AbstractList<PhotoItem>() {
            override val size = 10_000
            override fun get(index: Int): PhotoItem {
                accessed.add(index)
                return photo(index)
            }
        }
        val ids = listOf(6, 1, 3, 3).map { referenceId("ms:$it") }
        assertEquals(listOf(photo(6), photo(1), photo(3), photo(3)), mapper.resolveStableRefs(ids, photos))
        assertEquals((0..6).toList(), accessed)
    }

    @Test
    fun lookupMatchesIndependentSearchAtEachBatchSize() {
        val photos = List(2_000) { photo(it) }
        for (count in listOf(1, 8, 200)) {
            val expected = List(count) { photos[(it + 1) * photos.size / count - 1] }.asReversed()
            val ids = expected.map { referenceId(it.stableRef) }
            assertEquals(expected, mapper.resolveStableRefs(ids, photos))
            if (System.getenv("PAOS_BENCH_GALLERY") == "1") {
                compareGalleryImplementations(
                    "gallery_lookup photos=${photos.size} ids=${ids.size}", expected,
                    old = { ids.mapNotNull { id -> photos.firstOrNull { referenceId(it.stableRef) == id } } },
                    current = { mapper.resolveStableRefs(ids, photos) }
                )
            }
        }
    }
}
