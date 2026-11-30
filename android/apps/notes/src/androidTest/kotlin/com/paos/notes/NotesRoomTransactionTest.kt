package com.paos.notes

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.notes.agent.NotesToolsFactory
import com.paos.notes.data.NotesDatabase
import com.paos.notes.data.NotesRepository
import com.paos.protocol.AapClient
import com.paos.protocol.AapErrorType
import com.paos.protocol.CallerContext
import com.paos.protocol.InMemoryAapTransport
import kotlinx.coroutines.runBlocking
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
