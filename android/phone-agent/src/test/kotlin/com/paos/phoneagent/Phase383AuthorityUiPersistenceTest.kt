package com.paos.phoneagent

import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSharedPreferences
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.phoneagent.ui.ThemeSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase383AuthorityUiPersistenceTest {
    @Test
    fun missingPreferencesNeverAuthorize() {
        val settings = ThemeSettingsStore(null)
        for (level in ExecutionAuthorityLevel.entries) {
            assertTrue(settings.setAuthorityLevel(level).isFailure)
            assertEquals(ExecutionAuthorityLevel.STANDARD, settings.authorityLevel.value)
            assertNotNull(settings.authorityPersistenceError.value)
        }
    }

    @Test
    fun failedAcknowledgmentKeepsNoticeAndRetryWritesFreshState() {
        val prefs = FakeSharedPreferences()
        val initial = ThemeSettingsStore(null, prefs)
        assertTrue(initial.setAuthorityLevel(ExecutionAuthorityLevel.FULL_AUTONOMOUS).isSuccess)
        val restarted = prefs.simulateProcessRestart()
        val settings = ThemeSettingsStore(null, restarted)
        restarted.failNextCommit.set(true)
        assertFalse(settings.dismissFullAutonomousReconfirmation())
        assertTrue(settings.needsFullAutonomousReconfirmation.value)
        assertNotNull(settings.authorityPersistenceError.value)
        val dirtyMap = restarted.getAll().toMap()
        assertTrue(ThemeSettingsStore(null, restarted.simulateProcessRestart()).needsFullAutonomousReconfirmation.value)

        assertTrue(settings.dismissFullAutonomousReconfirmation())
        assertFalse(settings.needsFullAutonomousReconfirmation.value)
        // An identical write may be treated as a no-op after SharedPreferences has
        // already updated its in-memory map in the failing commit.
        assertNotEquals(dirtyMap, restarted.rawDiskMap())
        assertFalse(ThemeSettingsStore(null, restarted.simulateProcessRestart()).needsFullAutonomousReconfirmation.value)
    }

    @Test
    fun failedAutoWriteSelectionDoesNotLeaveAnElevatedInMemoryPreference() {
        val prefs = FakeSharedPreferences()
        val settings = ThemeSettingsStore(null, prefs)
        prefs.failAllCommits.set(true)
        assertTrue(settings.setAuthorityLevel(ExecutionAuthorityLevel.AUTO_APPROVE_WRITES).isFailure)
        assertEquals(ExecutionAuthorityLevel.STANDARD, ThemeSettingsStore(null, prefs).authorityLevel.value)
    }
}
