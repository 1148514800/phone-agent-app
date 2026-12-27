package com.paos.agent.core

import com.paos.agent.core.autonomous.TaskRouter
import kotlinx.coroutines.CancellationException

/**
 * A task-local selection. This is neither an authorization nor a cache of callable tools.
 * Null means broad lookup. An empty set is reserved for clearly self-contained text.
 */
internal object CapabilityDemand {
    private val greeting = Regex("""(?:你好|您好|嗨|谢谢|早上好|晚安|在吗|你是谁|hello|hi|hey|thank you|thanks|good morning|who are you)[！？!?.。 ]*""")
    private val general = Regex("""^(?:请问)?(?:什么是|为什么|解释一下|给我讲个|what is |why |explain |tell me a joke|how does )""")
    private val inline = Regex("""^(?:请|帮我|please )?(?:翻译|总结|概括|改写|润色|translate|summarize|rewrite|paraphrase)(?:[：:\s]|这段|这句|下面|以下|成|为|一下)""")
    private val reference = Regex("""刚才|上一个|之前那|刚建|刚加|那[条个些份]|改成|修改它|删除它|\b(?:that one|those|it|last one|previous)\b""")
    private val action = Regex("""查询|创建|添加|记录|设置|删除|发送|找出|打开|写入|保存|读取|\b(?:create|save|open|set|send|delete|look up|search|find)\b""")
    private val explicitId = Regex("""\bpaos\.[a-z][a-z0-9_.-]{0,80}\b""")

    fun select(goal: String, recentIds: Set<String> = emptySet()): Set<String>? {
        val text = goal.trim().lowercase()
        // Quoted inline text is data, even if its subject happens to be an app.
        val separator = text.indexOfAny(charArrayOf(':', '：'))
        if (inline.containsMatchIn(text) && separator in 1..32) {
            val payload = text.substring(separator + 1).trim()
            val end = when (payload.firstOrNull()) {
                '“' -> '”'
                '「' -> '」'
                '"', '\'' -> payload.first()
                else -> null
            }
            val quoted = end != null && payload.length >= 2 && payload.indexOf(end, 1) == payload.lastIndex
            if (!action.containsMatchIn(text) || (quoted && !action.containsMatchIn(text.take(separator)))) return emptySet()
        }
        val hints = TaskRouter.namespaceHints(text).mapTo(linkedSetOf()) { "paos.$it" }
        explicitId.findAll(text).forEach { hints.add(it.value) }
        if (reference.containsMatchIn(text) && recentIds.isNotEmpty()) hints.addAll(recentIds)
        if (hints.isNotEmpty()) return hints
        if (greeting.matches(text) || text.isEmpty()) return emptySet()
        if (!action.containsMatchIn(text) && (inline.containsMatchIn(text) || general.containsMatchIn(text))) return emptySet()
        // This includes requests for new apps whose vocabulary has never been seen.
        return null
    }

    suspend fun prepare(
        executor: AgentToolExecutor, policy: AgentRunExecutionPolicy, goal: String,
        recentIds: Set<String> = emptySet(), recovery: Boolean = false
    ): AgentRunExecutionPolicy {
        if (!executor.supportsTargetedDiscovery || policy.discoveryPrepared || policy.allowedToolBindings != null) return policy
        val ids = if (recovery || policy.deferredReceipt != null || policy.requiredDeferredHandoff != null) null
            else select(goal, recentIds)
        val scoped = policy.copy(discoveryPrepared = true, candidateAppIds = ids)
        if (ids?.isEmpty() == true) return scoped
        if (policy.livePolicyRecheck?.invoke() != null) return scoped.copy(candidateAppIds = emptySet())
        try {
            executor.prepareLocalApps(ids)
            policy.afterLocalDiscovery?.invoke()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Do not fall back to any cached tools when the authenticated inventory is unavailable.
            return scoped.copy(candidateAppIds = emptySet())
        }
        return scoped
    }

    suspend fun authorized(executor: AgentToolExecutor, policy: AgentRunExecutionPolicy): List<AgentCallableTool> {
        val ids = policy.candidateAppIds
        if (ids?.isEmpty() == true) return emptyList()
        val all = if (!policy.allowRemoteDevices && executor is LocalBinderToolSource)
            executor.listAuthorizedLocalBinderTools() else executor.listAuthorizedTools()
        // Only narrow first-party namespaces. Keep newly introduced namespaces discoverable.
        return if (ids == null) all else all.filter {
            it.trustRef.appId in ids || !TaskRouter.knownAppId(it.trustRef.appId)
        }
    }
}
