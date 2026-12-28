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
    private val greeting = Regex("""(?:你好|您好|嗨|谢谢你?|多谢|感谢|好的|再见|拜拜|早上好|晚安|在吗|你是谁|hello|hi|hey|thank you|thanks|good morning|who are you)[！？!?.。 ]*""")
    private val general = Regex("""^(?:请问)?(?:什么是|为什么|解释一下|给我讲个|what is |why |explain |tell me a joke|how does )""")
    private val personalHintProbe = Regex("""^what is (?:my|our) |^(?:请问)?为什么我的""")
    private val inline = Regex("""^(?:请|帮我|please )?(?:翻译|总结|概括|改写|润色|translate|summarize|rewrite|paraphrase)(?:[：:\s]|这段|这句|这篇|下面|以下|上述|上面|原文|成|为|一下)""")
    private val inlinePayloadRef = Regex("""这段|这句|这篇|下面|以下|上述|上面|原文|成英文|成中文|为英文|为中文|成日语|\b(?:this text|this passage|this sentence|this article|the following|below|into english|into chinese)\b""")
    // Distinguishes personal/app-backed business data queries from general knowledge or inline text edits.
    // Never grants permissions; only prevents premature plain-text short-circuiting.
    private val personalBusinessQuery = Regex(
        """(?:(?:总结|概括|分析|梳理|汇总|统计|回顾|查看|看看|解释)(?:一下)?(?:我(?:的|最近|今天|昨天|本周|这周|本月|这个月|今年|目前|之前)|最近我|今天我))""" +
            """|(?:我(?:的|最近|今天|昨天|本周|这周|本月|这个月|之前|刚).{0,16}(?:记录|情况|数据|状态|明细|历史|列表|清单|数量|进度|账单|订单|快递|包裹|运单|借阅|借书|图书|借了|买了|订了|下单|寄了|收了|这么多|多少|几个|哪些))""" +
            """|(?:\b(?:summarize|analyze|review|explain|check|show)\s+(?:my|our|what\s+i)\b)""" +
            """|(?:\b(?:my|our)\s+(?:recent|latest|current|today'?s|active|open|pending|past|last|all|upcoming|unread|saved|borrowed)\b)""" +
            """|(?:\b(?:my|our)\s+(?:[a-z]+\s+){0,2}(?:records?|history|status|data|list|items?|logs?|orders?|parcels?|packages?|deliveries|shipments?|loans?|books?|borrowings?|expenses?|bills?|receipts?|tickets?|bookings?|trips?)\b)""" +
            """|(?:\b(?:what|which|how many|why)\s+(?:have|did|do)\s+i\b)""" +
            """|(?:\b(?:why|explain\s+why)\s+(?:my|i\s+have)\b)"""
    )
    private val reference = Regex("""刚才|上一个|之前那|刚建|刚加|那[条个些份]|改成|修改它|删除它|\b(?:that one|those|it|last one|previous)\b""")
    private val action = Regex("""查询|创建|添加|记录|设置|删除|发送|找出|打开|写入|保存|读取|\b(?:create|save|open|set|send|delete|look up|search|find)\b""")
    private val explicitId = Regex("""\bpaos\.[a-z][a-z0-9_.-]{0,80}\b""")

    fun select(goal: String, recentIds: Set<String> = emptySet()): Set<String>? {
        val text = goal.trim().lowercase()
        if (greeting.matches(text) || text.isEmpty()) return emptySet()
        // Quoted or colon-delimited inline text is self-contained data, even if its words resemble an app.
        val separator = text.indexOfAny(charArrayOf(':', '：'))
        if (inline.containsMatchIn(text)) {
            if (separator in 1..32) {
                val payload = text.substring(separator + 1).trim()
                val end = when (payload.firstOrNull()) {
                    '“' -> '”'
                    '「' -> '」'
                    '"', '\'' -> payload.first()
                    else -> null
                }
                val quoted = end != null && payload.length >= 2 && payload.indexOf(end, 1) == payload.lastIndex
                if (!action.containsMatchIn(text) || (quoted && !action.containsMatchIn(text.take(separator)))) return emptySet()
            } else if (inlinePayloadRef.containsMatchIn(text) && !action.containsMatchIn(text)) {
                return emptySet()
            }
        }
        val hints = TaskRouter.namespaceHints(text).mapTo(linkedSetOf()) { "paos.$it" }
        explicitId.findAll(text).forEach { hints.add(it.value) }
        if (reference.containsMatchIn(text) && recentIds.isNotEmpty()) hints.addAll(recentIds)
        if (hints.isNotEmpty()) return hints
        if (personalBusinessQuery.containsMatchIn(text)) return null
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
        if (base?.isEmpty() == true && !personalHintProbe.containsMatchIn(lower)) return blocked()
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

    /**
     * Bounded single-shot runtime expansion for Fast Path when narrowed candidates omit a needed
     * extension (e.g. missing synonyms in tool descriptions).
     * Never trusts model-supplied tool/app names and never invokes [AgentRunExecutionPolicy.afterLocalDiscovery]
     * (cannot expand user permissions).
     */
    suspend fun expandAtRuntime(
        executor: AgentToolExecutor,
        policy: AgentRunExecutionPolicy,
        goal: String
    ): AgentRunExecutionPolicy? {
        val currentIds = policy.candidateAppIds
        if (!executor.supportsTargetedDiscovery ||
            policy.allowedToolBindings != null ||
            currentIds == null ||
            currentIds.isEmpty() ||
            policy.livePolicyRecheck?.invoke() != null
        ) return null

        val lower = goal.trim().lowercase()
        fun matchUnselectedHints(): Set<String> = traceStage(TraceStage.EXPANSION) {
            executor.localCapabilityHints()
                .filter { it.appId !in currentIds && it.terms.any { t -> TaskRouter.termMatches(t, lower) } }
                .mapTo(linkedSetOf()) { it.appId }
        }
        return try {
            val matchedFromHints = matchUnselectedHints()
            val expandedIds: Set<String>? = if (matchedFromHints.isNotEmpty()) {
                executor.prepareLocalApps(matchedFromHints)
                if (policy.livePolicyRecheck?.invoke() != null) return null
                currentIds + matchedFromHints
            } else {
                executor.prepareLocalApps(null)
                if (policy.livePolicyRecheck?.invoke() != null) return null
                val freshMatched = matchUnselectedHints()
                if (freshMatched.isNotEmpty()) currentIds + freshMatched else null
            }
            policy.copy(discoveryPrepared = true, discoveryExpanded = true, candidateAppIds = expandedIds)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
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
