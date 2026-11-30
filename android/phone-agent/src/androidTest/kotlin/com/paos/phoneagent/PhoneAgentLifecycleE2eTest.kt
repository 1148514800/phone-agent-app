package com.paos.phoneagent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Targeted cross-process lifecycle & security E2E tests invoked by the acceptance harness:
 * - Untrusted decoy service rejection (Criterion G)
 * - Missing/uninstalled Notes APP handling without crash (Criterion I)
 * - Cross-process persistence after am force-stop & manual Notes creation (Criteria C, D, E)
 */
@RunWith(AndroidJUnit4::class)
class PhoneAgentLifecycleE2eTest {

    private fun createGateway(): PhoneGateway {
        val context: Context = ApplicationProvider.getApplicationContext()
        val pinnedCert = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
        return PhoneGateway(
            discovery = AndroidPackageEndpointDiscovery(context, pinnedCertSha256 = pinnedCert),
            permissionStore = InMemoryPermissionStore(),
            historyStore = InMemoryCallHistoryStore(),
            gatewayCallerId = "android:pkg=${context.packageName}"
        )
    }

    @Test
    fun untrustedDecoyServiceIsRejectedDuringDiscovery() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            assertTrue("Untrusted package must never appear in trusted apps", apps.none { it.packageName == "com.paos.untrusted.caller" })
            val rejected = gateway.rejectedEndpoints.value
            assertTrue(
                "Expected com.paos.untrusted.caller in rejectedEndpoints, got $rejected",
                rejected.any { it.packageName == "com.paos.untrusted.caller" }
            )
        } finally {
            gateway.shutdown()
        }
    }

    @Test
    fun missingNotesAppReturnsAppUnavailableWithoutCrash() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            assertTrue("Expected paos.notes absent when uninstalled", apps.none { it.appId == "paos.notes" })

            val res = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 10) }
            )
            assertTrue(res.envelope.isError)
            assertEquals(AapErrorType.APP_UNAVAILABLE.name, res.envelope.error?.data?.errorType)
        } finally {
            gateway.shutdown()
        }
    }

    @Test
    fun createPersistentMarkerNoteOverBinder() = runBlocking {
        val markerTitle = InstrumentationRegistry.getArguments().getString("markerTitle")
            ?: "PAOS Restart Marker Note"
        val markerContent = InstrumentationRegistry.getArguments().getString("markerContent")
            ?: "Must survive Notes and Phone Agent process restarts."

        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            assertTrue(apps.any { it.appId == "paos.notes" })
            gateway.permissionStore.grant("paos.notes", "notes.write")

            val res = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", markerTitle)
                    put("content", markerContent)
                },
                idempotencyKey = "persist-${UUID.randomUUID().toString().take(12)}"
            )
            assertTrue("Failed to create marker note: ${res.rawResponseJson}", res.envelope.isSuccess)
        } finally {
            gateway.shutdown()
        }
    }

    @Test
    fun verifyExpectedNoteVisibleOverBinderAfterRestart() = runBlocking {
        val expectedTitle = InstrumentationRegistry.getArguments().getString("expectedTitle")
            ?: "PAOS Restart Marker Note"
        val expectedContent = InstrumentationRegistry.getArguments().getString("expectedContent")

        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            assertTrue("Expected paos.notes discovered", apps.any { it.appId == "paos.notes" })
            gateway.permissionStore.grant("paos.notes", "notes.read")

            val listRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 50); put("offset", 0) }
            )
            assertTrue("notes.list failed: ${listRes.rawResponseJson}", listRes.envelope.isSuccess)
            val items = listRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
            val match = items.firstOrNull {
                it.jsonObject["title"]!!.jsonPrimitive.content == expectedTitle
            }?.jsonObject
            assertNotNull("Expected note titled '$expectedTitle' in notes.list ($items)", match)

            val noteId = match!!["noteId"]!!.jsonPrimitive.content
            val getRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.get",
                arguments = buildJsonObject { put("noteId", noteId) }
            )
            assertTrue("notes.get failed: ${getRes.rawResponseJson}", getRes.envelope.isSuccess)
            val got = getRes.envelope.result!!["output"]!!.jsonObject
            assertEquals(expectedTitle, got["title"]!!.jsonPrimitive.content)
            if (expectedContent != null) {
                assertEquals(expectedContent, got["content"]!!.jsonPrimitive.content)
            }
        } finally {
            gateway.shutdown()
        }
    }
}
