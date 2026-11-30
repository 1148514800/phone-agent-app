package com.paos.sdk

import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapToolHandler
import com.paos.protocol.AppCapabilities
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome

/**
 * Reusable registration builder for any Agent-native Android APP.
 * Adding a new app or tool requires zero changes to Phone Gateway's dispatch logic.
 */
class AgentAppRegistry private constructor(
    val appDescribe: AppDescribeResult,
    val handlers: List<AapToolHandler>
) {
    fun toDispatcher(): AapDispatcher = AapDispatcher(appDescribe, handlers)

    class Builder(
        private val appId: String,
        private val appName: String,
        private val appVersion: String
    ) {
        private val handlers = mutableListOf<AapToolHandler>()

        fun registerTool(handler: AapToolHandler): Builder {
            handlers.add(handler)
            return this
        }

        fun registerTool(
            descriptor: ToolDescriptor,
            executor: suspend (ToolExecutionContext) -> ToolExecutionOutcome
        ): Builder {
            handlers.add(object : AapToolHandler {
                override val descriptor: ToolDescriptor = descriptor
                override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome =
                    executor(context)
            })
            return this
        }

        fun build(): AgentAppRegistry = AgentAppRegistry(
            appDescribe = AppDescribeResult(
                appId = appId,
                appName = appName,
                appVersion = appVersion,
                capabilities = AppCapabilities(
                    tools = handlers.isNotEmpty(),
                    idempotentWrites = true
                )
            ),
            handlers = handlers.toList()
        )
    }

    companion object {
        fun builder(appId: String, appName: String, appVersion: String): Builder =
            Builder(appId, appName, appVersion)
    }
}
