package com.paos.notes

import com.paos.notes.agent.NotesToolsFactory
import org.junit.Assert.assertEquals
import org.junit.Test

class NotesMetadataTest {
    @Test
    fun appMetadataIsStableAndPlatformIndependent() {
        assertEquals("paos.notes", NotesToolsFactory.APP_ID)
        assertEquals("notes.read", NotesToolsFactory.PERM_READ)
        assertEquals("notes.write", NotesToolsFactory.PERM_WRITE)
    }
}
