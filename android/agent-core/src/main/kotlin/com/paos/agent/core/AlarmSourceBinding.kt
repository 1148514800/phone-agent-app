package com.paos.agent.core

import com.paos.protocol.SideEffect
import kotlinx.serialization.json.JsonObject

/** Only signed local business output participates in an inferred plan. */
internal fun AlarmEvidence.observeSource(
    tool: AgentCallableTool, args: JsonObject, output: JsonObject?, goal: String
): Boolean {
    val name = tool.aapToolName
    if (!tool.trustRef.isLocalBinderTransport || tool.trustRef.appId != "paos." + name.substringBefore('.'))
        return false
    if (tool.sideEffect == SideEffect.READ_ONLY && tool.suppliesFact()) {
        facts.observe(tool.trustRef.grantScopeKey, name, args, output, goal)
        sourceChecks.observe(tool, args, output)
    }
    if (output == null) {
        if (tool.sideEffect == SideEffect.READ_ONLY) rejectRead(tool, args)
        return false
    }
    if (name == "calendar.get" && tool.sideEffect == SideEffect.READ_ONLY)
        facts.event(args,output)
    if (name == "notes.get" && tool.sideEffect == SideEffect.READ_ONLY && args["noteId"] == output["noteId"])
        facts.note((output["noteId"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
            (output["content"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
    record(name, args, output)
    if (name in sourceReads && tool.sideEffect == SideEffect.READ_ONLY) {
        sourceChecks.observe(tool, args, output)
        condition(goal)?.observe(tool, args, output)
    }
    return name == "calendar.list" && noCalendarMatch(goal)
}

private val sourceReads = setOf("calendar.list", "calendar.get", "notes.list", "notes.get", "todo.list", "todo.get")

internal fun AlarmEvidence.rejectRead(tool: AgentCallableTool, args: JsonObject) {
    if (tool.aapToolName !in sourceReads) return
    sourceChecks.observe(tool, args, null)
    rejectConditionRead(tool, args)
    if (tool.aapToolName.startsWith("calendar.")) invalidateCalendar()
    else sourceTimes.record(tool.aapToolName, args, JsonObject(emptyMap()))
}
