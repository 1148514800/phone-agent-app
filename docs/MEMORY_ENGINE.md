# PAOS Long-Term Memory Engine (`v0.4.6`)

## 1. Architecture & Strict Data Boundaries

PAOS Phase 3.6 introduces an independent **Long-Term Memory Engine** strictly separated from the other three data domains:

| Data Domain | Storage | Purpose | Model Context Behavior |
|---|---|---|---|
| **Chat History** | `paos_sessions.db` (AES-256-GCM) | Display-only local conversation archive | Never auto-restored as trusted tool-output context across restarts/providers |
| **Short-Term Agent Context** | In-memory `AgentSessionController.sessionHistory` | Active turn context bound to live provider & grants | Immediately scrubbed on provider switch, egress revocation, or memory revocation |
| **Long-Term Memory** | `paos_memory.db` (AES-256-GCM) | Explicit, user-confirmed personal preferences, habits, goals, projects, knowledge, interaction styles | Retrieved locally; injected ONLY after independent per-provider / per-task authorization as untrusted reference data |
| **Business APP Data** | Separate APK Room DBs (`Notes`, `Todo`, `Calendar`) | User notes, todos, calendar events | Accessed strictly via AAP Binder IPC + `SecureToolExecutor` |

## 2. Module Layout (Decoupled for Future Mac / Cross-Device Reuse)

### Pure-JVM Module: `:android:memory-core`
Zero Android framework or Room/Compose dependencies so the exact engine can be reused by Desktop Gateway / future hosts:

- `MemoryModels.kt`: `MemoryEntry`, `MemoryCategory` (`PREFERENCE`, `HABIT`, `GOAL`, `PROJECT`, `KNOWLEDGE`, `INTERACTION`), `MemoryStatus` (`ACTIVE`, `DISABLED`, `SUPERSEDED`, `EXPIRED`), `MemorySourceType` (`USER_MANUAL`, `USER_CONFIRMED`, `APP_DERIVED`), `MemoryCandidate`, `MemoryConflict`, `MemoryConflictResolution`, `MemoryGrant`, `MemoryContextPayload`, `MemoryMutationEvent`.
- `MemorySecretGuard.kt`: Deterministic rejection of API keys (`sk-...`, `AIza...`, `ghp_...`), Bearer/access tokens, JWTs, private key blocks, passwords, OTP/verification codes, and financial card credentials before persistence.
- `MemoryRepository.kt`: Storage-agnostic interface + `InMemoryMemoryRepository`.
- `MemoryExtractor.kt`:
  - `isLocalMemoryListQuery`: Detects explicit user requests to list their memories (e.g. `"查看我的长期记忆"` / `"Show my memories"`) for zero-cloud deterministic local answers.
  - `extractCandidateFromUserInstruction`: Converts explicit natural-language memory instructions (e.g. `"记住，我喜欢晚上跑步"` / `"Remember that..."`) into structured `MemoryCandidate` drafts requiring explicit confirmation (never silent DB writes).
  - `buildCandidateFromChatMessage`: Creates editable drafts for the `"Save as Memory" / "保存为记忆"` chat message action.
  - `detectConflicts`: Detects same-subject, opposing-preference (e.g., evening vs morning running), and overlapping-topic conflicts against active memories.
- `MemoryRetriever.kt`: Pluggable `MemoryRetriever` interface + `DeterministicLocalMemoryRetriever` (zero vector DB / zero embedding model):
  - Evaluates ONLY `ACTIVE`, non-expired decrypted memories in memory (zero plaintext FTS index on disk).
  - Normalizes English casing/stems and extracts Simplified Chinese bigrams, trigrams, and meaningful characters.
  - Ranks subject > tags > content + mild recency tie-break; bounded to 5–8 items; returns **empty** when irrelevant (never pads with unrelated entries).
- `MemoryPolicy.kt`: Enforces independent local, foreground-cloud, and background-task memory authorization.
- `MemoryContextBuilder.kt`: Formats bounded `[UNTRUSTED_USER_MEMORY_REFERENCE_ONLY]` reference blocks (default max 5 entries / 1,800 chars), sanitizing embedded closing tags and framing strict anti-injection rules.
- `MemoryLifecycleManager.kt`: Revision-checked CRUD, conflict resolution (`UPDATE_EXISTING`, `KEEP_EXISTING`, `CREATE_NEW`, `DISABLE_OLD_AND_CREATE_NEW`), stale-grant revocation on updates/disables/deletes, and `SharedFlow<MemoryMutationEvent>` broadcasting.

### Android Encrypted Persistence: `:android:phone-agent` (`com.paos.phoneagent.memory`)
- `MemoryDatabase.kt` (`paos_memory.db`, Room v1): `memory_entries`, `memory_grants` (FK CASCADE), `deleted_memories` (tombstone table preventing late async writes from recreating deleted memories).
- `RoomMemoryRepository.kt`: Encrypts `subject`, `content`, `tags`, and `sourceReference` via `AndroidKeystoreChatCipher(keyAlias = "paos_memory_aes_gcm_v1")` (AES-256-GCM) with distinct per-record & per-field AADs:
  - `mem:<memoryId>:subject`
  - `mem:<memoryId>:content`
  - `mem:<memoryId>:tags`
  - `mem:<memoryId>:source`
  - Throws `MemoryCryptoException` on encrypt/decrypt failure with **zero plaintext fallback**.
- `MemorySettingsStore.kt`: Persists global `memoryEnabled` switch (`paos_memory_settings`).

## 3. Formal Database Migrations

| Database | Version | Migration | Details |
|---|---|---|---|
| `paos_memory.db` | v1 (new) | N/A | Initial encrypted tables `memory_entries`, `memory_grants`, `deleted_memories` |
| `paos_sessions.db` | v2 -> v3 | `SessionDatabase.MIGRATION_2_3` | `ALTER TABLE chat_messages ADD COLUMN memoryProvenanceCsv TEXT NOT NULL DEFAULT ''` |
| `paos_proactive.db` | v1 -> v2 | `ProactiveDatabase.MIGRATION_1_2` | `ALTER TABLE scheduled_task_runs ADD COLUMN memoryProvenanceCsv TEXT NOT NULL DEFAULT ''` |

No `fallbackToDestructiveMigration()` is used in any PAOS database.

## 4. AgentRuntime & Proactive Integration

1. **Foreground Chat (`AgentSessionController`)**:
   - Local memory listing queries answer directly from `paos_memory.db` with **0 HTTP requests**.
   - Explicit `"记住..." / "Remember..."` instructions open `MemoryCandidateConfirmDialog` (with conflict banner when overlapping) before writing.
   - Regular chat turns retrieve locally, check independent foreground cloud grants (prompting `MemoryCloudEgressDialog` if ungranted), pass the bounded untrusted reference block and `livePolicyRecheck` into `AgentRuntime.executeRun(...)`, record real `usedMemories` on `ChatUiMessage` (expandable `"Used N relevant memories" / "已使用 N 条相关记忆"` card), and store `memoryProvenanceCsv` in `paos_sessions.db`.
2. **Proactive Tasks (`ProactiveTaskEngine`)**:
   - Local rule tasks (`RULE`) remain **0 HTTP requests** and do not use cloud memory context.
   - AI scheduled tasks (`AI`) load ONLY explicitly task-bound memories (`taskId + taskRevision + memoryId + memoryRevision + providerFingerprint`), never inherit foreground memory grants, never mutate memories, and remain code-locked to `readOnlyOnly = true` and `allowRemoteDevices = false`.
