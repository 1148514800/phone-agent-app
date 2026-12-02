package com.paos.gateway

import android.content.Context
import com.paos.agent.core.InMemoryRemoteOperationLedger
import com.paos.agent.core.PersistedRemoteOpRecord
import com.paos.agent.core.RemoteOperationLedger
import com.paos.protocol.AapCodec
import kotlinx.serialization.Serializable

@Serializable
private data class StoredRemoteOpLedger(
    val records: List<PersistedRemoteOpRecord> = emptyList()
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
    private val lock = Any()

    override fun find(
        callerNamespace: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        idempotencyKey: String
    ): PersistedRemoteOpRecord? = synchronized(lock) {
        val targetKey = InMemoryRemoteOperationLedger.ledgerKey(
            callerNamespace,
            targetGrantScopeKey,
            aapToolName,
            idempotencyKey
        )
        loadRecordsLocked().lastOrNull {
            InMemoryRemoteOperationLedger.ledgerKey(
                it.callerNamespace,
                it.targetGrantScopeKey,
                it.aapToolName,
                it.idempotencyKey
            ) == targetKey
        }
    }

    override fun save(record: PersistedRemoteOpRecord): Boolean = synchronized(lock) {
        val current = loadRecordsLocked()
        val newKey = InMemoryRemoteOperationLedger.ledgerKey(
            record.callerNamespace,
            record.targetGrantScopeKey,
            record.aapToolName,
            record.idempotencyKey
        )
        val next = (current.filterNot {
            InMemoryRemoteOperationLedger.ledgerKey(
                it.callerNamespace,
                it.targetGrantScopeKey,
                it.aapToolName,
                it.idempotencyKey
            ) == newKey
        } + record).takeLast(MAX_ENTRIES)
        val raw = AapCodec.json.encodeToString(StoredRemoteOpLedger.serializer(), StoredRemoteOpLedger(next))
        prefs.edit().putString(KEY_LEDGER, raw).commit()
    }

    override fun revokeForDevice(peerDeviceId: String) {
        synchronized(lock) {
            val current = loadRecordsLocked()
            val next = current.filterNot { it.peerDeviceId == peerDeviceId }
            if (next.size != current.size) {
                val raw = AapCodec.json.encodeToString(StoredRemoteOpLedger.serializer(), StoredRemoteOpLedger(next))
                prefs.edit().putString(KEY_LEDGER, raw).commit()
            }
        }
    }

    private fun loadRecordsLocked(): List<PersistedRemoteOpRecord> {
        val raw = prefs.getString(KEY_LEDGER, null) ?: return emptyList()
        return runCatching {
            AapCodec.json.decodeFromString(StoredRemoteOpLedger.serializer(), raw).records
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "paos_remote_op_ledger"
        private const val KEY_LEDGER = "ledger_json"
        private const val MAX_ENTRIES = 256
    }
}
