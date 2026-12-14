package com.paos.todo

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.protocol.AapClient
import com.paos.protocol.AapErrorType
import com.paos.protocol.CallerContext
import com.paos.protocol.DataClassification
import com.paos.protocol.InMemoryAapTransport
import com.paos.todo.agent.TodoToolsFactory
import com.paos.todo.data.TodoDatabase
import com.paos.todo.data.TodoRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TodoRoomAndToolsTest {

    private lateinit var db: TodoDatabase
    private lateinit var repo: TodoRepository

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = TodoDatabase.createInMemory(ctx)
        repo = TodoRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun roomTransactionsFilteringSortingAndIdempotencyWorkEndToEnd() = runBlocking {
        val dispatcher = TodoToolsFactory.createDispatcher(repo)
        val client = AapClient(InMemoryAapTransport(dispatcher))
        val fullCaller = CallerContext("android:pkg=com.paos.phoneagent", setOf("todo.read", "todo.write"))

        // 1. Verify tools/list metadata and strict DataClassification declarations
        val listToolsEnv = client.listTools(fullCaller, expectedAppId = "paos.todo")
        assertTrue(listToolsEnv.isSuccess)
        val tools = client.decodeToolsList(listToolsEnv).tools.associateBy { it.name }
        assertEquals(setOf("todo.create", "todo.list", "todo.get", "todo.complete", "todo.delete"), tools.keys)
        assertEquals(listOf("todo.delete"), tools.getValue("todo.delete").requiredPermissions)
        assertEquals(DataClassification.METADATA, tools["todo.create"]!!.outputDataClassification)
        assertEquals(DataClassification.METADATA, tools["todo.complete"]!!.outputDataClassification)
        assertEquals(DataClassification.PRIVATE_CONTENT, tools["todo.list"]!!.outputDataClassification)
        assertEquals(DataClassification.PRIVATE_CONTENT, tools["todo.get"]!!.outputDataClassification)

        // 2. Manual create + Agent create with idempotency
        val manual = repo.createTodoManual("Manual Low Task", "Low desc", priority = "low", dueDate = "2026-12-10")
        assertNotNull(manual.todoId)

        val createArgs = buildJsonObject {
            put("title", "Agent High Task")
            put("description", "Ship Phase 2 Todo")
            put("priority", "high")
            put("dueDate", "2026-12-01")
        }
        val create1 = client.callTool(fullCaller, "todo.create", createArgs, idempotencyKey = "todo-idem-001")
        assertTrue(create1.isSuccess)
        val createdId = create1.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content
        assertFalse(create1.result!!["replayed"]!!.jsonPrimitive.boolean)
        // Minimal receipt: must NOT echo description/title
        assertFalse(create1.result!!["output"]!!.jsonObject.containsKey("description"))
        assertFalse(create1.result!!["output"]!!.jsonObject.containsKey("title"))

        // 3. Same idempotencyKey + same args -> REPLAYED, same todoId, zero duplicates
        val createReplay = client.callTool(fullCaller, "todo.create", createArgs, idempotencyKey = "todo-idem-001")
        assertTrue(createReplay.isSuccess)
        assertTrue(createReplay.result!!["replayed"]!!.jsonPrimitive.boolean)
        assertEquals(createdId, createReplay.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content)

        // 4. Same idempotencyKey + different args -> IDEMPOTENCY_CONFLICT
        val createConflict = client.callTool(
            fullCaller,
            "todo.create",
            buildJsonObject { put("title", "Different Task") },
            idempotencyKey = "todo-idem-001"
        )
        assertTrue(createConflict.isError)
        assertEquals(AapErrorType.IDEMPOTENCY_CONFLICT.name, createConflict.error?.data?.errorType)

        // 5. Invalid dueDate rejected
        val badDate = client.callTool(
            fullCaller,
            "todo.create",
            buildJsonObject { put("title", "Bad Date"); put("dueDate", "2026-02-30") },
            idempotencyKey = "todo-idem-bad-date"
        )
        assertTrue(badDate.isError)
        assertEquals(AapErrorType.INVALID_ARGUMENTS.name, badDate.error?.data?.errorType)

        // 6. List with deterministic ordering (high before low), filtering, and pagination
        val listAll = client.callTool(fullCaller, "todo.list", buildJsonObject { put("status", "all"); put("limit", 10); put("offset", 0) })
        assertTrue(listAll.isSuccess)
        val allOut = listAll.result!!["output"]!!.jsonObject
        val items = allOut["items"]!!.jsonArray
        assertEquals(2, items.size)
        assertEquals("Agent High Task", items[0].jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals("Manual Low Task", items[1].jsonObject["title"]!!.jsonPrimitive.content)

        val listHigh = client.callTool(fullCaller, "todo.list", buildJsonObject { put("priority", "high"); put("dueDate", "2026-12-01") })
        assertTrue(listHigh.isSuccess)
        val high = listHigh.result!!["output"]!!.jsonObject
        assertEquals(1, high.getValue("items").jsonArray.size)
        assertEquals(1, high.getValue("totalCount").jsonPrimitive.int)
        assertEquals(2, high.getValue("pendingCount").jsonPrimitive.int)
        assertEquals(0, high.getValue("completedCount").jsonPrimitive.int)

        // Pagination check
        val page1 = client.callTool(fullCaller, "todo.list", buildJsonObject { put("limit", 1); put("offset", 0) })
        assertTrue(page1.result!!["output"]!!.jsonObject["hasMore"]!!.jsonPrimitive.boolean)
        assertEquals(1, page1.result!!["output"]!!.jsonObject["nextOffset"]!!.jsonPrimitive.int)

        // 7. todo.get returns full details
        val got = client.callTool(fullCaller, "todo.get", buildJsonObject { put("todoId", createdId) })
        assertTrue(got.isSuccess)
        assertEquals("Ship Phase 2 Todo", got.result!!["output"]!!.jsonObject["description"]!!.jsonPrimitive.content)

        // 8. todo.complete marks completed + same-key replay + second completion reports alreadyCompleted=true
        val comp1 = client.callTool(fullCaller, "todo.complete", buildJsonObject { put("todoId", createdId) }, idempotencyKey = "todo-comp-001")
        assertTrue(comp1.isSuccess)
        assertEquals("completed", comp1.result!!["output"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(comp1.result!!["output"]!!.jsonObject["alreadyCompleted"]!!.jsonPrimitive.boolean)
        val firstCompletedAt = comp1.result!!["output"]!!.jsonObject["completedAt"]!!.jsonPrimitive.content

        val compReplay = client.callTool(fullCaller, "todo.complete", buildJsonObject { put("todoId", createdId) }, idempotencyKey = "todo-comp-001")
        assertTrue(compReplay.result!!["replayed"]!!.jsonPrimitive.boolean)

        // New key completing already-completed todo -> returns alreadyCompleted=true without mutating completedAt!
        val compAgain = client.callTool(fullCaller, "todo.complete", buildJsonObject { put("todoId", createdId) }, idempotencyKey = "todo-comp-002")
        assertTrue(compAgain.isSuccess)
        assertTrue(compAgain.result!!["output"]!!.jsonObject["alreadyCompleted"]!!.jsonPrimitive.boolean)
        assertEquals(firstCompletedAt, compAgain.result!!["output"]!!.jsonObject["completedAt"]!!.jsonPrimitive.content)

        // Filter completed vs pending
        val listCompleted = client.callTool(fullCaller, "todo.list", buildJsonObject { put("status", "completed") })
        assertEquals(1, listCompleted.result!!["output"]!!.jsonObject["items"]!!.jsonArray.size)
        val listPending = client.callTool(fullCaller, "todo.list", buildJsonObject { put("status", "pending") })
        assertEquals(1, listPending.result!!["output"]!!.jsonObject["items"]!!.jsonArray.size)
    }

    @Test
    fun concurrentManualAndAgentCompletionNeverOverwritesCompletedAt() = runBlocking {
        val created = repo.createTodoManual(title = "Race Condition Guard Task")
        val (manualRes, agentRes) = withContext(Dispatchers.IO) {
            val m = async { repo.completeTodoManual(created.todoId) }
            val a = async {
                repo.completeTodoIdempotent(
                    callerId = "android:pkg=com.paos.phoneagent",
                    toolName = "todo.complete",
                    idempotencyKey = "idem-race-complete-1",
                    canonicalArgsHash = "hash-race-1",
                    todoId = created.todoId
                )
            }
            m.await() to a.await()
        }

        val persisted = repo.getTodo(created.todoId)!!
        assertEquals("completed", persisted.status)
        assertNotNull(persisted.completedAtIso)

        val persistedTs = persisted.completedAtIso!!
        // Follow-up manual completion MUST preserve exact original completedAtIso
        kotlinx.coroutines.delay(25L)
        val secondManual = repo.completeTodoManual(created.todoId)
        assertEquals(persistedTs, secondManual.completedAtIso)
        assertEquals(persistedTs, repo.getTodo(created.todoId)!!.completedAtIso)

        // Follow-up agent completion with a NEW idempotency key MUST return alreadyCompleted=true and preserve completedAtIso
        val secondAgent = repo.completeTodoIdempotent(
            callerId = "android:pkg=com.paos.phoneagent",
            toolName = "todo.complete",
            idempotencyKey = "idem-race-complete-2",
            canonicalArgsHash = "hash-race-2",
            todoId = created.todoId
        )
        assertEquals(true, secondAgent.output["alreadyCompleted"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(persistedTs, secondAgent.output["completedAt"]!!.jsonPrimitive.content)
        assertEquals(persistedTs, repo.getTodo(created.todoId)!!.completedAtIso)
        // Both initial winners saw a consistent completedAt timestamp
        assertEquals(persistedTs, manualRes.completedAtIso)
        assertEquals(persistedTs, agentRes.output["completedAt"]!!.jsonPrimitive.content)
    }
}
