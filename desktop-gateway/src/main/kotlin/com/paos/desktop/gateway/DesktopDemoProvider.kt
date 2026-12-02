package com.paos.desktop.gateway

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.network.DeviceIdentity
import com.paos.protocol.AapCodec
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.AppCapabilities
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.AapToolHandler
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.time.Instant

/**
 * Restricted first-party Desktop capability provider (`paos.desktop`, Phase 3 Section 10).
 *
 * Security invariants:
 * - Strictly 3 READ_ONLY tools: `desktop.status`, `desktop.demo.list`, `desktop.demo.get`.
 * - Reads ONLY whitelisted synthetic demo documents located strictly inside `$PAOS_ENV_ROOT/desktop/demo-data`.
 * - Rejects arbitrary filesystem paths, `..` traversal, unknown docIds, and symbolic link escapes.
 * - ZERO shell execution, ZERO code execution, ZERO environment variable or credential exposure.
 */
class DesktopDemoProvider(
    private val demoDataDir: File,
    private val identityProvider: () -> DeviceIdentity,
    private val startedAtEpochMs: Long = System.currentTimeMillis()
) {
    private data class DemoDocSpec(
        val docId: String,
        val fileName: String,
        val title: String,
        val summary: String,
        val defaultContent: String
    )

    private val whitelistedDocs: Map<String, DemoDocSpec> = linkedMapOf(
        "project-plan" to DemoDocSpec(
            docId = "project-plan",
            fileName = "project-plan.md",
            title = "PAOS Phase 3 Project Plan",
            summary = "Synthetic Phase 3 milestones and two pending follow-up tasks for cross-device testing.",
            defaultContent = """
                # PAOS Phase 3 Project Plan (Synthetic Demo Data)

                Milestone: Secure Mac <-> Android LAN Interconnect (v0.4.0)

                Action Items To Complete:
                1. Verify mTLS device pairing checklist on physical Android Wi-Fi LAN.
                2. Prepare Phase 3 release notes and verify Notes + Todo backup archive.

                Security Reminders:
                - All cross-device calls use pinned X.509 certificates over TLSv1.2/TLSv1.3.
                - Desktop Gateway exposes read-only demo data only; no shell or arbitrary FS access.
            """.trimIndent()
        ),
        "release-checklist" to DemoDocSpec(
            docId = "release-checklist",
            fileName = "release-checklist.md",
            title = "PAOS v0.4.0 Release Checklist",
            summary = "Synthetic release verification checklist covering unit, mTLS, and E2E gates.",
            defaultContent = """
                # PAOS v0.4.0 Release Checklist (Synthetic Demo Data)

                - [x] Unified SecureToolExecutor across Phone Agent, Debug Console, and Mac RPC
                - [x] Notes & Todo privacy classification unified (private_content for user titles)
                - [x] Todo concurrent completion timestamp protection
                - [ ] Confirm bidirectional Mac CLI and Phone Agent smoke tests
                - [ ] Archive signed debug build verification report
            """.trimIndent()
        ),
        "architecture-notes" to DemoDocSpec(
            docId = "architecture-notes",
            fileName = "architecture-notes.md",
            title = "PAOS Cross-Device Architecture Summary",
            summary = "Synthetic architectural overview of AAP v0.1 over Binder and mTLS HTTPS.",
            defaultContent = """
                # PAOS Cross-Device Architecture (Synthetic Demo Data)

                - Device Identity: deviceId bound strictly to pinned EC P-256 certificate SHA-256.
                - Unified Addressing: deviceId + appId + toolName with collision-free ToolRegistry aliases.
                - Three-Layer Authorization: (1) Device Pairing, (2) Per-Device Tool Access, (3) Cross-Device & Cloud Data Egress.
            """.trimIndent()
        )
    )

    init {
        ensureSeededDemoFiles()
    }

    fun ensureSeededDemoFiles() {
        if (!demoDataDir.exists()) {
            demoDataDir.mkdirs()
        }
        for (spec in whitelistedDocs.values) {
            val file = File(demoDataDir, spec.fileName)
            if (!file.exists()) {
                file.writeText(spec.defaultContent + "\n", Charsets.UTF_8)
            }
        }
    }

    val toolDescriptors: List<ToolDescriptor> by lazy {
        listOf(statusDescriptor, demoListDescriptor, demoGetDescriptor)
    }

    private val statusDescriptor = ToolDescriptor(
        name = "desktop.status",
        description = "Return minimal Mac Desktop Gateway runtime status without exposing system config, env vars, or credentials.",
        inputSchema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("properties", buildJsonObject {})
        },
        outputSchema = buildJsonObject {
            put("type", "object")
            put(
                "required",
                JsonArray(
                    listOf(
                        JsonPrimitive("deviceId"),
                        JsonPrimitive("deviceName"),
                        JsonPrimitive("gatewayVersion"),
                        JsonPrimitive("status"),
                        JsonPrimitive("demoDocCount"),
                        JsonPrimitive("uptimeSeconds")
                    )
                )
            )
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("deviceId", buildJsonObject { put("type", "string") })
                put("deviceName", buildJsonObject { put("type", "string") })
                put("gatewayVersion", buildJsonObject { put("type", "string") })
                put("status", buildJsonObject { put("type", "string") })
                put("demoDocCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                put("uptimeSeconds", buildJsonObject { put("type", "integer"); put("minimum", 0) })
            })
        },
        requiredPermissions = listOf(PERM_STATUS_READ),
        sideEffect = SideEffect.READ_ONLY,
        idempotency = IdempotencySpec(required = false, scope = "none"),
        outputDataClassification = DataClassification.METADATA
    )

    private val demoListDescriptor = ToolDescriptor(
        name = "desktop.demo.list",
        description = "List whitelisted synthetic PAOS demo project documents stored in the Mac demo-data directory.",
        inputSchema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("properties", buildJsonObject {})
        },
        outputSchema = buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf(JsonPrimitive("documents"), JsonPrimitive("totalCount"))))
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("documents", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put(
                            "required",
                            JsonArray(
                                listOf(
                                    JsonPrimitive("docId"),
                                    JsonPrimitive("title"),
                                    JsonPrimitive("summary"),
                                    JsonPrimitive("sizeBytes"),
                                    JsonPrimitive("updatedAt")
                                )
                            )
                        )
                        put("additionalProperties", false)
                        put("properties", buildJsonObject {
                            put("docId", buildJsonObject { put("type", "string") })
                            put("title", buildJsonObject { put("type", "string") })
                            put("summary", buildJsonObject { put("type", "string") })
                            put("sizeBytes", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                            put("updatedAt", buildJsonObject { put("type", "string") })
                        })
                    })
                })
                put("totalCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
            })
        },
        requiredPermissions = listOf(PERM_DEMO_READ),
        sideEffect = SideEffect.READ_ONLY,
        idempotency = IdempotencySpec(required = false, scope = "none"),
        // Contains document titles & summaries -> classified as PRIVATE_CONTENT
        outputDataClassification = DataClassification.PRIVATE_CONTENT
    )

    private val demoGetDescriptor = ToolDescriptor(
        name = "desktop.demo.get",
        description = "Read a single whitelisted synthetic PAOS demo document by explicit docId.",
        inputSchema = buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf(JsonPrimitive("docId"))))
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("docId", buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("maxLength", 48)
                    put("pattern", "^[a-z0-9][a-z0-9-]{0,47}$")
                })
            })
        },
        outputSchema = buildJsonObject {
            put("type", "object")
            put(
                "required",
                JsonArray(
                    listOf(
                        JsonPrimitive("docId"),
                        JsonPrimitive("title"),
                        JsonPrimitive("content"),
                        JsonPrimitive("sizeBytes"),
                        JsonPrimitive("updatedAt")
                    )
                )
            )
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("docId", buildJsonObject { put("type", "string") })
                put("title", buildJsonObject { put("type", "string") })
                put("content", buildJsonObject { put("type", "string") })
                put("sizeBytes", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                put("updatedAt", buildJsonObject { put("type", "string") })
            })
        },
        requiredPermissions = listOf(PERM_DEMO_READ),
        sideEffect = SideEffect.READ_ONLY,
        idempotency = IdempotencySpec(required = false, scope = "none"),
        outputDataClassification = DataClassification.PRIVATE_CONTENT
    )

    fun createDispatcher(): AapDispatcher {
        val describe = AppDescribeResult(
            appId = APP_ID,
            appName = APP_NAME,
            appVersion = APP_VERSION,
            capabilities = AppCapabilities(tools = true, idempotentWrites = false)
        )
        return AapDispatcher(
            appInfo = describe,
            handlers = listOf(
                object : AapToolHandler {
                    override val descriptor = statusDescriptor
                    override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                        val id = identityProvider()
                        val uptimeSec = ((System.currentTimeMillis() - startedAtEpochMs) / 1000L).coerceAtLeast(0L)
                        val out = buildJsonObject {
                            put("deviceId", id.deviceId)
                            put("deviceName", id.deviceName)
                            put("gatewayVersion", APP_VERSION)
                            put("status", "RUNNING")
                            put("demoDocCount", whitelistedDocs.size)
                            put("uptimeSeconds", uptimeSec)
                        }
                        return ToolExecutionOutcome(output = out)
                    }
                },
                object : AapToolHandler {
                    override val descriptor = demoListDescriptor
                    override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                        val docsArray = JsonArray(
                            whitelistedDocs.values.map { spec ->
                                val file = resolveSafeDemoFile(spec.docId)
                                buildJsonObject {
                                    put("docId", spec.docId)
                                    put("title", spec.title)
                                    put("summary", spec.summary)
                                    put("sizeBytes", file.length())
                                    put("updatedAt", Instant.ofEpochMilli(file.lastModified()).toString())
                                }
                            }
                        )
                        return ToolExecutionOutcome(
                            output = buildJsonObject {
                                put("documents", docsArray)
                                put("totalCount", whitelistedDocs.size)
                            }
                        )
                    }
                },
                object : AapToolHandler {
                    override val descriptor = demoGetDescriptor
                    override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                        val docId = context.arguments.getValue("docId").jsonPrimitive.content.trim()
                        val spec = whitelistedDocs[docId]
                            ?: throw AapException(
                                AapErrorType.INVALID_ARGUMENTS,
                                "Document '$docId' is not in the whitelisted demo documents."
                            )
                        val file = resolveSafeDemoFile(docId)
                        val rawContent = file.readText(Charsets.UTF_8)
                        val bounded = if (rawContent.length > MAX_DOC_CONTENT_CHARS) {
                            rawContent.take(MAX_DOC_CONTENT_CHARS)
                        } else {
                            rawContent
                        }
                        return ToolExecutionOutcome(
                            output = buildJsonObject {
                                put("docId", spec.docId)
                                put("title", spec.title)
                                put("content", bounded)
                                put("sizeBytes", file.length())
                                put("updatedAt", Instant.ofEpochMilli(file.lastModified()).toString())
                            }
                        )
                    }
                }
            )
        )
    }

    /**
     * Resolves a whitelisted demo file strictly inside [demoDataDir], rejecting path traversal,
     * unknown IDs, and symbolic link escapes.
     */
    internal fun resolveSafeDemoFile(docId: String): File {
        if (!DOC_ID_REGEX.matches(docId)) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "Invalid docId format.")
        }
        val spec = whitelistedDocs[docId]
            ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Unknown or non-whitelisted docId '$docId'.")

        val rootPath = demoDataDir.toPath().toRealPath()
        val candidatePath = rootPath.resolve(spec.fileName).normalize()
        if (!candidatePath.startsWith(rootPath)) {
            throw AapException(AapErrorType.PERMISSION_DENIED, "Path escapes demo-data root.")
        }
        if (Files.isSymbolicLink(candidatePath)) {
            throw AapException(AapErrorType.PERMISSION_DENIED, "Symbolic links are prohibited in demo-data.")
        }
        if (!Files.isRegularFile(candidatePath)) {
            throw AapException(AapErrorType.EXECUTION_FAILED, "Demo document file is missing.")
        }
        val realFile = candidatePath.toRealPath()
        if (!realFile.startsWith(rootPath)) {
            throw AapException(AapErrorType.PERMISSION_DENIED, "Resolved real path escapes demo-data root.")
        }
        return realFile.toFile()
    }

    fun toCallableTools(): List<AgentCallableTool> {
        val id = identityProvider()
        val trustRef = AgentAppTrustRef(
            deviceId = id.deviceId,
            transportKind = "desktop-local",
            principalId = "local:desktop:${id.certSha256.take(16)}",
            appId = APP_ID,
            appName = APP_NAME,
            deviceName = id.deviceName
        )
        return toolDescriptors.map { desc ->
            AgentCallableTool(
                trustRef = trustRef,
                aapToolName = desc.name,
                description = desc.description,
                inputSchema = desc.inputSchema,
                outputSchema = desc.outputSchema,
                requiredPermissions = desc.requiredPermissions,
                sideEffect = desc.sideEffect,
                idempotencyRequired = desc.idempotency.required,
                outputDataClassification = desc.outputDataClassification
            )
        }
    }

    fun toAgentToolExecutor(): AgentToolExecutor {
        val dispatcher = createDispatcher()
        return object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = toCallableTools()

            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val startNs = System.nanoTime()
                val reqJson = AapCodec.buildRequestJson(
                    id = "desktop-${System.nanoTime()}",
                    method = "tools/call",
                    params = buildJsonObject {
                        put("protocolVersion", "0.1")
                        put("name", request.aapToolName)
                        put("arguments", request.arguments)
                    }
                )
                val caller = CallerContext(
                    callerId = "desktop-gateway",
                    grantedPermissions = setOf(PERM_STATUS_READ, PERM_DEMO_READ)
                )
                val rawResp = dispatcher.handleRaw(reqJson, caller)
                val env = AapCodec.parseResponseSafe(rawResp)
                val durMs = (System.nanoTime() - startNs) / 1_000_000L
                return if (env.isSuccess) {
                    val resultObj = env.result
                    val outputObj = resultObj?.get("output")?.jsonObject
                    val replayed = resultObj?.get("replayed")?.jsonPrimitive?.booleanOrNull ?: false
                    AgentToolCallResult(
                        status = if (replayed) ToolExecutionStatus.REPLAYED else ToolExecutionStatus.SUCCESS,
                        output = outputObj,
                        durationMs = durMs
                    )
                } else {
                    val err = env.error
                    val errType = err?.data?.errorType
                    val status = when (errType) {
                        AapErrorType.INVALID_ARGUMENTS.name -> ToolExecutionStatus.INVALID_ARGUMENTS
                        AapErrorType.PERMISSION_DENIED.name -> ToolExecutionStatus.DENIED_PERMISSION
                        else -> ToolExecutionStatus.FAILED
                    }
                    AgentToolCallResult(
                        status = status,
                        errorCode = err?.code,
                        errorType = errType,
                        safeErrorMessage = err?.message ?: "Desktop tool execution failed.",
                        durationMs = durMs
                    )
                }
            }
        }
    }

    companion object {
        const val APP_ID = "paos.desktop"
        const val APP_NAME = "PAOS Desktop"
        const val APP_VERSION = "0.1.0"
        const val PERM_STATUS_READ = "desktop.status.read"
        const val PERM_DEMO_READ = "desktop.demo.read"
        private const val MAX_DOC_CONTENT_CHARS = 12_000
        private val DOC_ID_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,47}$")
    }
}
