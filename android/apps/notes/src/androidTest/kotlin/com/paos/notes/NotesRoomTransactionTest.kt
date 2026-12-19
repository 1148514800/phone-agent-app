package com.paos.notes

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.notes.agent.NotesToolsFactory
import com.paos.notes.data.NotesDatabase
import com.paos.notes.data.NotesRepository
import com.paos.protocol.AapClient
import com.paos.protocol.AapErrorType
import com.paos.protocol.CallerContext
import com.paos.protocol.InMemoryAapTransport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotesRoomTransactionTest {

    private lateinit var db: NotesDatabase
    private lateinit var repository: NotesRepository

    @Test
    fun previewsAreBoundedWhileDetailsRetainFullText() = runBlocking {
        val body = "笔记".repeat(200)
        val note = repository.createNoteManual("Preview", body)
        assertEquals(body.take(160), repository.observePreviews().first().single().preview)
        assertEquals(body, repository.observeNote(note.noteId).first()?.content)
        repository.deleteNoteManual(note.noteId)
        assertTrue(repository.observePreviews().first().isEmpty())
        assertEquals(null, repository.observeNote(note.noteId).first())
    }

    @Test
    fun versionOneUpgradeKeepsNotesAndWriteReceipts() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-${UUID.randomUUID()}.db"
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("""CREATE TABLE notes (
                    noteId TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, content TEXT NOT NULL,
                    createdAtEpochMs INTEGER NOT NULL, createdAtIso TEXT NOT NULL, updatedAtIso TEXT NOT NULL)""")
                old.execSQL("""CREATE TABLE idempotency_records (
                    callerId TEXT NOT NULL, toolName TEXT NOT NULL, idempotencyKey TEXT NOT NULL,
                    requestHash TEXT NOT NULL, responseJson TEXT NOT NULL, createdAtEpochMs INTEGER NOT NULL,
                    PRIMARY KEY(callerId, toolName, idempotencyKey))""")
                old.execSQL("INSERT INTO notes VALUES ('n', 'title', 'full text', 1, 'a', 'b')")
                old.execSQL("INSERT INTO idempotency_records VALUES ('c', 't', 'k', 'h', '{}', 1)")
                old.version = 1
            }
            val upgraded = Room.databaseBuilder(context, NotesDatabase::class.java, name)
                .addMigrations(NotesDatabase.MIGRATION_1_2).build()
            try {
                assertEquals("full text", upgraded.noteDao().getById("n")?.content)
                assertEquals("h", upgraded.idempotencyDao().find("c", "t", "k")?.requestHash)
            } finally {
                upgraded.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Before
    fun setUp() {
        db = NotesDatabase.createInMemory(ApplicationProvider.getApplicationContext())
        repository = NotesRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun manualAndAgentOperationsShareSingleRoomDatabaseWithAtomicIdempotency() = runBlocking {
        val manualNote = repository.createNoteManual("Manual Title", "Manual Body")

        val dispatcher = NotesToolsFactory.createDispatcher(repository)
        val client = AapClient(InMemoryAapTransport(dispatcher))
        val caller = CallerContext("android:pkg=com.paos.phoneagent;uid=10001;cert=test", setOf("notes.read", "notes.write"))

        // 1. Agent reads manual note via notes.get
        val getResp = client.callTool(
            caller = caller,
            toolName = "notes.get",
            arguments = buildJsonObject { put("noteId", manualNote.noteId) }
        )
        assertTrue(getResp.isSuccess)
        val getOut = client.decodeToolsCall(getResp).output
        assertEquals("Manual Title", getOut.getValue("title").jsonPrimitive.content)
        assertEquals("Manual Body", getOut.getValue("content").jsonPrimitive.content)

        // 2. Agent creates note with idempotencyKey
        val create1 = client.callTool(
            caller = caller,
            toolName = "notes.create",
            arguments = buildJsonObject {
                put("title", "Agent Note")
                put("content", "Created via AAP")
            },
            idempotencyKey = "room-idem-001"
        )
        assertTrue(create1.isSuccess)
        val res1 = client.decodeToolsCall(create1)
        assertFalse(res1.replayed)
        val createdId = res1.output.getValue("noteId").jsonPrimitive.content

        // 3. Replay with same key + same args -> identical noteId, replayed=true, NO duplicate row
        val create2 = client.callTool(
            caller = caller,
            toolName = "notes.create",
            arguments = buildJsonObject {
                put("content", "Created via AAP")
                put("title", "Agent Note")
            },
            idempotencyKey = "room-idem-001"
        )
        assertTrue(create2.isSuccess)
        val res2 = client.decodeToolsCall(create2)
        assertTrue(res2.replayed)
        assertEquals(createdId, res2.output.getValue("noteId").jsonPrimitive.content)

        // 4. Conflict with same key + different args -> IDEMPOTENCY_CONFLICT, still only 2 rows
        val conflict = client.callTool(
            caller = caller,
            toolName = "notes.create",
            arguments = buildJsonObject {
                put("title", "Changed Title")
                put("content", "Created via AAP")
            },
            idempotencyKey = "room-idem-001"
        )
        assertTrue(conflict.isError)
        assertEquals(AapErrorType.IDEMPOTENCY_CONFLICT.name, conflict.error?.data?.errorType)

        // 5. Verify total count in Room is strictly 2 (manual + single agent note)
        val listResp = client.callTool(
            caller = caller,
            toolName = "notes.list",
            arguments = buildJsonObject { put("limit", 10); put("offset", 0) }
        )
        assertTrue(listResp.isSuccess)
        val listOut = client.decodeToolsCall(listResp).output
        assertEquals(2, listOut.getValue("totalCount").jsonPrimitive.int)
        assertEquals(2, listOut.getValue("items").jsonArray.size)
        // Verify notes.list does NOT include full content field
        val firstItem = listOut.getValue("items").jsonArray[0].jsonObject
        assertFalse("notes.list summary must not return full content", firstItem.containsKey("content"))
    }
}
