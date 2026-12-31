package com.paos.phoneagent.receipt

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelResult
import com.paos.agent.core.TaskAuthorizationHandle
import com.paos.agent.core.receipt.ReceiptDraft
import com.paos.agent.core.receipt.ReceiptParser
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.PhoneAgentApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/** A disclosure challenge bound before prompting. One manual decision, no automatic grants or reuse. */
internal class ReceiptVision private constructor(
    private val app: PhoneAgentApplication,
    image: ReceiptImage,
    private val config: ModelProviderConfig,
    private val auth: TaskAuthorizationHandle,
    private val epoch: Long
) {
    val providerName = config.providerName
    val endpointHost = config.hostLabel()
    val modelId = config.modelId
    val fingerprint = config.computeFingerprint()
    private val selection = AtomicReference<ReceiptImage?>(image)

    companion object {
        fun prepare(app: PhoneAgentApplication, image: ReceiptImage): ReceiptVision? {
            val state = app.modelConfigStore.state.value
            val config = state.config ?: return null
            if (!state.isReady || !config.normalizedBaseUrl().startsWith("https://")) return null
            val auth = app.modelRoutingPolicy.createTaskAuthorization(
                taskRunId = image.source.ref, origin = ModelRequestOrigin.FOREGROUND_CHAT
            )
            return ReceiptVision(app, image, config, auth, app.autonomousGrantLedger.epoch)
                .takeIf { it.current() }
        }
    }

    fun current(): Boolean {
        val state = app.modelConfigStore.state.value
        val snapshot = app.modelRoutingPolicy.currentSnapshot()
        return state.isReady && state.config == config && state.credentialRevision == auth.context.boundCredentialRevision &&
            snapshot.revision == auth.context.createdPolicyRevision &&
            auth.evaluateAgainst(snapshot, ModelRequestOrigin.FOREGROUND_CHAT, fingerprint).allowed &&
            app.autonomousGrantLedger.runDenialReason(epoch) == null
    }

    /** Invoked only by the allow-once button. live must also check the foreground and selection identity. */
    suspend fun recognizeOnce(live: () -> Boolean): ReceiptDraft? = withContext(Dispatchers.IO) {
        val image = selection.getAndSet(null) ?: return@withContext null
        if (!live() || !current() || !image.current(app)) return@withContext null
        val provider = app.modelConfigStore.buildProvider(
            expectedRevision = auth.context.createdPolicyRevision, taskAuthorization = auth
        )?.takeIf { it.providerFingerprint == fingerprint } ?: return@withContext null
        val jpeg = image.jpeg() ?: return@withContext null
        val result = provider.complete(ModelRequest(
            messages = listOf(ModelMessage(ChatRole.USER, ReceiptParser.prompt)),
            tools = emptyList(), image = jpeg,
            cloudSendRecheck = {
                // The transport rechecks before opening the stream and again immediately before writing.
                if (live() && current() && image.source.digest(app) == image.digest && live() && current()) null
                else "RECEIPT_AUTHORIZATION_CHANGED"
            }
        )) as? ModelResult.Success ?: return@withContext null
        if (result.toolCalls.isNotEmpty() || result.finishReason != "stop" ||
            !image.current(app) || !live() || !current()) return@withContext null
        ReceiptParser.parse(result.assistantText ?: return@withContext null, image.source.ref, image.digest)
    }
}
