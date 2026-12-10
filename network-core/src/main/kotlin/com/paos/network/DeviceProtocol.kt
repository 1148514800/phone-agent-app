package com.paos.network

import com.paos.protocol.AapConstants
import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Device-layer JSON-RPC 2.0 protocol definitions over mTLS HTTPS (Phase 3 & 3.1).
 *
 * Clear separation of concerns:
 * - Device/Network layer handles device authentication (mTLS cert pinning), target app routing,
 *   request correlation, payload bounds, rate limits, and network error semantics.
 * - Unified execution layer (`SecureToolExecutor`) enforces live remote authorization, approval,
 *   cross-caller write serialization, and persistent idempotency.
 * - AAP App layer continues to handle tool schemas, business permissions, side effects, and execution.
 */
object DeviceProtocol {
    const val PROTOCOL_VERSION = AapConstants.PROTOCOL_VERSION
    const val RPC_PATH = "/paos/v0.1/rpc"
    const val MAX_PAYLOAD_BYTES = AapConstants.MAX_PAYLOAD_BYTES // 64 KiB
    const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
    const val DEFAULT_READ_TIMEOUT_MS = 70_000L // Covers up to 60s on-phone approval + 10s tool execution
    const val DEFAULT_DISCOVERY_TIMEOUT_MS = 2_000L
    const val DEFAULT_TOTAL_DISCOVERY_BUDGET_MS = 2_500L
    const val DEFAULT_APPROVAL_TIMEOUT_MS = 60_000L
    const val DEFAULT_EGRESS_PROMPT_TIMEOUT_MS = 30_000L

    const val METHOD_DEVICE_DESCRIBE = "device/describe"
    const val METHOD_DEVICE_APPS_LIST = "device/apps/list"
    const val METHOD_DEVICE_TOOLS_LIST = "device/tools/list"
    const val METHOD_DEVICE_TOOLS_CALL = "device/tools/call"

    val VALID_OPERATION_ID_REGEX = Regex("^[A-Za-z0-9._:/-]{1,128}$")

    fun isValidOperationId(operationId: String?): Boolean =
        !operationId.isNullOrBlank() && VALID_OPERATION_ID_REGEX.matches(operationId)
}

/**
 * Computes a deterministic SHA-256 digest of a tool's security-relevant definition so
 * per-device permissions and remote replay ledgers detect any live schema/classification/side-effect drift.
 */
object ToolDefinitionDigest {
    fun compute(
        sideEffect: SideEffect,
        inputSchema: JsonObject,
        outputSchema: JsonObject,
        outputDataClassification: DataClassification?,
        idempotencyRequired: Boolean
    ): String {
        val canonicalObj = buildJsonObject {
            put("sideEffect", sideEffect.name)
            put("inputSchema", inputSchema)
            put("outputSchema", outputSchema)
            put("outputDataClassification", outputDataClassification?.name ?: "UNDECLARED_PRIVATE")
            put("idempotencyRequired", idempotencyRequired)
        }
        return CanonicalJson.sha256Hex(canonicalObj)
    }

    fun compute(descriptor: ToolDescriptor): String = compute(
        sideEffect = descriptor.sideEffect,
        inputSchema = descriptor.inputSchema,
        outputSchema = descriptor.outputSchema,
        outputDataClassification = descriptor.outputDataClassification,
        idempotencyRequired = descriptor.idempotency.required
    )
}

enum class DeviceErrorType(val code: Int) {
    BUSINESS_REJECTED(-32009),
    DEVICE_NOT_PAIRED(-32010),
    DEVICE_IDENTITY_MISMATCH(-32011),
    DEVICE_PERMISSION_DENIED(-32012),
    CROSS_DEVICE_EGRESS_DENIED(-32013),
    USER_APPROVAL_REJECTED(-32014),
    USER_APPROVAL_EXPIRED(-32015),
    WRITE_PAUSED_PENDING_RESOLUTION(-32016),
    PAYLOAD_TOO_LARGE(-32017),
    RATE_LIMIT_EXCEEDED(-32018),
    SERVER_STOPPED(-32019),
    OUTCOME_UNKNOWN(-32020),
    CLIENT_DISCONNECTED(-32021),
    TOOL_DEFINITION_CHANGED(-32022),
    MANUAL_VERIFICATION_REQUIRED(-32023),
    PROTOCOL_RESPONSE_INVALID(-32024),
    APP_INSTANCE_CHANGED(-32025),
    USER_CANCELLED(-32026),
    EXECUTION_TIMEOUT(-32007),
    UNSUPPORTED_PROTOCOL_VERSION(-32004),
    APP_UNAVAILABLE(-32006),
    TOOL_NOT_FOUND(-32001),
    INVALID_ARGUMENTS(-32602),
    IDEMPOTENCY_CONFLICT(-32005),
    EXECUTION_FAILED(-32008),
    PARSE_ERROR(-32700),
    INVALID_REQUEST(-32600),
    METHOD_NOT_FOUND(-32601);

    companion object {
        fun fromNameOrNull(name: String?): DeviceErrorType? =
            entries.firstOrNull { it.name == name }
    }
}

/**
 * Separates remote business execution status from cross-device return-data egress status (Phase 3.1 Section 2).
 */
@Serializable
enum class EgressStatus {
    ALLOWED,
    DENIED,
    NOT_APPLICABLE
}

@Serializable
data class DeviceDescribeParams(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val claimedDeviceId: String? = null
)

@Serializable
data class DeviceDescribeResult(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val deviceId: String,
    val deviceName: String,
    val deviceType: DeviceType,
    val certSha256: String,
    val capabilities: List<String> = listOf("aap.v0.1", "mtls.pinned"),
    val serverStatus: String = "ONLINE"
)

@Serializable
data class DeviceAppsListParams(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val claimedDeviceId: String? = null
)

@Serializable
data class RemoteAppSummary(
    val appId: String,
    val appName: String,
    val appVersion: String,
    val status: String,
    val toolCount: Int,
    val grantedToolNames: List<String> = emptyList()
)

@Serializable
data class DeviceAppsListResult(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val deviceId: String,
    val apps: List<RemoteAppSummary>
)

@Serializable
data class DeviceToolsListParams(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val appId: String,
    val claimedDeviceId: String? = null
)

@Serializable
data class DeviceToolsListResult(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val deviceId: String,
    val appId: String,
    val appName: String,
    val appVersion: String,
    val tools: List<ToolDescriptor>,
    val grantedToolNames: List<String> = emptyList()
)

@Serializable
data class DeviceToolCallParams(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val appId: String,
    val toolName: String,
    val arguments: JsonObject = JsonObject(emptyMap()),
    /** Mandatory stable logical operation ID for remote write operations. */
    val operationId: String? = null,
    val timeoutMs: Long? = null,
    /** Optional client claim checked strictly against authenticated mTLS deviceId (forged claims rejected). */
    val claimedDeviceId: String? = null
)

@Serializable
data class DeviceToolCallResult(
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION,
    val deviceId: String,
    val appId: String,
    val toolName: String,
    val status: String,
    val executionSucceeded: Boolean = false,
    val output: JsonObject? = null,
    val replayed: Boolean = false,
    val outputDataClassification: DataClassification? = null,
    val egressStatus: EgressStatus = EgressStatus.ALLOWED,
    val egressMessage: String? = null,
    val outcomeUncertain: Boolean = false,
    val errorType: String? = null,
    val safeErrorMessage: String? = null
)
