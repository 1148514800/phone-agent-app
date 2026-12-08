package com.paos.phoneagent.security

/**
 * In-memory-only transient draft holder for an unsaved API Key input (Phase 3.3 Section 10.2).
 *
 * Security invariants:
 * - Lives strictly in volatile process RAM (NEVER written to Android SavedState Bundle,
 *   SharedPreferences, disk, or logs).
 * - Preserves an in-progress API Key entry across Activity recreation (e.g., language switch)
 *   within the same process, and zeroes the backing CharArray immediately when cleared or saved.
 */
class TransientApiKeyDraftStore {
    private val lock = Any()
    private var buffer: CharArray? = null

    fun peek(): String = synchronized(lock) {
        buffer?.concatToString().orEmpty()
    }

    fun update(value: String) = synchronized(lock) {
        buffer?.fill('\u0000')
        buffer = if (value.isEmpty()) null else value.toCharArray()
    }

    fun clear() = synchronized(lock) {
        buffer?.fill('\u0000')
        buffer = null
    }
}
