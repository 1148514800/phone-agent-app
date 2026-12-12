package com.paos.phoneagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.gateway.AppConnectionStatus
import com.paos.phoneagent.security.GrantOrigin
import com.paos.phoneagent.security.LedgerHealth
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.phoneagent.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 3.8.2 Android Instrumentation E2E Verification:
 * 1. Unified BuildConfig AAP APP_VERSION parity across Notes (0.1.4), Todo (0.1.3), Calendar (0.1.3).
 * 2. Real on-device Full Autonomous permission lifecycle (preserve USER_GRANTED, reclaim AUTONOMOUS_GRANTED,
 *    honor active user revocation override, zero permanent cloud egress grants created).
 * 3. Simple Mode safety invariant: FULL_AUTONOMOUS warning banner remains visible even when Simple Mode is ON.
 */
@RunWith(AndroidJUnit4::class)
class Phase382AuthorityAndBannerE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app: PhoneAgentApplication
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication

    @After
    fun tearDown() = runBlocking {
        app.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.STANDARD).getOrThrow()
        app.themeSettingsStore.setSimpleMode(false)
        Unit
    }

    @Test
    fun phase382_versionParity_authorityLifecycle_andSimpleModeBannerVisible() = runBlocking {
        composeRule.waitUntil(10_000L) { app.autonomousGrantLedger.health.value == LedgerHealth.READY }
        val apps = app.gateway.rescanApps()
        val notes = apps.firstOrNull { it.appId == "paos.notes" }
        val todo = apps.firstOrNull { it.appId == "paos.todo" }
        val calendar = apps.firstOrNull { it.appId == "paos.calendar" }

        assertNotNull("PAOS Notes must be discovered", notes)
        assertNotNull("PAOS Todo must be discovered", todo)
        assertNotNull("PAOS Calendar must be discovered", calendar)
        assertEquals(AppConnectionStatus.CONNECTED, notes!!.status)
        assertEquals(AppConnectionStatus.CONNECTED, todo!!.status)
        assertEquals(AppConnectionStatus.CONNECTED, calendar!!.status)

        // 1. Unified Gradle BuildConfig version parity between APK and AAP describe
        assertEquals("0.4.8.3", BuildConfig.VERSION_NAME)
        assertEquals(18, BuildConfig.VERSION_CODE)
        assertEquals("0.1.4", notes.appVersion)
        assertEquals("0.1.3", todo.appVersion)
        assertEquals("0.1.3", calendar.appVersion)

        // 2. Real Full Autonomous lifecycle with user grant preservation + revocation override
        app.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.STANDARD).getOrThrow()
        // Run first on the freshly installed emulator. Revoking Todo here would itself create a veto.
        assertFalse(app.gateway.permissionStore.isGranted(todo.identity, "todo.read"))
        assertFalse(app.autonomousGrantLedger.isAppPermRevokedByUser(todo.identity.grantScopeKey, "todo.read"))
        assertTrue(app.cloudEgressStore.grants.value.isEmpty())

        // User explicitly grants notes.write BEFORE Full Autonomous
        app.userSetLocalAppPermission(notes.identity, "notes.write", true).getOrThrow()
        assertEquals(
            GrantOrigin.USER_GRANTED,
            app.autonomousGrantLedger.originOfAppPerm(notes.identity.grantScopeKey, "notes.write")
        )

        // User actively revokes notes.read BEFORE Full Autonomous
        app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
        app.userSetLocalAppPermission(notes.identity, "notes.read", false).getOrThrow()

        // Enable Full Autonomous -> grants todo.* & notes.delete, preserves notes.write, skips revoked notes.read!
        assertTrue(app.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.FULL_AUTONOMOUS).isSuccess)
        assertTrue(app.gateway.permissionStore.isGranted(notes.identity, "notes.write"))
        assertTrue(app.gateway.permissionStore.isGranted(todo.identity, "todo.read"))
        assertEquals(
            GrantOrigin.AUTONOMOUS_GRANTED,
            app.autonomousGrantLedger.originOfAppPerm(todo.identity.grantScopeKey, "todo.read")
        )
        assertFalse(
            "User-revoked notes.read MUST NOT be re-granted by Full Autonomous",
            app.gateway.permissionStore.isGranted(notes.identity, "notes.read")
        )
        assertTrue(
            "Full Autonomous MUST NOT create permanent CloudEgressStore grants",
            app.cloudEgressStore.grants.value.isEmpty()
        )

        // 3. Simple Mode ON + Full Autonomous ON -> safety banner MUST remain displayed!
        app.themeSettingsStore.setSimpleMode(true)
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("banner_chat_authority_mode").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("banner_chat_authority_mode").assertIsDisplayed()

        // 4. Disable Full Autonomous -> reclaims todo.*, preserves USER_GRANTED notes.write!
        assertTrue(app.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.STANDARD).isSuccess)
        assertTrue("User-granted notes.write MUST survive downgrade", app.gateway.permissionStore.isGranted(notes.identity, "notes.write"))
        assertFalse("Autonomous todo.read MUST be reclaimed", app.gateway.permissionStore.isGranted(todo.identity, "todo.read"))
        assertFalse(app.autonomousGrantLedger.hasPendingCleanup())
    }
}
