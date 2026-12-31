package com.paos.model.openai

import com.paos.agent.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The transport must not contact even a test server. Image bytes here are just a wire marker. */
class ReceiptImagePayloadTest {
    private val config = ModelProviderConfig("synthetic", "https://example.invalid", "test")
    private val provider = OpenAiCompatibleModelProvider(config, { error("Unexpected credentials") })
    private fun request() = ModelRequest(
        listOf(ModelMessage(ChatRole.USER, "extract")), emptyList(),
        image = SingleUseJpeg(byteArrayOf(-1, -40, 1, 2, -1, -39)),
        cloudSendRecheck = { null }
    )

    @Test fun imageIsSingleUseAndNeverPartOfMessageHistory() {
        val req = request()
        val body = provider.buildChatCompletionsPayload(req)
        val content = Json.parseToJsonElement(body).jsonObject.getValue("messages")
            .jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals(2, content.size)
        assertEquals("extract", content[0].jsonObject.getValue("text").jsonPrimitive.content)
        val encoded = content[1].jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content
        assertTrue(encoded.startsWith("data:image/jpeg;base64,"))
        assertFalse(req.toString().contains(encoded.substringAfter(",")))
        assertFalse(req.messages.single().toString().contains(encoded.substringAfter(",")))
        assertTrue(runCatching { provider.buildChatCompletionsPayload(req.copy()) }.isFailure)
    }

    @Test fun malformedScopeNoPermitToolsHistoryAndStreamingBlocked() = runBlocking {
        val req = request()
        assertTrue(provider.complete(req) is ModelResult.Failure)
        assertTrue(runCatching { provider.buildChatCompletionsPayload(req, stream = true) }.isFailure)
        listOf(
            req.copy(messages = req.messages + ModelMessage(ChatRole.USER, "private")),
            req.copy(messages = listOf(ModelMessage(ChatRole.TOOL, "fake"))),
            req.copy(tools = listOf(ModelToolDefinition("write", "write", JsonObject(emptyMap())))),
            req.copy(cloudSendRecheck = null)
        ).forEach { bad -> assertTrue(runCatching { provider.buildChatCompletionsPayload(bad) }.isFailure) }
        assertTrue(runCatching { SingleUseJpeg(byteArrayOf(0, 1)) }.isFailure)
        assertTrue(runCatching { SingleUseJpeg(ByteArray(2 * 1024 * 1024 + 1)) }.isFailure)
    }

    @Test fun revokedProviderCannotRegainAuthorityOrReadCredentials() = runBlocking {
        val policy = DefaultModelRoutingPolicy(initialCloudProviderFingerprint = config.computeFingerprint())
        val origin = ModelRequestOrigin.FOREGROUND_CHAT
        val task = policy.createTaskAuthorization(origin = origin)
        policy.update(privacyRequiresLocalOnly = true)
        policy.update(privacyRequiresLocalOnly = false)
        assertTrue(provider.completeWithPermit(request(), task, origin, policy) is ModelResult.Failure)
        assertEquals(0, policy.activePermitCount())
    }

    @Test fun revocationAtNetworkBoundaryStopsTransmissionAndReleasesPermit() = runBlocking {
        val policy = DefaultModelRoutingPolicy(initialCloudProviderFingerprint = config.computeFingerprint())
        val sdk = OpenAiCompatibleModelProvider(config, { "synthetic" }, routingPolicy = policy)
        val origin = ModelRequestOrigin.FOREGROUND_CHAT
        val task = policy.createTaskAuthorization(origin = origin)
        var checked = 0
        val req = request().copy(cloudSendRecheck = { checked++; "revoked" })
        val result = sdk.completeWithPermit(req, task, origin, policy)
        assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (result as ModelResult.Failure).error.type)
        assertEquals(1, checked)
        assertEquals(0, policy.activePermitCount())
    }
}
