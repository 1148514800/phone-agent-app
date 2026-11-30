package com.paos.test.fixtures

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import com.paos.protocol.AapCodec
import com.paos.protocol.AapConstants
import com.paos.transport.binder.BinderConstants
import com.paos.transport.binder.IAapService
import com.paos.transport.binder.IdentityVerificationResult
import com.paos.transport.binder.PackageIdentityVerifier
import kotlinx.serialization.json.jsonPrimitive

/**
 * Test fixture returning deliberate protocol violations over real Binder IPC
 * (wrong response ID, wrong toolName, both result+error, oversized >64 KiB, broken JSON)
 * so E2E tests verify PhoneGateway rejects them with structured errors and never crashes.
 */
class MalformedBinderFixtureService : Service() {

    private val binder = object : IAapService.Stub() {
        override fun execute(requestJson: String?, grantedPermissions: Array<out String>?): String {
            val verify = PackageIdentityVerifier.verifyCallingGateway(
                context = applicationContext,
                callingUid = Binder.getCallingUid(),
                pinnedCertSha256 = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
            )
            if (verify !is IdentityVerificationResult.Verified) {
                return """{"jsonrpc":"2.0","id":null,"error":{"code":-32003,"message":"denied","data":{"errorType":"PERMISSION_DENIED","retryable":false}}}"""
            }

            val req = AapCodec.parseRequest(requestJson.orEmpty()).getOrNull()
                ?: return "{broken-json"
            val idStr = req.id.toString()

            return when (req.method) {
                AapConstants.METHOD_APP_DESCRIBE ->
                    """{"jsonrpc":"2.0","id":$idStr,"result":{"protocolVersion":"0.1","appId":"paos.test.malformed","appName":"Malformed Fixture","appVersion":"0.1.1","supportedProtocolVersions":["0.1"],"capabilities":{"tools":true,"idempotentWrites":true,"maxPayloadBytes":65536}}}"""
                AapConstants.METHOD_TOOLS_LIST ->
                    """{"jsonrpc":"2.0","id":$idStr,"result":{"protocolVersion":"0.1","appId":"paos.test.malformed","tools":[""" +
                        toolSpec("malformed.wrong_id") + "," +
                        toolSpec("malformed.wrong_tool") + "," +
                        toolSpec("malformed.both_result_error") + "," +
                        toolSpec("malformed.oversized") + "," +
                        toolSpec("malformed.broken_json") +
                        """]}}"""
                AapConstants.METHOD_TOOLS_CALL -> {
                    val toolName = req.params["name"]?.jsonPrimitive?.content.orEmpty()
                    when (toolName) {
                        "malformed.wrong_id" ->
                            """{"jsonrpc":"2.0","id":"completely-wrong-id","result":{"protocolVersion":"0.1","toolName":"malformed.wrong_id","output":{"ok":true},"replayed":false}}"""
                        "malformed.wrong_tool" ->
                            """{"jsonrpc":"2.0","id":$idStr,"result":{"protocolVersion":"0.1","toolName":"other.tool","output":{"ok":true},"replayed":false}}"""
                        "malformed.both_result_error" ->
                            """{"jsonrpc":"2.0","id":$idStr,"result":{"protocolVersion":"0.1","toolName":"malformed.both_result_error","output":{}},"error":{"code":-32007,"message":"bad","data":{"errorType":"EXECUTION_FAILED","retryable":false}}}"""
                        "malformed.oversized" ->
                            """{"jsonrpc":"2.0","id":$idStr,"result":{"protocolVersion":"0.1","toolName":"malformed.oversized","output":{"blob":"${"A".repeat(70_000)}"},"replayed":false}}"""
                        else -> "{not-valid-json-at-all"
                    }
                }
                else -> "{invalid"
            }
        }
    }

    private fun toolSpec(name: String): String =
        """{"name":"$name","description":"Fixture $name","inputSchema":{"type":"object","additionalProperties":false},"outputSchema":{"type":"object"},"requiredPermissions":[],"sideEffect":"read_only","idempotency":{"required":false,"scope":"none"}}"""

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == BinderConstants.ACTION_AAP_SERVICE) binder else null
}
