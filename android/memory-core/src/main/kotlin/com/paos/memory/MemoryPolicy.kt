package com.paos.memory

import com.paos.protocol.DataClassification

data class ForegroundMemoryAccessResult(
    val authorized: List<MemoryEntry>,
    val requiringConfirmation: List<MemoryEntry>,
    val blocked: List<Pair<MemoryEntry, String>>,
    val usedGrantIds: Set<String>,
    val usedOneTimeGrant: Boolean
)

/**
 * Independent authorization policy for Long-Term Memory (Phase 3.6 Section 11).
 *
 * Security invariants:
 * 1. Memory permissions are completely independent of Notes, Todo, and Calendar tool permissions.
 * 2. Creating a memory NEVER implicitly grants cloud model upload (default DENY).
 * 3. Foreground cloud use is bound to exact `(memoryId, memoryRevision, providerFingerprint)`.
 * 4. Background proactive tasks NEVER inherit foreground memory grants; they require explicit
 *    per-task grants bound to `(taskId, taskRevision, memoryId, memoryRevision, providerFingerprint)`.
 * 5. `SENSITIVE` classification and entries failing [MemorySecretGuard] are strictly denied cloud transmission.
 */
class MemoryPolicy {

    fun isEligibleForLocalUse(entry: MemoryEntry, nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        if (!entry.isActiveAt(nowEpochMs)) return false
        if (!MemorySecretGuard.checkEntry(entry).allowed) return false
        return true
    }

    fun evaluateForegroundCloudAccess(
        retrieved: List<MemoryEntry>,
        providerFingerprint: String,
        grants: List<MemoryGrant>,
        oneTimeApprovedTokens: Set<String> = emptySet(),
        nowEpochMs: Long = System.currentTimeMillis(),
        persistentGrantValidator: (MemoryEntry) -> Boolean = { false }
    ): ForegroundMemoryAccessResult {
        if (providerFingerprint.isBlank()) {
            return ForegroundMemoryAccessResult(
                authorized = emptyList(),
                requiringConfirmation = emptyList(),
                blocked = retrieved.map { it to "PROVIDER_FINGERPRINT_MISSING" },
                usedGrantIds = emptySet(),
                usedOneTimeGrant = false
            )
        }

        val authorized = mutableListOf<MemoryEntry>()
        val needingConfirm = mutableListOf<MemoryEntry>()
        val blocked = mutableListOf<Pair<MemoryEntry, String>>()
        val usedGrantIds = LinkedHashSet<String>()
        var usedOneTime = false

        for (entry in retrieved) {
            if (!entry.isActiveAt(nowEpochMs)) {
                blocked.add(entry to "MEMORY_NOT_ACTIVE")
                continue
            }
            if (entry.dataClassification == DataClassification.SENSITIVE) {
                blocked.add(entry to "SENSITIVE_MEMORY_CLOUD_PROHIBITED")
                continue
            }
            val secretCheck = MemorySecretGuard.checkEntry(entry)
            if (!secretCheck.allowed) {
                blocked.add(entry to (secretCheck.reasonCode ?: "SECRET_CONTENT_PROHIBITED"))
                continue
            }

            val token = foregroundApprovalToken(entry.memoryId, entry.revision, providerFingerprint)
            if (token in oneTimeApprovedTokens) {
                authorized.add(entry)
                usedOneTime = true
                continue
            }

            val matchingGrant = grants.firstOrNull { g ->
                g.enabled && !g.oneTimeOnly &&
                    g.scope == MemoryGrantScope.FOREGROUND_CLOUD &&
                    g.taskId == null && g.taskRevision == null &&
                    g.grantId == foregroundGrantId(entry.memoryId, providerFingerprint) &&
                    g.memoryId == entry.memoryId &&
                    g.memoryRevision == entry.revision &&
                    g.providerFingerprint == providerFingerprint
            }
            // A persisted "one time" row is not proof of consent for this run.
            if (matchingGrant != null && runCatching { persistentGrantValidator(entry) }.getOrDefault(false)) {
                authorized.add(entry)
                usedGrantIds.add(matchingGrant.grantId)
            } else {
                needingConfirm.add(entry)
            }
        }

        return ForegroundMemoryAccessResult(
            authorized = authorized,
            requiringConfirmation = needingConfirm,
            blocked = blocked,
            usedGrantIds = usedGrantIds,
            usedOneTimeGrant = usedOneTime
        )
    }

    /**
     * Evaluates strictly task-bound background memories for an AI scheduled task (Phase 3.6 Section 11.3 & 13).
     * NEVER inherits foreground grants and NEVER auto-retrieves unselected memories!
     */
    fun filterAuthorizedForBackgroundTask(
        allMemories: List<MemoryEntry>,
        taskId: String,
        taskRevision: Int,
        providerFingerprint: String,
        grants: List<MemoryGrant>,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Pair<List<MemoryEntry>, Set<String>> {
        if (taskId.isBlank() || providerFingerprint.isBlank()) return emptyList<MemoryEntry>() to emptySet()

        val validGrants = grants.filter { g ->
            g.enabled &&
                g.scope == MemoryGrantScope.BACKGROUND_TASK &&
                g.taskId == taskId &&
                g.taskRevision == taskRevision &&
                g.providerFingerprint == providerFingerprint &&
                !g.oneTimeOnly
        }
        if (validGrants.isEmpty()) return emptyList<MemoryEntry>() to emptySet()

        val byId = allMemories.associateBy { it.memoryId }
        val allowedEntries = mutableListOf<MemoryEntry>()
        val usedGrantIds = LinkedHashSet<String>()

        for (grant in validGrants) {
            val entry = byId[grant.memoryId] ?: continue
            if (!entry.isActiveAt(nowEpochMs)) continue
            if (entry.revision != grant.memoryRevision) continue
            if (entry.dataClassification == DataClassification.SENSITIVE) continue
            if (!MemorySecretGuard.checkEntry(entry).allowed) continue
            allowedEntries.add(entry)
            usedGrantIds.add(grant.grantId)
        }
        return allowedEntries.take(MemoryRetriever.HARD_MAX_RESULTS) to usedGrantIds
    }

    companion object {
        fun foregroundGrantId(memoryId: String, providerFingerprint: String): String =
            "fg:$memoryId:$providerFingerprint"

        fun backgroundGrantId(taskId: String, taskRevision: Int, memoryId: String, providerFingerprint: String): String =
            "bg:$taskId:r$taskRevision:$memoryId:$providerFingerprint"

        fun foregroundApprovalToken(memoryId: String, revision: Int, providerFingerprint: String): String =
            "$memoryId:r$revision:$providerFingerprint"
    }
}
