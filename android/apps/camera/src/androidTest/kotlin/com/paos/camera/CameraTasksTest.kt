package com.paos.camera

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.paos.camera.agent.CameraTasks
import com.paos.camera.agent.Phase
import com.paos.camera.agent.CommandStatus
import com.paos.camera.ai.AiAnalysisStatus
import com.paos.camera.model.CapturedPhotoInfo
import com.paos.protocol.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class CameraTasksTest {
    @Test fun queueRestartRaceAndExpiry(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val name = "test-" + UUID.randomUUID()
        var time = 1000L
        val owner = "test-caller"
        fun request(key: String, id: String? = null): ToolExecutionContext {
            val args = buildJsonObject { if (id == null) put("intent", "private night") else put("taskId", id) }
            return ToolExecutionContext(CallerContext(owner, setOf("camera.write")),
                if (id == null) "camera.prepare" else "camera.cancel_task", args, key, CanonicalJson.sha256Hex(args))
        }
        fun analyze(key: String, id: String) = request(key, id).copy(toolName = "camera.analyze_scene")
        suspend fun CameraTasks.status(id: String) = result(id, owner).getValue("commands")
            .jsonArray.single().jsonObject.getValue("commandStatus").jsonPrimitive.content
        val photo = CapturedPhotoInfo("private-uri", "saved.jpg", 64, 48, 0, "0", "2026-01-01T00:00:00Z")
        fun ToolExecutionOutcome.id() = output.getValue("taskId").jsonPrimitive.content
        try {
            val first = CameraTasks(app, name) { time }.use { store ->
                val writes = List(5) { async { store.write(request("one")) } }.awaitAll()
                assertEquals(1, writes.count { !it.replayed })
                val id = writes.first().id()
                val cmd = analyze("analyze", id)
                val receipt = store.write(cmd, "instance")
                assertEquals(receipt.output, store.write(cmd, "instance").output)
                val queued = store.pending(id)!!
                assertNull(store.advance(queued, CommandStatus.EXECUTING, "s0"))
                store.claim { it.id == id && it.intent == "private night" }
                val waiting = store.advance(queued, CommandStatus.WAITING_AUTHORIZATION, "s0")!!
                assertNull(store.advance(waiting, CommandStatus.EXECUTING, "s1"))
                assertNull(store.advance(queued, CommandStatus.EXECUTING, "s0"))
                store.transition(id, Phase.ANALYZING)
                store.write(request("two"))
                assertEquals(id, store.next()!!.id)
                assertEquals(Phase.ANALYZING, store.next()!!.phase)
                id
            }
            CameraTasks(app, name) { time }.use { store ->
                assertEquals(Phase.WAITING_ANALYSIS, store.next()!!.phase)
                assertEquals("CANCELLED", store.status(first))
                assertEquals(first, store.write(request("one")).id())
                assertTrue(runCatching { store.result(first, "other") }.exceptionOrNull() is AapException)
                store.write(request("cancel", first))
                store.transition(first, Phase.COMPLETED, photo, AiAnalysisStatus.APPLIED)
                assertEquals(JsonPrimitive("CANCELLED"), store.result(first, owner)["status"])
                val second = store.next()!!.id
                assertNotEquals(first, second)
                store.claim { true }
                store.transition(second, Phase.WAITING_CAPTURE)
                store.transition(second, Phase.COMPLETED, photo, AiAnalysisStatus.PARTIAL, true)
                val result = store.result(second, owner)
                assertEquals(JsonPrimitive("PARTIAL"), result["aiStatus"])
                assertFalse("iso" in result || "shutterNs" in result || result.toString().contains("private"))
                val failed = store.write(request("failed")).id()
                store.claim { true }
                store.transition(failed, Phase.FAILED)
                assertEquals(JsonPrimitive("FAILED"), store.result(failed, owner)["status"])
                val visionArgs = buildJsonObject { put("goal","READ"); put("intent","private") }
                val vision = request("read").copy(toolName = "camera.prepare_vision", arguments = visionArgs,
                    canonicalArgsHash = CanonicalJson.sha256Hex(visionArgs))
                val readId = store.write(vision, "instance").id()
                assertEquals(readId, store.write(vision, "instance").id())
                assertTrue(runCatching { store.write(analyze("wrong", readId), "instance") }.isFailure)
                assertTrue(runCatching { store.result(readId, owner) }.isFailure)
                val expired = store.write(request("expiry")).id()
                store.write(analyze("late", expired), "instance")
                store.claim(expired) { true }
                val running = store.advance(store.pending(expired)!!, CommandStatus.EXECUTING, "s2")!!
                val verifying = store.advance(running, CommandStatus.VERIFYING, "s2")!!
                time += 1800000L
                assertNull(store.advance(verifying, CommandStatus.APPLIED, "s2"))
                assertEquals("EXPIRED", store.status(expired))
                assertNull(store.next())
                val visionExpired = store.visionResult(readId, owner)
                assertEquals(JsonPrimitive("EXPIRED"), visionExpired["status"])
                assertFalse("answer" in visionExpired || "intent" in visionExpired)
                assertEquals(JsonPrimitive("EXPIRED"), store.result(expired, owner)["status"])
            }
        } finally {
            app.deleteDatabase(name)
        }
    }
}
