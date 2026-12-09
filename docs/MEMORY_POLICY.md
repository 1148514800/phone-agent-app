# PAOS Long-Term Memory Security & Authorization Policy (`v0.4.6`)

## 1. Core Security Principles

1. **Explicit User Confirmation Only**: Neither foreground chat nor background tasks may silently persist long-term memories. Every candidate from natural-language instructions or `"Save as Memory"` requires explicit user review and confirmation.
2. **Zero Permission Elevation**: Long-term memories are strictly **untrusted user reference data** (`[UNTRUSTED_USER_MEMORY_REFERENCE_ONLY]`). Memory content can NEVER:
   - override system instructions or current user requests,
   - grant or elevate Notes / Todo / Calendar / remote-device permissions,
   - bypass `SecureToolExecutor` write approval or background `readOnlyOnly = true` enforcement, or
   - trigger embedded tool calls or autonomous writes.
3. **Secret & Credential Exclusion**: `MemorySecretGuard` blocks API keys, Bearer/access tokens, JWTs, private key headers, passwords, OTP/verification codes, and financial card numbers before storage and again before cloud eligibility.
4. **Encrypted At Rest, Zero Plaintext Index**: `subject`, `content`, `tags`, and `sourceReference` are encrypted in `paos_memory.db` via Android Keystore AES-256-GCM with per-field AADs. Decryption failures raise explicit errors (`MemoryCryptoException`) and never fall back to plaintext. System backup remains disabled (`android:allowBackup="false"`).

## 2. Three-Tier Independent Memory Authorization

Memory authorization is completely independent of Notes, Todo, and Calendar tool permissions.

| Tier | Default | Exact Binding | Inheritance |
|---|---|---|---|
| **Local Use** | Enabled for `ACTIVE` non-expired non-secret entries (subject to global Memory switch) | On-device retrieval & local listing | N/A (never leaves device) |
| **Foreground Cloud Model** | **DENY** | `(memoryId, memoryRevision, providerFingerprint, scope=FOREGROUND_CLOUD)` or explicit `ALLOW_ONCE` for the single turn | Never auto-granted on creation; invalidated on revision change or provider switch |
| **Background Proactive AI Task** | **OFF** | `(taskId, taskRevision, memoryId, memoryRevision, providerFingerprint, scope=BACKGROUND_TASK)` | **NEVER** inherits foreground memory grants; requires explicit per-task selection & Authorization Review |

`DataClassification.SENSITIVE` memories are unconditionally denied cloud transmission in both foreground and background modes.

## 3. Revision Control & Conflict Handling

- Every `MemoryEntry` carries a monotonic integer `revision`.
- Updates require `expectedRevision` matching inside a Room transaction (`UPDATE ... WHERE memoryId = :id AND revision = :expectedRevision`).
- Successful updates increment `revision` and immediately call `revokeStaleGrantsForMemoryRevision(memoryId, newRevision)`, forcing explicit re-authorization before the updated memory can be sent to any cloud model or background task.
- When a new candidate conflicts with an existing `ACTIVE` memory (e.g., evening running -> morning running), the user explicitly chooses: **Update Existing**, **Keep Existing**, **Save as New**, or **Supersede Old & Save New**.

## 4. Live Revocation, Deletion & Provenance Cascade

Every cloud model turn re-verifies live memory status, revision, and grants via `livePolicyRecheck`.

When a memory is **revoked**, **disabled**, **updated**, or **permanently deleted**:
1. **Active Runs**: Affected foreground chat runs and proactive AI tasks are immediately cancelled before the next HTTP request; in-flight streaming buffers are cleared without persisting partial text.
2. **Short-Term Context**: Reusable `sessionHistory` messages referencing the revoked/old-revision memory (or any `oneTimeMemoryScoped` turn) are immediately scrubbed.
3. **Persisted Derived Outputs**:
   - `SessionRepository.redactDerivedHistoryForRevokedMemory` redacts affected assistant messages (and in-flight `STREAMING` placeholders) in `paos_sessions.db` via `memoryProvenanceCsv`, keeping unrelated history and user/app data untouched.
   - `ScheduleRepository.redactRunsForRevokedMemory` redacts affected proactive run summaries in `paos_proactive.db` via `memoryProvenanceCsv`.
4. **Late Write Prevention**: Permanent deletion inserts a tombstone into `deleted_memories` and bumps `revocationEpoch`, preventing late async callbacks from recreating deleted memories or overwriting redacted messages.
5. **Honest Cloud Boundary**: Data already transmitted to a third-party cloud model provider cannot be recalled; revocation strictly stops future transmission and cleans local derived state.

## 5. Non-Goals in Phase 3.6

- No automatic scanning of full chat history or unsupervised background extraction.
- No vector database, embedding model deployment, or knowledge graph.
- No cross-device memory sync or cloud memory storage.
- No background Agent creation, modification, or deletion of memories.
