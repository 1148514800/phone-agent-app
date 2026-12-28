package com.paos.gateway

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedPrefsPermissionStoreTest {
    private val app = TrustedAppIdentity(
        transportKind = TrustedAppIdentity.TRANSPORT_ANDROID_BINDER,
        principalId = "pkg=com.paos.notes;cert=certA",
        appId = "paos.notes"
    )

    @Test
    fun failedMutationsThrowAndDoNotLeakToStateOrLaterCommits() {
        val prefs = TestPrefs()
        val store = SharedPrefsPermissionStore { prefs }
        assertFalse(store.loadFailed)
        store.grant(app, "notes.read")
        val before = store.grants.value
        val epochBefore = store.revocationEpoch(app)
        for (operation in listOf<() -> Unit>(
            { store.grant(app, "notes.write") },
            { store.revoke(app, "notes.read") },
            { store.revokeAll(app) }
        )) {
            prefs.failNextCommit = true
            assertThrows(IllegalStateException::class.java) { operation() }
            assertEquals(before, store.grants.value)
            assertEquals(epochBefore, store.revocationEpoch(app))
            assertEquals(before, SharedPrefsPermissionStore { prefs }.grants.value)
        }
        store.grant(app.copy(principalId = "other"), "notes.write")
        assertEquals(epochBefore, store.revocationEpoch(app))
        val restarted = SharedPrefsPermissionStore { TestPrefs(prefs.disk) }
        assertEquals(setOf("notes.read"), restarted.grantedFor(app))
        assertEquals(store.grants.value, restarted.grants.value)
        store.revokeAll(app)
        assertEquals(epochBefore + 1L, store.revocationEpoch(app))
        assertTrue(SharedPrefsPermissionStore { TestPrefs(prefs.disk) }.grantedFor(app).isEmpty())
    }

    @Test
    fun unreadableOrPartiallyCorruptSnapshotCannotMasqueradeAsEmptyInstall() {
        val valid = "grant_scope:${app.grantScopeKey}" to setOf("notes.read")
        val invalidKey = "grant_scope:${app.copy(principalId = "other").grantScopeKey}"
        val unreadable = listOf(
            SharedPrefsPermissionStore { error("Cannot open") },
            SharedPrefsPermissionStore { TestPrefs().apply { failRead = true } },
            SharedPrefsPermissionStore { TestPrefs(mapOf(valid, invalidKey to "bad type")) },
            SharedPrefsPermissionStore { TestPrefs(mapOf(valid, invalidKey to setOf(1))) },
            SharedPrefsPermissionStore { TestPrefs(mapOf(valid, "grant_scope:invalid" to setOf("notes.write"))) }
        )
        for (store in unreadable) {
            assertTrue(store.loadFailed)
            assertTrue(store.grants.value.isEmpty())
            assertThrows(IllegalStateException::class.java) { store.grant(app, "notes.read") }
            assertThrows(IllegalStateException::class.java) { store.revokeAll(app) }
        }
    }

    /** Android updates the process cache first, then flushes the entire map, even on unrelated edits. */
    private class TestPrefs(initial: Map<String, Any> = emptyMap()) : SharedPreferences {
        private val memory = initial.toMutableMap()
        var disk = initial
        var failRead = false
        var failNextCommit = false

        override fun getAll(): MutableMap<String, *> {
            check(!failRead)
            return memory.toMutableMap()
        }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val next = memory.toMutableMap()
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply {
                next[key] = checkNotNull(values).toSet()
            }
            override fun remove(key: String) = apply { next.remove(key) }
            override fun commit(): Boolean {
                memory.clear()
                memory.putAll(next)
                if (failNextCommit) {
                    failNextCommit = false
                    return false
                }
                disk = memory.toMap()
                return true
            }
            override fun apply(): Unit = error("Expected synchronous commit")
            override fun clear(): SharedPreferences.Editor = error("Unexpected clear")
            override fun putString(key: String, value: String?): SharedPreferences.Editor = error("Unexpected putString")
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = error("Unexpected putInt")
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = error("Unexpected putLong")
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = error("Unexpected putFloat")
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = error("Unexpected putBoolean")
        }

        override fun getString(key: String, defValue: String?): String? = error("Unexpected getString")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = error("Unexpected getStringSet")
        override fun getInt(key: String, defValue: Int): Int = error("Unexpected getInt")
        override fun getLong(key: String, defValue: Long): Long = error("Unexpected getLong")
        override fun getFloat(key: String, defValue: Float): Float = error("Unexpected getFloat")
        override fun getBoolean(key: String, defValue: Boolean): Boolean = error("Unexpected getBoolean")
        override fun contains(key: String) = memory.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
