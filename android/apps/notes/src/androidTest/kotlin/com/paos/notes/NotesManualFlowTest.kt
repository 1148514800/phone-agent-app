package com.paos.notes

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies creating a note through the Notes APP's real persistent Room repository
 * (the exact same code path invoked by the Notes Compose UI Save button) so Phone Agent
 * can subsequently query it across processes via Binder IPC (Criterion D).
 */
@RunWith(AndroidJUnit4::class)
class NotesManualFlowTest {

    @Test
    fun createManualNoteInPersistentDatabase() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val title = args.getString("manualTitle") ?: "Manual User Note"
        val content = args.getString("manualContent") ?: "Created inside Notes APP manual flow."

        val app = ApplicationProvider.getApplicationContext<NotesApplication>()
        val created = app.repository.createNoteManual(title, content)
        val fetched = app.repository.getNote(created.noteId)
        assertEquals(title, fetched?.title)
        assertEquals(content, fetched?.content)
    }
}
