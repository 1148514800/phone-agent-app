package com.paos.gallery

import com.paos.gallery.ai.InMemoryGallerySecretStore
import com.paos.gallery.media.PhotoGrouping
import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.PhotoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class GalleryGroupingAndSecretStoreTest {

    @Test
    fun groupsPhotosChronologicallyByDateDescending() {
        val d1Morning = Instant.parse("2026-12-20T08:00:00Z").toEpochMilli()
        val d1Evening = Instant.parse("2026-12-20T20:00:00Z").toEpochMilli()
        val d2Noon = Instant.parse("2026-12-21T12:00:00Z").toEpochMilli()

        val photos = listOf(
            samplePhoto("ms:1", d1Morning),
            samplePhoto("ms:2", d2Noon),
            samplePhoto("ms:3", d1Evening)
        )
        val groups = PhotoGrouping.groupByDate(photos, zoneId = ZoneOffset.UTC)
        assertEquals(listOf("2026-12-21", "2026-12-20"), groups.map { it.dateKey })
        assertEquals(listOf("ms:2"), groups[0].photos.map { it.stableRef })
        assertEquals(listOf("ms:3", "ms:1"), groups[1].photos.map { it.stableRef })
    }

    @Test
    fun inMemorySecretStoreBindsKeyToBaseUrlAndCredentialsRedactToString() {
        val store = InMemoryGallerySecretStore()
        assertTrue(store.saveApiKey("https://api.example.com/v1/", "sk-gallery-secret-xyz").isSuccess)
        assertTrue(store.hasApiKeyFor("https://api.example.com/v1"))
        assertEquals("sk-gallery-secret-xyz", store.readApiKey("https://api.example.com/v1"))
        assertFalse(store.hasApiKeyFor("https://other.example.com/v1"))
        assertNull(store.readApiKey("https://other.example.com/v1"))

        val creds = GalleryModelCredentials("https://api.example.com/v1", "vision-m", "sk-gallery-secret-xyz")
        assertFalse(creds.toString().contains("sk-gallery-secret-xyz"))

        assertTrue(store.clearApiKey().isSuccess)
        assertNull(store.readApiKey("https://api.example.com/v1"))
    }

    private fun samplePhoto(ref: String, epochMs: Long) = PhotoItem(
        stableRef = ref,
        contentUri = "content://media/external/images/media/${ref.substringAfter(':')}",
        displayName = "$ref.jpg",
        mimeType = "image/jpeg",
        width = 1600,
        height = 1200,
        sizeBytes = 123_456L,
        dateTakenEpochMs = epochMs,
        dateModifiedEpochSec = epochMs / 1000L,
        versionFingerprint = PhotoItem.computeVersionFingerprint(123_456L, epochMs / 1000L, 1600, 1200)
    )
}
