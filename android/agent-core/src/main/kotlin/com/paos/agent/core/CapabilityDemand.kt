package com.paos.agent.core

import com.paos.agent.core.autonomous.TaskRouter
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import kotlinx.coroutines.CancellationException

/** Bounded index entry derived from one locally verified extension snapshot. */
class LocalCapabilityHint internal constructor(
    internal val appId: String, internal val terms: Set<String>, internal val described: Boolean,
    internal val connected: Boolean
) {
    companion object {
        fun from(appId: String, appName: String, tools: List<ToolDescriptor>, connected: Boolean): LocalCapabilityHint? {
            if (TaskRouter.knownAppId(appId) || appId.startsWith("unverified:")) return null
            val terms = linkedSetOf<String>()
            TaskRouter.addTerms(appId.substringAfterLast('.'), terms)
            TaskRouter.addTerms(appName, terms)
            for (i in 0 until minOf(tools.size, 64)) {
                if (terms.size >= 64) break
                val tool = tools[i]
                TaskRouter.addTerms(tool.name, terms)
                TaskRouter.addTerms(tool.description, terms)
            }
            return LocalCapabilityHint(appId, terms, tools.isNotEmpty(), connected)
        }
    }
}

/**
 * A task-local selection. This is neither an authorization nor a cache of callable tools.
 * Null means broad lookup. An empty set is reserved for clearly self-contained text.
 */
internal object CapabilityDemand {
    private val greeting = Regex("""(?:你好|您好|嗨|谢谢|早上好|晚安|在吗|你是谁|hello|hi|hey|thank you|thanks|good morning|who are you)[！？!?.。 ]*""")
    private val general = Regex("""^(?:请问)?(?:什么是|为什么|解释一下|给我讲个|what is |why |explain |tell me a joke|how does )""")
    private val personalQuery = Regex("""^what is (?:my|our) |^(?:请问)?为什么我的""")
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

    private fun candidates(
        lower: String, base: Set<String>?, hints: List<LocalCapabilityHint>, mixed: Boolean
    ): Set<String>? {
        if (hints.isEmpty()) return base
        val ids = base.orEmpty().toMutableSet()
        for (hint in hints) {
            if (hint.terms.any { TaskRouter.termMatches(it, lower) } ||
                (mixed && !hint.described)
            ) ids += hint.appId
        }
        return ids.ifEmpty { base }
    }

    suspend fun prepare(
        executor: AgentToolExecutor, policy: AgentRunExecutionPolicy, goal: String,
        recentIds: Set<String> = emptySet(), recovery: Boolean = false, pendingWrite: Boolean = false
    ): AgentRunExecutionPolicy {
        if (!executor.supportsTargetedDiscovery || policy.discoveryPrepared || policy.allowedToolBindings != null) return policy
        fun blocked() = policy.copy(discoveryPrepared = true, candidateAppIds = emptySet())
        val resume = recovery || policy.deferredReceipt != null || policy.requiredDeferredHandoff != null
        val lower = goal.trim().lowercase()
        val base = if (resume) null else traceStage(TraceStage.CANDIDATES) { select(lower, recentIds) }
        if (base?.isEmpty() == true && !personalQuery.containsMatchIn(lower)) return blocked()
        if (policy.livePolicyRecheck?.invoke() != null) return blocked()
        val mixed = base?.isNotEmpty() == true && TaskRouter.compoundGoal(lower)
        val mayIndex = !resume && !pendingWrite && policy.committedVisionWrites.isEmpty() &&
            policy.autonomousStepBinding == null && (base.isNullOrEmpty() || mixed)
        try {
            val ids = if (mayIndex) traceStage(TraceStage.CANDIDATES) {
                candidates(lower, base, executor.localCapabilityHints(), mixed)
            } else base
            if (ids?.isEmpty() == true) return blocked()
            executor.prepareLocalApps(ids)
            // A fresh inventory can add/change an extension. Correct the shortlist only
            // before exposing any tools, never on the basis of a model-supplied alias.
            val hints = if (mayIndex) executor.localCapabilityHints() else emptyList()
            val fresh = if (mayIndex) traceStage(TraceStage.EXPANSION) { candidates(lower, base, hints, mixed) } else ids
            val expand = ids != null && (fresh == null || !ids.containsAll(fresh))
            if (expand) {
                if (policy.livePolicyRecheck?.invoke() != null) return blocked()
                // First-time legacy peers may already have been probed for identity conflict.
                val missing = fresh?.toMutableSet()
                missing?.removeAll(ids.orEmpty())
                for (hint in hints) if (hint.connected) missing?.remove(hint.appId)
                if (missing == null || missing.isNotEmpty()) executor.prepareLocalApps(missing)
            }
            if (policy.livePolicyRecheck?.invoke() != null) return blocked()
            policy.afterLocalDiscovery?.invoke()
            return policy.copy(discoveryPrepared = true, candidateAppIds = fresh, discoveryExpanded = expand)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Do not fall back to any cached tools when the authenticated inventory is unavailable.
            return blocked()
        }
    }

    suspend fun authorized(executor: AgentToolExecutor, policy: AgentRunExecutionPolicy): List<AgentCallableTool> {
        val ids = policy.candidateAppIds
        if (ids?.isEmpty() == true) return emptyList()
        val all = if (!policy.allowRemoteDevices && executor is LocalBinderToolSource)
            executor.listAuthorizedLocalBinderTools() else executor.listAuthorizedTools()
        // A local metadata index cannot exclude an authorized extension on a paired device.
        return if (ids == null) all else all.filter {
            it.trustRef.appId in ids || (policy.allowRemoteDevices &&
                it.trustRef.transportKind == "https-mtls" && !TaskRouter.knownAppId(it.trustRef.appId))
        }
    }
}
