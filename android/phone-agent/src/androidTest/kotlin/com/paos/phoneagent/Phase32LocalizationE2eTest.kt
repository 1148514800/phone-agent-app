package com.paos.phoneagent

import android.content.res.Configuration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import com.paos.model.openai.ModelProviderConfig
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceType
import com.paos.phoneagent.ui.MainActivity
import com.paos.transport.https.HttpsDeviceClient
import com.paos.transport.https.RemoteRpcResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Phase 3.2 Localization & Lifecycle Safety E2E for PAOS Phone Agent:
 * - Requirement 11.1 / 11.2: Resource resolution under zh-CN, en-US, and unsupported locale fallback.
 * - Requirement 11.3 / 11.4 / 11.6: Switching zh-CN <-> en <-> Follow System in Settings UI.
 * - Requirement 11.10 / 11.11: Chinese UI calling real Notes & Todo tools with Chinese Cloud Egress & Write Approval modals.
 * - Requirement 11.12: Switching language WHILE a Write Approval modal is open preserves the exact pending request
 *   and causes ZERO duplicate tool execution or duplicate writes.
 * - Requirement 11.13: Switching language preserves device pairing, PhoneNetworkServer, and live mTLS communication.
 */
@RunWith(AndroidJUnit4::class)
class Phase32LocalizationE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @After
    fun cleanup() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        app.phoneNetworkServer.stop()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
        }
    }

    @Test
    fun test1SettingsSwitchesZhAndEnAndRestoresFollowSystemWithoutLosingState() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext

        // 1. Verify resource resolution for zh-CN, en-US, and unsupported ja-JP (auto-fallback to English)
        val zhCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) })
        val enCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.US) })
        val jaCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.JAPAN) })
        assertEquals("PAOS 手机助手", zhCtx.getString(R.string.app_name))
        assertEquals("PAOS Phone Agent", enCtx.getString(R.string.app_name))
        assertEquals("PAOS Phone Agent", jaCtx.getString(R.string.app_name))

        // 2. Navigate to Settings and switch to Simplified Chinese
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("header_settings_appearance").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("card_app_language").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("option_lang_zh_cn").performScrollTo().performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("应用语言").fetchSemanticsNodes().isNotEmpty()
        }
        // Bottom nav (Phase 3.8 5-tab IA) and Settings card render natural Chinese terminology
        composeRule.onNodeWithText("聊天").assertIsDisplayed()
        composeRule.onNodeWithText("应用").assertIsDisplayed()
        composeRule.onNodeWithText("记忆").assertIsDisplayed()
        composeRule.onNodeWithText("应用语言").performScrollTo().assertIsDisplayed()

        // 3. Switch to English -> UI updates immediately while remaining on Settings tab
        composeRule.onNodeWithTag("option_lang_en").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("App Language").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Chat").assertIsDisplayed()
        composeRule.onNodeWithText("Apps").assertIsDisplayed()
        composeRule.onNodeWithText("Memory").assertIsDisplayed()

        // 4. Restore Follow System
        composeRule.onNodeWithTag("option_lang_system").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            AppLocaleManager.currentOption() == AppLanguageOption.FOLLOW_SYSTEM
        }
    }

    @Test
    fun test2ChineseUiCallsNotesAndTodoToolsAndLocaleSwitchDuringApprovalNeverDuplicatesWriteOrBreaksMtls() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication

        // Ensure Notes & Todo are discovered and authorized locally (cloud egress remains OFF by default!)
        runBlocking {
            app.gateway.rescanApps()
            val notes = app.gateway.apps.value.first { it.appId == "paos.notes" }
            val todo = app.gateway.apps.value.first { it.appId == "paos.todo" }
            app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(todo.identity, "todo.read", true).getOrThrow()
            app.userSetLocalAppPermission(todo.identity, "todo.write", true).getOrThrow()
            app.userRevokeAllCloudEgress().getOrThrow()
        }

        // Baseline todo count before test
        val beforeCount = runBlocking {
            val res = app.gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("status", "all") })
            res.envelope.result?.get("output")?.let { it as JsonObject }?.get("items")?.jsonArray?.size ?: 0
        }

        // Start PhoneNetworkServer & pair an ephemeral Mac client to verify Requirement 11.13 across language switches!
        val macKeys = DeviceCertificateGenerator.createEphemeralIdentity("mac-i18n-test", "Mac i18n Peer", DeviceType.MAC_DESKTOP)
        val boundPort = app.phoneNetworkServer.start("127.0.0.1", 0)
        assertTrue("PhoneNetworkServer must start cleanly", boundPort > 0)
        app.deviceTrustStore.pairPeer(macKeys.toPairingBundle("https://127.0.0.1:9999").toTrustedPeer())
        val phoneKm = app.deviceIdentityStore.loadOrCreateKeyMaterial()
        val phonePeerForMac = phoneKm.toPairingBundle("https://127.0.0.1:$boundPort").toTrustedPeer()
        val macClient = HttpsDeviceClient(localKeyMaterialProvider = { macKeys })

        // Switch Phone Agent to Simplified Chinese FIRST
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE)
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            runCatching { composeRule.onAllNodesWithText("聊天").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }

        val uniqueTaskTitle = "Phase32_Chinese_Single_Write_${System.currentTimeMillis()}"
        val turn = java.util.concurrent.atomic.AtomicInteger(0)
        val mockServer = LoopbackMockHttpServer { _ ->
            when (turn.incrementAndGet()) {
                1 -> 200 to """{"id":"p32-1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-p32-1","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":10}"}}]}}]}"""
                2 -> 200 to """{"id":"p32-2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-p32-2","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"$uniqueTaskTitle\",\"priority\":\"high\"}"}}]}}]}"""
                else -> 200 to """{"id":"p32-3","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"已完成笔记查询并创建待办：$uniqueTaskTitle"}}]}"""
            }
        }
        try {
            app.sessionController.startNewChat()
            app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "MockP32",
                    baseUrl = mockServer.baseUrl,
                    modelId = "mock-p32-model",
                    allowInsecureHttpForTests = true
                ),
                newApiKey = "sk-p32-test-key"
            )

            // Send Chinese prompt in Chat
            composeRule.onNodeWithTag("tab_chat").performClick()
            composeRule.onNodeWithTag("input_chat_message").performTextInput("查看笔记并帮我创建一个高优先级待办")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // 1. Verify Chinese Cloud Egress modal appears ("确认云端数据传输" / "仅允许本次")
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("dialog_egress").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("确认云端数据传输").assertIsDisplayed()
            composeRule.onNodeWithText("仅允许本次").assertIsDisplayed()
            composeRule.onNodeWithTag("btn_egress_allow_once").performClick()

            // 2. Verify Chinese Write Approval modal appears ("确认写入操作" / "允许执行")
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("确认写入操作").assertIsDisplayed()
            composeRule.onNodeWithText("允许执行").assertIsDisplayed()

            // 3. CRITICAL (Requirement 11.12): Switch language to English WHILE Write Approval modal is open!
            // Activity recreates -> MUST keep the EXACT SAME approval modal (zero auto-approve, zero duplicate run)!
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                AppLocaleManager.applyOption(AppLanguageOption.ENGLISH)
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                runCatching { composeRule.onAllNodesWithText("Confirm Write Action").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            composeRule.onNodeWithTag("dialog_approval").assertIsDisplayed()

            // Switch back to Simplified Chinese while STILL awaiting approval, then approve!
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE)
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                runCatching { composeRule.onAllNodesWithText("确认写入操作").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // todo.create returns METADATA receipt -> unified DataClassification policy prompts one-time Cloud Egress in Chinese!
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("dialog_egress").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("确认云端数据传输").assertIsDisplayed()
            composeRule.onNodeWithTag("btn_egress_allow_once").performClick()

            // Wait for final Chinese response
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText(uniqueTaskTitle, substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            // 4. Verify ZERO duplicate writes (exact delta == 1) and exact 3 model turns (no re-run!)
            val afterCount = runBlocking {
                val res = app.gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("status", "all") })
                res.envelope.result?.get("output")?.let { it as JsonObject }?.get("items")?.jsonArray?.size ?: 0
            }
            assertEquals("Switching language during approval MUST create exactly 1 todo (zero duplicates!)", beforeCount + 1, afterCount)
            assertEquals("Agent run MUST NOT restart on language change", 3, mockServer.capturedRequests.size)

            // 5. CRITICAL (Requirement 11.13): Verify paired device & PhoneNetworkServer mTLS still work after language switches!
            assertTrue("PhoneNetworkServer must remain running across language switches", app.phoneNetworkServer.isRunning.value)
            assertNotNull("Paired peer must remain persisted across language switches", app.deviceTrustStore.findByDeviceId("mac-i18n-test"))
            val descRes = runBlocking { macClient.describeDevice(phonePeerForMac) }
            assertTrue("Real mTLS device/describe must succeed after language switches: $descRes", descRes is RemoteRpcResult.Success)
        } finally {
            mockServer.close()
            app.deviceTrustStore.revoke("mac-i18n-test")
            app.phoneNetworkServer.stop()
        }
    }
}
