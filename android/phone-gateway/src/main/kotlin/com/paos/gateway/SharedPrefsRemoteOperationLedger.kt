package com.paos.gateway

import android.content.Context
import com.paos.agent.core.PersistedRemoteOpRecord
import com.paos.agent.core.RemoteOperationLedger
import com.paos.protocol.AapCodec
import kotlinx.serialization.Serializable

@Serializable
private data class StoredRemoteOpLedger(
    val records: List<PersistedRemoteOpRecord>
)

/**
 * SharedPreferences-backed [RemoteOperationLedger] for Android Phone Gateway (Phase 3.1 Section 4).
 *
 * - Persists ONLY privacy-safe metadata (SHA-256 hashes & identity bindings — NEVER private argument plaintext).
 * - Uses synchronous `commit()` so persistence failures immediately return `false` (default-deny).
 * - Fails closed on corrupt JSON.
 */
class SharedPrefsRemoteOperationLedger(context: Context) : RemoteOperationLedger {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private fun PersistedRemoteOpRecord.matches(caller: String, scope: String, tool: String, key: String) =
        callerNamespace == caller && targetGrantScopeKey == scope && aapToolName == tool && idempotencyKey == key

    override fun find(
        callerNamespace: String, targetGrantScopeKey: String, aapToolName: String, idempotencyKey: String
    ): PersistedRemoteOpRecord? = synchronized(prefs) {
        val rows = checkNotNull(loadRecordsLocked()) { "Remote operation ledger unreadable" }
        rows.lastOrNull { it.matches(callerNamespace, targetGrantScopeKey, aapToolName, idempotencyKey) }
    }

    override fun save(record: PersistedRemoteOpRecord): Boolean = synchronized(prefs) {
        val current = loadRecordsLocked() ?: return@synchronized false
        val remaining = current.filterNot {
            it.matches(record.callerNamespace, record.targetGrantScopeKey, record.aapToolName, record.idempotencyKey)
        }
        saveLocked((remaining + record).takeLast(MAX_ENTRIES))
    }

    override fun remove(
        callerNamespace: String, targetGrantScopeKey: String, aapToolName: String, idempotencyKey: String
    ) = removeMatching { it.matches(callerNamespace, targetGrantScopeKey, aapToolName, idempotencyKey) }

    override fun revokeForDevice(peerDeviceId: String) = removeMatching { it.peerDeviceId == peerDeviceId }

    private fun removeMatching(matches: (PersistedRemoteOpRecord) -> Boolean) {
        synchronized(prefs) {
            val current = loadRecordsLocked() ?: return
            val next = current.filterNot(matches)
            if (next.size != current.size) saveLocked(next)
        }
    }

    private fun saveLocked(records: List<PersistedRemoteOpRecord>): Boolean {
        val raw = AapCodec.json.encodeToString(StoredRemoteOpLedger.serializer(), StoredRemoteOpLedger(records))
        return prefs.edit().putString(KEY_LEDGER, raw).commit()
    }

    /** Missing storage is an empty ledger. Corruption blocks use and must not be overwritten. */
    private fun loadRecordsLocked(): List<PersistedRemoteOpRecord>? = runCatching {
        val raw = prefs.getString(KEY_LEDGER, null) ?: return emptyList()
        AapCodec.json.decodeFromString(StoredRemoteOpLedger.serializer(), raw).records
    }.getOrNull()

    companion object {
        private const val PREFS_NAME = "paos_remote_op_ledger"
        private const val KEY_LEDGER = "ledger_json"
        private const val MAX_ENTRIES = 256
    }
}
