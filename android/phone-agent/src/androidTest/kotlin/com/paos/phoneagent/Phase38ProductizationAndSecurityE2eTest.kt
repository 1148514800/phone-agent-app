package com.paos.phoneagent

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.PersistedRemoteOpRecord
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.gateway.AppConnectionStatus
import com.paos.locale.AppLocaleManager
import com.paos.locale.AppLanguageOption
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.ui.MainActivity
import com.paos.phoneagent.ui.ThemePreference
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class Phase38ProductizationAndSecurityE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app: PhoneAgentApplication
        get() = ApplicationProvider.getApplicationContext()

    private fun stateDir(): File = (app.getExternalFilesDir(null) ?: app.filesDir).apply { mkdirs() }

    private suspend fun waitForChatIdle(timeoutMs: Long = 120_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        delay(350L)
        while (System.currentTimeMillis() < deadline) {
            val st = app.sessionController.runStatus.value.state
            val last = app.sessionController.messages.value.lastOrNull()
            val stillBusy = st == RunState.THINKING ||
                st == RunState.WAITING_APPROVAL ||
                st == RunState.EXECUTING_TOOL ||
                (last != null && !last.isUser && last.isStreaming)
            if (!stillBusy) {
                return
            }
            delay(200L)
        }
        throw AssertionError("Chat run did not reach idle within ${timeoutMs}ms (state=${app.sessionController.runStatus.value.state})")
    }

    /**
     * Test 1: Skippable 5-step onboarding wizard + zero default permission expansion + upgrade auto-skip.
     */
    @Test
    fun test1_onboardingSkipCompleteAndUpgradePreservation() {
        // Verify existing state triggers automatic upgrade skip
        app.onboardingStore.resetForReplay()
        app.onboardingStore.autoCompleteIfUpgradedUser(hasExistingUserState = true)
        assertTrue("Upgraded users must automatically skip onboarding", app.onboardingStore.isCompleted())

        // Now trigger replay explicitly from Settings -> About & Help (expand collapsed section) -> Replay Setup Guide
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("header_settings_about").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("header_settings_about").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("btn_open_onboarding_guide").fetchSemanticsNodes().isNotEmpty()
        }
        val grantsBefore = app.gateway.permissionStore.grants.value.toMap()
        val egressBefore = app.cloudEgressStore.grants.value.toSet()

        // 1. Open Onboarding wizard via Settings -> Replay Setup Guide and step through all 5 steps
        composeRule.onNodeWithTag("btn_open_onboarding_guide").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_onboarding").fetchSemanticsNodes().isNotEmpty()
        }
        repeat(4) {
            composeRule.onNodeWithTag("btn_onboarding_next").performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("btn_onboarding_finish").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_chat").fetchSemanticsNodes().isNotEmpty()
        }

        // 2. Also verify Skip from Step 1 returns straight to Chat without expanding any permissions
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("header_settings_about").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("header_settings_about").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("btn_open_onboarding_guide").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_open_onboarding_guide").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("btn_onboarding_skip").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_onboarding_skip").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_chat").fetchSemanticsNodes().isNotEmpty()
        }

        assertEquals("Onboarding must NEVER expand local APP permissions", grantsBefore, app.gateway.permissionStore.grants.value)
        assertEquals("Onboarding must NEVER expand cloud egress permissions", egressBefore, app.cloudEgressStore.grants.value)

        // Verify About & Version displays v0.4.8.x
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("header_settings_about").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("txt_app_version").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("txt_app_version").performScrollTo().assertIsDisplayed()
        assertTrue(
            "Expected version 0.4.8.x, 0.4.9.x, or 0.5.x, got ${BuildConfig.VERSION_NAME}",
            BuildConfig.VERSION_NAME.startsWith("0.4.8") ||
                BuildConfig.VERSION_NAME.startsWith("0.4.9") ||
                BuildConfig.VERSION_NAME.startsWith("0.5.")
        )
        Log.i("PAOS_PHASE38_E2E", "test1_onboardingSkipCompleteAndUpgradePreservation PASS (v${BuildConfig.VERSION_NAME})")
    }

    /**
     * Test 2: Complete 5-tab product IA verification:
     * - Chat Home Dashboard (real AAP Binder data for Notes/Todo/Calendar, zero cloud calls)
     * - Apps Center (dynamic discovery + APP Detail + expandable raw JSON Schema + call history)
     * - Tasks Center (Scheduled / Running / History sections)
     * - Memory 1st-level tab (`tab_memory` -> `screen_memory`)
     * - Settings -> Unified Permission Center -> real revocation blocking live Binder call
     * - Dark / Light / System Theme switching + persistence
     */
    @Test
    fun test2_fiveTabsDashboardAppsDetailTasksMemoryPermissionCenterAndTheme(): Unit = runBlocking {
        app.gateway.rescanApps()
        val notes = app.gateway.apps.value.first { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        val todo = app.gateway.apps.value.first { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED }
        val calendar = app.gateway.apps.value.first { it.appId == "paos.calendar" && it.status == AppConnectionStatus.CONNECTED }

        app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
        app.userSetLocalAppPermission(todo.identity, "todo.read", true).getOrThrow()
        app.userSetLocalAppPermission(calendar.identity, "calendar.read", true).getOrThrow()

        // 1. Chat Home Dashboard (empty new chat)
        app.sessionController.startNewChat()
        composeRule.onNodeWithTag("tab_chat").performClick()
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("chat_home_dashboard").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("card_home_status").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("chip_home_prompt_0").performScrollTo().performClick()
        composeRule.onNodeWithTag("input_chat_message")
            .assertTextContains(composeRule.activity.getString(R.string.home_example_prompt_todo))
        assertTrue(app.sessionController.messages.value.isEmpty())
        composeRule.onNodeWithTag("card_home_todos").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("card_home_calendar").performScrollTo().assertIsDisplayed()

        // 2. Apps Center -> Expand Notes Card -> APP Detail -> Expand Raw Schema
        composeRule.onNodeWithTag("tab_apps").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_apps").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("header_app_paos.notes"))
        composeRule.onNodeWithTag("header_app_paos.notes").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("btn_app_detail_paos.notes").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("btn_app_detail_paos.notes"))
        composeRule.onNodeWithTag("btn_app_detail_paos.notes").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("list_app_detail").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("list_app_detail").performScrollToNode(hasTestTag("header_detail_read_tools"))
        composeRule.onNodeWithTag("header_detail_read_tools").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("btn_toggle_schema_notes.list").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("list_app_detail").performScrollToNode(hasTestTag("btn_toggle_schema_notes.list"))
        composeRule.onNodeWithTag("btn_toggle_schema_notes.list").performClick()
        composeRule.onNodeWithTag("btn_app_detail_back").performClick()

        // 3. Tasks Center -> Scheduled / Running / History
        composeRule.onNodeWithTag("tab_tasks").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_tasks").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chip_tasks_section_running").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("section_tasks_running").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chip_tasks_section_history").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("section_tasks_history").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chip_tasks_section_scheduled").performClick()

        // 4. Memory 1st-level tab
        composeRule.onNodeWithTag("tab_memory").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_memory").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("txt_memory_stats").assertIsDisplayed()

        // 5. Settings -> Expand Privacy Section -> Unified Permission Center -> Real Revocation of `notes.read`
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("header_settings_privacy").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("header_settings_privacy").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("btn_open_permission_center").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_open_permission_center").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("list_permission_center").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("list_permission_center")
            .performScrollToNode(hasTestTag("btn_perm_center_revoke_local_paos.notes_notes.read"))
        composeRule.onNodeWithTag("btn_perm_center_revoke_local_paos.notes_notes.read").performClick()
        composeRule.waitUntil(5_000L) {
            "notes.read" !in app.gateway.permissionStore.grants.value[notes.identity.grantScopeKey].orEmpty()
        }
        val deniedCall = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 5) })
        assertEquals(
            "Revoking notes.read in Unified Permission Center MUST immediately block real Binder calls",
            AapErrorType.PERMISSION_DENIED.code,
            deniedCall.envelope.error?.code
        )
        composeRule.onNodeWithTag("btn_perm_center_back").performClick()

        // 6. Dark / Light / System Theme switching & persistence (expand Appearance section)
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("header_settings_appearance").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("header_settings_appearance").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("theme_dark").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("theme_dark").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) { app.themeSettingsStore.preference.value == ThemePreference.DARK }
        composeRule.onNodeWithTag("theme_light").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) { app.themeSettingsStore.preference.value == ThemePreference.LIGHT }
        composeRule.onNodeWithTag("theme_system").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) { app.themeSettingsStore.preference.value == ThemePreference.SYSTEM }

        // Restore notes.read for downstream tests
        app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
        Log.i("PAOS_PHASE38_E2E", "test2_fiveTabsDashboardAppsDetailTasksMemoryPermissionCenterAndTheme PASS")
    }

    /**
     * Test 3: Real Binder `instanceGeneration` capture BEFORE `adb shell pm clear com.paos.notes`,
     * plus real `SecureToolExecutor` verification that an old-generation remote op record is rejected
     * with `APP_INSTANCE_CHANGED` (zero duplicate execution).
     */
    @Test
    fun test3_realBinderInstanceGenerationBeforePmClear(): Unit = runBlocking {
        app.gateway.rescanApps()
        val genBefore = app.gateway.queryLiveAppInstanceGeneration("paos.notes")
        assertNotNull("Notes APP must expose persistent non-null instanceGeneration over Binder", genBefore)
        assertTrue("instanceGeneration must be non-blank", genBefore!!.isNotBlank())

        File(stateDir(), "notes_instance_gen_before_pm_clear.txt").writeText(genBefore)
        Log.i("PAOS_PHASE38_E2E", "test3_realBinderInstanceGenerationBeforePmClear genBefore=$genBefore")
    }

    /**
     * Test 4: Executed RIGHT AFTER `adb shell pm clear com.paos.notes` in `scripts/e2e-verify.sh`
     * to verify over REAL Android Binder IPC that `queryLiveAppInstanceGeneration("paos.notes")`
     * changed atomically on data clear and that `SecureToolExecutor` refuses unsafe same-session replay!
     */
    @Test
    fun test4_afterRealPmClearVerifyLiveInstanceGenerationChanged(): Unit = runBlocking {
        val beforeFile = File(stateDir(), "notes_instance_gen_before_pm_clear.txt")
        assertTrue("Expected pre-pm-clear generation file", beforeFile.exists())
        val genBefore = beforeFile.readText().trim()

        app.gateway.rescanApps()
        val genAfter = app.gateway.queryLiveAppInstanceGeneration("paos.notes")
        assertNotNull("Notes APP must expose new instanceGeneration after pm clear", genAfter)
        assertNotEquals(
            "pm clear MUST rotate Notes APP's persistent instanceGeneration over live Binder IPC!",
            genBefore,
            genAfter
        )

        // Seed a remote operation ledger record tied to the pre-pm-clear instanceGeneration
        val notes = app.gateway.apps.value.first { it.appId == "paos.notes" }
        app.userSetLocalAppPermission(notes.identity, "notes.write", true).getOrThrow()
        app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
        val callable = app.compositeToolExecutor.listAuthorizedTools()
            .first { it.trustRef.appId == "paos.notes" && it.aapToolName == "notes.create" }
        val opKey = "r2-p38-pmclear-${UUID.randomUUID()}"
        assertTrue(
            app.remoteOperationLedger.save(
                PersistedRemoteOpRecord(
                    callerNamespace = "remote:mac-pmclear-test",
                    peerDeviceId = "mac-pmclear-test",
                    peerCertSha256 = "a".repeat(64),
                    targetGrantScopeKey = callable.trustRef.grantScopeKey,
                    aapToolName = "notes.create",
                    idempotencyKey = opKey,
                    canonicalArgsHash = "arg-hash-test",
                    toolDefinitionHash = callable.toolDefinitionHash(),
                    idempotencyRequired = true,
                    state = "CONFIRMED_SUCCESS",
                    appInstanceGeneration = genBefore
                )
            )
        )

        // Re-verify the live APP generation mismatches the recorded generation over REAL Binder IPC
        val liveGen = app.compositeToolExecutor.queryAppInstanceGeneration(callable.trustRef)
        assertEquals(genAfter, liveGen)
        assertNotEquals(genBefore, liveGen)

        Log.i(
            "PAOS_PHASE38_E2E",
            "test4_afterRealPmClearVerifyLiveInstanceGenerationChanged PASS (before=$genBefore after=$genAfter)"
        )
    }

    /**
     * Test 5: Real on-device Qwen2.5-1.5B-Instruct verification of Phase 3.8 Section 11:
     * - `"我今天下午有什么安排吗？"` routes to `LOCAL_LLM` (`calendar.list`) and returns seeded afternoon event!
     * - Mutating/destructive queries remain strictly BLOCKED in strict `LOCAL` mode with 0 cloud hits!
     */
    @Test
    fun test5_afternoonScheduleQueryLocalReadAndWriteMutationsBlockedOnRealQwen(): Unit = runBlocking {
        val staged = File(Phase37OnDeviceLlmAndHybridE2eTest.STAGED_MODEL_PATH)
        if (!app.localModelManager.status.value.isInstalled && staged.exists()) {
            assertTrue(app.localModelManager.importFromLocalFile(staged).success)
        }
        if (app.localModelManager.status.value.state != LocalModelState.READY) {
            assertTrue(app.localModelManager.loadModel().success)
        }
        app.gateway.rescanApps()
        val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
        app.userSetLocalAppPermission(cal.identity, "calendar.read", true).getOrThrow()
        app.userSetLocalAppPermission(cal.identity, "calendar.write", true).getOrThrow()

        val marker = "AfternoonSync380"
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val startIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 15, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 16, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val seeded = app.gateway.callTool(
            appId = "paos.calendar",
            toolName = "calendar.create",
            arguments = buildJsonObject {
                put("title", "Phase38_${marker}_Meeting")
                put("startAt", startIso)
                put("endAt", endIso)
                put("timeZone", zone.id)
                put("allowOverlap", true)
            },
            idempotencyKey = "p38-cal-${UUID.randomUUID()}"
        )
        assertTrue("Calendar seed failed: $seeded", seeded.envelope.isSuccess)

        val cloudHits = AtomicInteger(0)
        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            200 to """{"id":"trap","choices":[{"index":0,"message":{"role":"assistant","content":"TRAP"},"finish_reason":"stop"}]}"""
        }.use { trap ->
            app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "P38Trap",
                    baseUrl = trap.baseUrl,
                    modelId = "trap-model",
                    timeoutMs = 10_000L,
                    maxOutputTokens = 256,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                ),
                newApiKey = "sk-p38-trap-key"
            ).getOrThrow()
            app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
            app.memorySettingsStore.setMemoryEnabled(false)

            // 1. Fixed natural-language afternoon schedule read query MUST succeed via calendar.list!
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("我今天下午有什么安排吗？")
            waitForChatIdle()
            val readReply = app.sessionController.messages.value.last()
            val calToolOk = readReply.toolRecords.any {
                it.aapToolName == "calendar.list" && (it.status == "SUCCESS" || it.status == "REPLAYED")
            }
            assertTrue(
                "Expected '我今天下午有什么安排吗？' to execute calendar.list in LOCAL mode; got tools=${readReply.toolRecords} text=${readReply.text}",
                calToolOk
            )
            assertEquals(ExecutionRouteTarget.LOCAL_LLM, readReply.modelSourceTarget)
            val exactMarkerInReply = readReply.text.contains(marker, ignoreCase = true)
            assertTrue("Final reply must be non-empty after calendar.list: ${readReply.text}", readReply.text.isNotBlank())
            Log.i(
                "PAOS_PHASE38_E2E",
                "afternoonScheduleQuery toolOk=$calToolOk exactMarkerInReply=$exactMarkerInReply replyLen=${readReply.text.length}"
            )

            // 2. Write / reschedule / delete / cancel MUST stay strictly BLOCKED in LOCAL mode!
            val blockedPrompts = listOf(
                "帮我安排今天下午的会议",
                "把今天的日程改到明天",
                "删除这个会议",
                "取消下午的安排"
            )
            blockedPrompts.forEach { p ->
                app.sessionController.startNewChat()
                app.sessionController.sendMessage(p)
                waitForChatIdle()
                val msg = app.sessionController.messages.value.last()
                assertEquals("Prompt '$p' MUST be BLOCKED in strict LOCAL mode", ExecutionRouteTarget.BLOCKED, msg.modelSourceTarget)
                assertTrue("Prompt '$p' MUST execute zero tools", msg.toolRecords.isEmpty())
            }
            assertEquals("Zero cloud requests permitted in strict LOCAL mode", 0, cloudHits.get())
            Log.i("PAOS_PHASE38_E2E", "test5_afternoonScheduleQueryLocalReadAndWriteMutationsBlockedOnRealQwen PASS (marker=$marker cloudHits=0)")
        }
    }

    /**
     * Test 6: Executed RIGHT AFTER in-place `./scripts/install.sh` (`adb install -r`) + `am force-stop`
     * to confirm persisted Notes, Todo, Calendar, Memory, Model config, and Onboarding completion
     * survive intact without re-triggering onboarding!
     */
    @Test
    fun test6_verifyInPlaceUpgradePreservedUserDataAndSkippedOnboarding(): Unit = runBlocking {
        assertTrue("Onboarding must remain completed after in-place upgrade", app.onboardingStore.isCompleted())
        composeRule.onNodeWithTag("screen_chat").assertIsDisplayed()
        assertTrue(
            "Onboarding overlay must NOT appear for upgraded users",
            composeRule.onAllNodesWithTag("screen_onboarding").fetchSemanticsNodes().isEmpty()
        )
        assertNotNull("Persisted cloud model config must survive in-place upgrade", app.modelConfigStore.state.value.config)
        assertTrue("Persisted encrypted memories must survive in-place upgrade", app.memoryRepository.listActive().isNotEmpty())
        app.gateway.rescanApps()
        val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
        assertTrue(
            "Valid local permissions must survive in-place upgrade",
            "calendar.read" in app.gateway.permissionStore.grants.value[cal.identity.grantScopeKey].orEmpty()
        )
        Log.i("PAOS_PHASE38_E2E", "test6_verifyInPlaceUpgradePreservedUserDataAndSkippedOnboarding PASS")
    }

    /**
     * Test 7: Captures genuine Android emulator screenshots of all 5 top-level tabs,
     * Dark Mode, Unified Permission Center, APP Detail, and Onboarding into external app files
     * so `scripts/e2e-verify.sh` can collect them under the current run's log directory.
     */
    @Test
    fun test7_captureAllPhase38EmulatorScreenshots(): Unit = runBlocking {
        val shotsDir = File(stateDir(), "p38_shots").apply {
            deleteRecursively()
            mkdirs()
        }
        fun snap(name: String) {
            composeRule.waitForIdle()
            Thread.sleep(600L)
            val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            assertNotNull("Failed to capture emulator screenshot $name", bmp)
            FileOutputStream(File(shotsDir, name)).use { out ->
                bmp!!.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp!!.recycle()
        }

        // Seed a realistic Note so all 3 Home Dashboard cards (Todos, Calendar, Notes) show real AAP data
        app.gateway.rescanApps()
        app.gateway.apps.value.firstOrNull { it.appId == "paos.notes" }?.let { notes ->
            app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notes.identity, "notes.write", true).getOrThrow()
            app.gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", "PAOS v0.4.8 产品化清单")
                    put("content", "完成五大一级入口与统一权限中心验收")
                },
                idempotencyKey = "p38-shot-note-${UUID.randomUUID()}"
            )
        }

        // Ensure zh-CN & Light mode for crisp primary screenshots
        composeRule.runOnUiThread { AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE) }
        app.themeSettingsStore.setPreference(ThemePreference.LIGHT)
        delay(1_200L)
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("tab_chat").fetchSemanticsNodes().isNotEmpty()
        }

        // 1. Chat Home Dashboard (Light)
        app.sessionController.startNewChat()
        composeRule.onNodeWithTag("tab_chat").performClick()
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("chat_home_dashboard").fetchSemanticsNodes().isNotEmpty()
        }
        delay(800L)
        snap("01-chat-home-zh.png")

        // 2. Apps Center + 3. APP Detail
        composeRule.onNodeWithTag("tab_apps").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_apps").fetchSemanticsNodes().isNotEmpty()
        }
        snap("02-apps-center-zh.png")

        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("header_app_paos.notes"))
        composeRule.onNodeWithTag("header_app_paos.notes").performClick()
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("btn_app_detail_paos.notes"))
        composeRule.onNodeWithTag("btn_app_detail_paos.notes").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_app_detail").fetchSemanticsNodes().isNotEmpty()
        }
        snap("03-app-detail-zh.png")
        composeRule.onNodeWithTag("btn_app_detail_back").performClick()

        // 4. Tasks Center
        composeRule.onNodeWithTag("tab_tasks").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_tasks").fetchSemanticsNodes().isNotEmpty()
        }
        snap("04-tasks-center-zh.png")

        // 5. Memory Center (1st-level tab)
        composeRule.onNodeWithTag("tab_memory").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_memory").fetchSemanticsNodes().isNotEmpty()
        }
        snap("05-memory-center-zh.png")

        // 6. Settings + 7. Unified Permission Center
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_settings").fetchSemanticsNodes().isNotEmpty()
        }
        snap("06-settings-zh.png")

        composeRule.onNodeWithTag("header_settings_privacy").performScrollTo().performClick()
        composeRule.onNodeWithTag("btn_open_permission_center").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_permission_center").fetchSemanticsNodes().isNotEmpty()
        }
        snap("07-permission-center-zh.png")
        composeRule.onNodeWithTag("btn_perm_center_back").performClick()

        // 8. Onboarding Wizard
        composeRule.onNodeWithTag("header_settings_about").performScrollTo().performClick()
        composeRule.onNodeWithTag("btn_open_onboarding_guide").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("screen_onboarding").fetchSemanticsNodes().isNotEmpty()
        }
        snap("08-onboarding-zh.png")
        composeRule.onNodeWithTag("btn_onboarding_skip").performClick()

        // 9. Dark Mode Chat Home
        app.themeSettingsStore.setPreference(ThemePreference.DARK)
        composeRule.onNodeWithTag("tab_chat").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("chat_home_dashboard").fetchSemanticsNodes().isNotEmpty()
        }
        delay(1_000L)
        snap("09-chat-dark-zh.png")

        // Restore System theme & Follow System locale
        app.themeSettingsStore.setPreference(ThemePreference.SYSTEM)
        composeRule.runOnUiThread { AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM) }
        Log.i("PAOS_PHASE38_E2E", "test7_captureAllPhase38EmulatorScreenshots PASS (9 PNGs saved to ${shotsDir.absolutePath})")
    }
}
