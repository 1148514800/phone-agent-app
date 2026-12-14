package com.paos.phoneagent

import com.paos.agent.core.RunState
import com.paos.phoneagent.session.AgentSessionController
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

internal suspend fun <T : Any> StateFlow<T?>.awaitPrompt(timeoutMs: Long) =
    withTimeout(timeoutMs) { filterNotNull().first() }

internal suspend fun AgentSessionController.awaitTurnIdle(expectedMinMessages: Int = 0) {
    withTimeout(8_000L) { awaitActiveRunForTests() }
    assertNull(activeCoordinatedRun.value)
    assertTrue(messages.value.size >= expectedMinMessages)
    assertFalse(messages.value.any { it.isStreaming })
    val state = runStatus.value.state
    assertFalse("Unexpected turn status $state", state in setOf(RunState.THINKING, RunState.EXECUTING_TOOL, RunState.WAITING_APPROVAL))
}
