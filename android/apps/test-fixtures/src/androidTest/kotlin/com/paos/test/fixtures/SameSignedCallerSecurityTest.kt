package com.paos.test.fixtures

import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.protocol.AapCodec
import com.paos.protocol.AapErrorType
import com.paos.protocol.CallerContext
import com.paos.transport.binder.BinderAapTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Supplementary Acceptance #4:
 * This APK (`com.paos.test.fixtures`) is signed with the EXACT SAME first-party certificate
 * as `com.paos.phoneagent` and `com.paos.notes`, and Android grants it `BIND_AGENT_APP`.
 *
 * Proves that a same-signed non-Gateway app CANNOT bypass Phone Gateway's trust boundary:
 * `NotesAgentService` inspects `Binder.getCallingUid()` + package allowlist (`com.paos.phoneagent`)
 * on every IPC call and rejects this caller with PERMISSION_DENIED.
 */
@RunWith(AndroidJUnit4::class)
class SameSignedCallerSecurityTest {

    @Test
    fun sameSignedNonGatewayAppIsRejectedByNotesAgentService() = reject("notes", "Notes", "create")

    @Test
    fun sameSignedNonGatewayAppIsRejectedByCameraAgentService() = reject("camera", "Camera", "prepare")

    @Test
    fun sameSignedNonGatewayAppIsRejectedByGalleryAgentService() = reject("gallery", "Gallery", "prepare_vision")

    @Test
    fun sameSignedNonGatewayAppIsRejectedByAlarmAgentService() = reject("alarm", "Alarm", "create")

    private fun reject(app: String, service: String, action: String) = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val transport = BinderAapTransport(
            context = context,
            componentName = ComponentName("com.paos.$app", "com.paos.$app.agent.${service}AgentService"),
            pinnedCertSha256 = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
        )
        try {
            val req = AapCodec.buildRequestJson(
                id = "same-signed-attack-1",
                method = "tools/call",
                params = buildJsonObject {
                    put("protocolVersion", "0.1")
                    put("name", "$app.$action")
                    put("idempotencyKey", "attack-idem-0001")
                    put("arguments", buildJsonObject {
                        when (app) {
                            "camera" -> put("intent", "test")
                            "gallery" -> {
                                put("intent", "test")
                                put("goal", "DESCRIBE")
                            }
                            else -> {
                                put("title", "Bypass Attempt")
                                put("content", "Should be rejected even with same signing key")
                            }
                        }
                    })
                }
            )
            // Self-declared grants cannot replace the verified Gateway package identity.
            val rawResp = transport.sendRaw(
                requestJson = req,
                caller = CallerContext(
                    callerId = "forged-gateway",
                    grantedPermissions = setOf("$app.write", "$app.read")
                )
            )
            val env = AapCodec.parseResponse(rawResp)
            assertTrue("Expected error response, got $rawResp", env.isError)
            assertEquals(
                "Same-signed non-Gateway caller must receive PERMISSION_DENIED",
                AapErrorType.PERMISSION_DENIED.name,
                env.error?.data?.errorType
            )
        } finally {
            transport.disconnect()
        }
    }
}
