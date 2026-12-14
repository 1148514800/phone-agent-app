package com.paos.phoneagent

import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.session.AgentSessionController
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import java.io.File

abstract class LocalModelFixture {
    protected lateinit var app: PhoneAgentApplication
        private set

    @Before
    fun prepareModelTest() {
        app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        app.networkConnectivityChecker.testNetworkAvailableOverride = null
        app.testNotificationPermissionOverride = true
        runBlocking { app.grantFirstPartyReadWriteForTest() }
    }

    @After
    fun resetModelTest() {
        app.networkConnectivityChecker.testNetworkAvailableOverride = null
        app.testNotificationPermissionOverride = null
        app.memorySettingsStore.setMemoryEnabled(true)
        app.localModelManager.updateConfig {
            it.copy(routingMode = ModelRoutingMode.CLOUD, allowCloudFallbackInLocalFirst = false)
        }
        app.sessionController.startNewChat()
    }

    protected fun requireStagedRealModelFile() =
        File(Phase37OnDeviceLlmAndHybridE2eTest.STAGED_MODEL_PATH).also {
            assertTrue("Real LiteRT-LM model missing at $it", it.isFile && it.length() > 100_000_000L)
        }

    protected suspend fun ensureRealModelImportedAndLoaded() = with(app.localModelManager) {
        val staged = requireStagedRealModelFile()
        if (!status.value.isInstalled) importFromLocalFile(staged).also { assertTrue(it.message, it.success) }
        if (status.value.state != LocalModelState.READY) loadModel().also { assertTrue(it.message, it.success) }
    }

    protected suspend fun waitForChatIdle(controller: AgentSessionController = app.sessionController) {
        withTimeout(120_000L) { controller.awaitActiveRunForTests() }
        assertNull(controller.runCoordinator.activeRun.value)
        assertFalse(controller.messages.value.any { it.isStreaming })
        assertFalse(controller.runStatus.value.state in setOf(RunState.THINKING, RunState.EXECUTING_TOOL, RunState.WAITING_APPROVAL))
    }
}
