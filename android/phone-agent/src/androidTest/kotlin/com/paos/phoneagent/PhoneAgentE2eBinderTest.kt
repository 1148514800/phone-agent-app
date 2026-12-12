package com.paos.phoneagent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.InMemoryAppIdentityRegistryStore
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import com.paos.protocol.AapCodec
import com.paos.protocol.AapConformanceRunner
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * End-to-end cross-APK Binder IPC tests running inside com.paos.phoneagent
 * against the independently installed com.paos.notes APK.
 */
@RunWith(AndroidJUnit4::class)
class PhoneAgentE2eBinderTest {

    private fun createGateway(): PhoneGateway {
        val context: Context = ApplicationProvider.getApplicationContext()
        val pinnedCert = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
        return PhoneGateway(
            discovery = AndroidPackageEndpointDiscovery(context, pinnedCertSha256 = pinnedCert),
            permissionStore = InMemoryPermissionStore(),
            historyStore = InMemoryCallHistoryStore(),
            identityRegistryStore = InMemoryAppIdentityRegistryStore(),
            gatewayCallerId = "android:pkg=${context.packageName}"
        )
    }

    @Test
    fun endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder() = runBlocking {
        val gateway = createGateway()
        try {
            // B. Discover real Notes APP over PackageManager + Binder
            val apps = gateway.rescanApps()
            val notesApp = apps.firstOrNull { it.appId == "paos.notes" }
            assertNotNull("Expected paos.notes to be discovered (installed?)", notesApp)
            assertEquals(AppConnectionStatus.CONNECTED, notesApp!!.status)
            assertEquals("com.paos.notes", notesApp.packageName)
            assertEquals("0.1.4", notesApp.appVersion)
            assertEquals(listOf("0.1"), notesApp.supportedProtocolVersions)
            assertEquals(
                setOf("notes.create", "notes.list", "notes.get", "notes.delete"),
                notesApp.tools.map { it.name }.toSet()
            )

            // F. Default deny before user grants permissions
            val deniedWrite = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", "Should Be Denied")
                    put("content", "Unauthorized content")
                },
                idempotencyKey = "e2e-deny-${UUID.randomUUID().toString().take(8)}"
            )
            assertTrue(deniedWrite.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, deniedWrite.envelope.error?.data?.errorType)

            // C. Grant notes.write & notes.read bound to TrustedAppIdentity
            gateway.permissionStore.grant(notesApp.identity, "notes.write")
            gateway.permissionStore.grant(notesApp.identity, "notes.read")

            val beforeList = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 50); put("offset", 0) }
            )
            assertTrue("notes.list failed: ${beforeList.rawResponseJson}", beforeList.envelope.isSuccess)
            val countBefore = beforeList.envelope.result!!["output"]!!.jsonObject["totalCount"]!!.jsonPrimitive.int

            val idemKey = "e2e-create-${UUID.randomUUID().toString().take(12)}"
            val title = "E2E Binder Note ${idemKey.takeLast(6)}"
            val content = "Persisted across processes via AAP v0.1 Binder IPC"

            val create1 = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", title)
                    put("content", content)
                },
                idempotencyKey = idemKey
            )
            assertTrue("notes.create failed: ${create1.rawResponseJson}", create1.envelope.isSuccess)
            val create1Result = create1.envelope.result!!
            assertFalse(create1Result["replayed"]!!.jsonPrimitive.boolean)
            val createdNoteId = create1Result["output"]!!.jsonObject["noteId"]!!.jsonPrimitive.content

            // H. Repeat identical idempotencyKey + args -> replayed=true, identical noteId, count +1 only
            val createReplay = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("content", content)
                    put("title", title)
                },
                idempotencyKey = idemKey
            )
            assertTrue(createReplay.envelope.isSuccess)
            assertTrue(createReplay.envelope.result!!["replayed"]!!.jsonPrimitive.boolean)
            assertEquals(
                createdNoteId,
                createReplay.envelope.result!!["output"]!!.jsonObject["noteId"]!!.jsonPrimitive.content
            )

            // H. Reuse same idempotencyKey with different args -> IDEMPOTENCY_CONFLICT
            val createConflict = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", "$title MODIFIED")
                    put("content", content)
                },
                idempotencyKey = idemKey
            )
            assertTrue(createConflict.envelope.isError)
            assertEquals(AapErrorType.IDEMPOTENCY_CONFLICT.name, createConflict.envelope.error?.data?.errorType)

            // Verify count incremented strictly by 1 & notes.get retrieves full body
            val afterList = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 50); put("offset", 0) }
            )
            assertTrue(afterList.envelope.isSuccess)
            val afterOutput = afterList.envelope.result!!["output"]!!.jsonObject
            assertEquals(countBefore + 1, afterOutput["totalCount"]!!.jsonPrimitive.int)

            val getNote = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.get",
                arguments = buildJsonObject { put("noteId", createdNoteId) }
            )
            assertTrue(getNote.envelope.isSuccess)
            val getOutput = getNote.envelope.result!!["output"]!!.jsonObject
            assertEquals(title, getOutput["title"]!!.jsonPrimitive.content)
            assertEquals(content, getOutput["content"]!!.jsonPrimitive.content)

            // F + P2. Negative cases: invalid args, exponent integer (1e1), unknown tool, unsupported protocol version
            val invalidArgs = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 500) }
            )
            assertEquals(AapErrorType.INVALID_ARGUMENTS.name, invalidArgs.envelope.error?.data?.errorType)

            val exponentIntArgs = AapCodec.json.parseToJsonElement("""{"limit": 1e1}""").jsonObject
            val exponentRejected = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = exponentIntArgs
            )
            assertTrue("Exponent 1e1 must be rejected, never silently defaulted", exponentRejected.envelope.isError)
            assertEquals(AapErrorType.INVALID_ARGUMENTS.name, exponentRejected.envelope.error?.data?.errorType)

            val unknownTool = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.delete_all",
                arguments = buildJsonObject {}
            )
            assertEquals(AapErrorType.TOOL_NOT_FOUND.name, unknownTool.envelope.error?.data?.errorType)

            val badVersion = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 5) },
                protocolVersion = "9.9"
            )
            assertEquals(AapErrorType.UNSUPPORTED_PROTOCOL_VERSION.name, badVersion.envelope.error?.data?.errorType)

            // F. Revoke permissions -> rejected again & DB unchanged
            gateway.permissionStore.revokeAll(notesApp.identity)
            val afterRevoke = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 5) }
            )
            assertEquals(AapErrorType.PERMISSION_DENIED.name, afterRevoke.envelope.error?.data?.errorType)
        } finally {
            gateway.shutdown()
        }
    }

    @Test
    fun conformanceVectorsMatchOverRealBinderTransport() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val pinnedCert = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
        val adapter = BinderConformanceAdapter(context, pinnedCert)
        try {
            val testContext: Context = InstrumentationRegistry.getInstrumentation().context
            val runTag = UUID.randomUUID().toString().take(8)
            val rawVectors = testContext.assets.open("aap-v0.1-vectors.json").bufferedReader().use { it.readText() }
                .replace("cv-idem-create-01", "cv-binder-$runTag")

            val results = AapConformanceRunner.runSuite(rawVectors, adapter)
            assertTrue(results.isNotEmpty())
            val failures = results.filterNot { it.passed }
            assertEquals("Binder conformance failures: $failures", emptyList<Any>(), failures)
        } finally {
            adapter.disconnect()
        }
    }
}
