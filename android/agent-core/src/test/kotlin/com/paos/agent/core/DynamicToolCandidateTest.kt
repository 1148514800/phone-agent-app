package com.paos.agent.core

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class DynamicToolCandidateTest {
    private fun tool(name: String, title: String? = null) =
        ModelToolDefinition(name, "", buildJsonObject {
            put("type", "object")
            title?.let { put("title", it) }
        })

    private val alarm = tool("alarm__list", "闹钟 / Alarm")
    private val calendar = tool("calendar__list")
    private val todo = tool("todo__list")
    private val weather = tool("weather__today", "天气 / Weather")
    private val authorized = listOf(alarm, calendar, todo, weather, tool("notes__get"))

    private fun candidates(text: String) = LocalStructuredToolCallParser.selectCandidateTools(text, authorized)

    @Test
    fun mixedDomainRequestsKeepOnlyNamedAuthorizedTools() {
        assertEquals(listOf(alarm, calendar, todo), candidates("结合日程、待办、闹钟给我建议，不要修改。"))
        assertEquals(listOf(alarm, calendar, todo), candidates("Look at calendar, todo and alarms for advice only."))
        assertEquals(listOf(calendar, weather), candidates("结合明日天气看看日程"))
        assertEquals(listOf(calendar, weather), candidates("Weather and calendar"))
    }

    @Test
    fun readsDynamicAliasesWithoutGuessingFromDescriptionOrSubstrings() {
        val air = tool("flight__get")
        val registry = listOf(calendar, todo, air, tool("light__get"), tool("itinerary__list"))
        assertEquals(listOf(calendar, air),
            LocalStructuredToolCallParser.selectCandidateTools("calendar and flights", registry))
        assertEquals(listOf(calendar), candidates("calendar events that were alarming"))
        assertEquals(listOf(todo), candidates("列出待办"))
        assertEquals(emptyList<ModelToolDefinition>(), candidates("总结这段文字"))
        assertEquals(authorized, candidates("看看这些"))
    }
}
