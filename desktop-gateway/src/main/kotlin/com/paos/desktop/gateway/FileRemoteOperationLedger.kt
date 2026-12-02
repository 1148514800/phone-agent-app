package com.paos.desktop.gateway

import com.paos.agent.core.InMemoryRemoteOperationLedger
import com.paos.agent.core.PersistedRemoteOpRecord
import com.paos.agent.core.RemoteOperationLedger
import com.paos.network.AtomicLockedFile
import com.paos.protocol.AapCodec
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
private data class RemoteOpLedgerFile(
    val records: List<PersistedRemoteOpRecord> = emptyList()
)

/**
 * Cross-process atomic file-backed [RemoteOperationLedger] for Desktop Gateway (Phase 3.1 Section 4).
 *
 * Security invariants:
 * - Stores ONLY privacy-safe metadata (hashes & identity bindings — NEVER private argument plaintext).
 * - Uses [AtomicLockedFile] (`0600` + fsync + atomic rename + file lock).
 * - Fails closed on corrupt files or persistence failures (`save` returns `false`, aborting dispatch).
 */
class FileRemoteOperationLedger(
    private val file: File
) : RemoteOperationLedger {

    override fun find(
        callerNamespace: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        idempotencyKey: String
    ): PersistedRemoteOpRecord? {
        val raw = runCatching { AtomicLockedFile.readTextLocked(file) }.getOrNull() ?: return null
        val records = runCatching {
            AapCodec.json.decodeFromString(RemoteOpLedgerFile.serializer(), raw).records
        }.getOrNull() ?: return null
        val targetKey = InMemoryRemoteOperationLedger.ledgerKey(
            callerNamespace,
            targetGrantScopeKey,
            aapToolName,
            idempotencyKey
        )
        return records.lastOrNull {
            InMemoryRemoteOperationLedger.ledgerKey(
                it.callerNamespace,
                it.targetGrantScopeKey,
                it.aapToolName,
                it.idempotencyKey
            ) == targetKey
        }
    }

    override fun save(record: PersistedRemoteOpRecord): Boolean {
        return runCatching {
            AtomicLockedFile.updateAtomically(file) { raw ->
                val current = if (raw.isNullOrBlank()) {
                    emptyList()
                } else {
                    AapCodec.json.decodeFromString(RemoteOpLedgerFile.serializer(), raw).records
                }
                val newKey = InMemoryRemoteOperationLedger.ledgerKey(
                    record.callerNamespace,
                    record.targetGrantScopeKey,
                    record.aapToolName,
                    record.idempotencyKey
                )
                val filtered = current.filterNot {
                    InMemoryRemoteOperationLedger.ledgerKey(
                        it.callerNamespace,
                        it.targetGrantScopeKey,
                        it.aapToolName,
                        it.idempotencyKey
                    ) == newKey
                }
                val next = (filtered + record).takeLast(MAX_ENTRIES)
                next to AapCodec.json.encodeToString(RemoteOpLedgerFile.serializer(), RemoteOpLedgerFile(next))
            }
            true
        }.getOrDefault(false)
    }

    override fun revokeForDevice(peerDeviceId: String) {
        runCatching {
            AtomicLockedFile.updateAtomically(file) { raw ->
                val current = if (raw.isNullOrBlank()) {
                    emptyList()
                } else {
                    runCatching {
                        AapCodec.json.decodeFromString(RemoteOpLedgerFile.serializer(), raw).records
                    }.getOrDefault(emptyList())
                }
                val next = current.filterNot { it.peerDeviceId == peerDeviceId }
                next to AapCodec.json.encodeToString(RemoteOpLedgerFile.serializer(), RemoteOpLedgerFile(next))
            }
        }
    }

    companion object {
        private const val MAX_ENTRIES = 256
    }
}
