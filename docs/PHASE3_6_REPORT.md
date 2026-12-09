# PAOS Phase 3.6 (`v0.4.6`) Acceptance Report — Long-Term Memory & Personal Knowledge System

- **Base Commit**: `c004508398a1c5d16fe19ff66a3f1246ded49f08` (Phase 3.5 `v0.4.5`)
- **Phone Agent Version**: `v0.4.6` (`versionCode = 11`)
- **Business APPs (Unchanged)**: Notes `v0.1.2`, Todo `v0.1.1`, Calendar `v0.1.1`
- **Environment**: Strictly isolated `PAOS_ENV_ROOT` (`.dev-env/`), zero `sudo`, zero global installs, zero host config edits.

---

## 1. Phase 3.5 Pre-Requisite Fixes (Section 2 — Verified Before Memory Engine)

| Fix ID | Root Cause in Phase 3.5 | Implemented Fix | Verification | Status |
|---|---|---|---|---|
| **2.1 Task Edit History Loss** | `ProactiveDao.upsertTask` used `@Insert(onConflict = REPLACE)`, causing SQLite delete+reinsert and firing `ForeignKey.CASCADE` on `scheduled_task_runs`. | Replaced with Room `@Upsert` (`EntityUpsertionAdapter` verified via KSP-generated `ProactiveDao_Impl` + real Room E2E). | `Phase36PreFixesUnitTest#proactiveDaoUpsertUsesRoomUpsertNotInsertReplace`, `Phase36MemoryAndPreFixesE2eTest#test1...` | **PASS** |
| **2.2 Stale Worker & Schedule Race** | `TOO_EARLY` fell through to execute; schedule updates were unconditional SQL `UPDATE ... WHERE taskId = :id`. | `TOO_EARLY` reschedules and returns `null` (zero execution); `tryClaimRunAtomically` validates `revision`, `enabled`, `nextRunAtEpochMs`, window, and `globalPaused` inside the same Room transaction; conditional SQL `UPDATE ... WHERE taskId = :id AND revision = :rev AND enabled = :en` prevents stale workers from overwriting edits/pauses or re-enabling paused tasks. | `Phase36PreFixesUnitTest#scheduleCalculatorFlagsTooEarlyBeforeScheduledTime`, `Phase36MemoryAndPreFixesE2eTest#test1...` | **PASS** |
| **2.3 WorkManager Recovery & Cleanup** | `reconcileAllSchedules` unconditionally used `ExistingWorkPolicy.REPLACE`; startup recovery could mark newly claimed runs; cancellation paths lacked `NonCancellable` finalization. | Tagged WorkRequests with `paos_occ_<occurrenceId>` and preserved active `ENQUEUED`/`RUNNING` instances for the same occurrence (forcing replace only on explicit clock/timezone change for non-running tasks); `markStaleRunningAsInterrupted` filters by `startedAtEpochMs < processStartEpochMs` and excludes active `RunCoordinator` occurrence; wrapped terminal run persistence, schedule advance, and `lease.release()` in `withContext(NonCancellable)`. | `Phase36MemoryAndPreFixesE2eTest#test1...` (verified identical `WorkInfo.id` preserved across `reconcileAllSchedules`) | **PASS** |
| **2.4 Partial Streaming Residue on Revocation** | `onCloudEgressRevoked` persisted partial `streamTextBuffer` as `CANCELLED` and `redactDerivedHistoryForRevokedGrants` skipped `STREAMING` placeholders without provenance. | Distinguished normal user stop vs revocation: revocation clears `streamTextBuffer`, immediately redacts in-flight `STREAMING` placeholders (`""` + `REDACTED` + `redactedByRevocation = 1`), blocks late unredacted overwrites transactionally, and clears partial proactive AI summaries on revocation. | `Phase36MemoryAndPreFixesE2eTest#test1...` | **PASS** |
| **2.5 Other Fixes** | Single-page local rule reads; `allowCloudPrivate` defaulted `true`; safe retry bypassed `RunCoordinator`; notification sent before `completeRun`. | Added bounded `offset`/`hasMore` pagination in `LocalRuleTaskExecutor` with explicit `PARTIAL` (`DATA_TRUNCATED_PARTIAL`) warning when truncated; defaulted `allowCloudPrivate = false`; routed `retryPendingWriteWithSameKey` through `RunCoordinator`; persisted `completeRun` strictly BEFORE sending system notifications + added `retryNotificationDelivery` (never re-runs Agent). | `Phase36PreFixesUnitTest`, `Phase36MemoryAndPreFixesE2eTest` | **PASS** |

---

## 2. Long-Term Memory Engine & Scenarios Verification (Sections 3–15)

| Acceptance Item | Verification Method | Result |
|---|---|---|
| Pure-JVM `:android:memory-core` CRUD, revision conflict, old-grant invalidation, secret guard, zh/en retrieval, empty irrelevant retrieval, opposing conflict detection, foreground/background policy isolation, injection framing, delete tombstone | `./gradlew :android:memory-core:test` (`MemoryEngineUnitTest`, 7 tests) | **PASS** |
| Prompt-injection memory cannot bypass `SecureToolExecutor` write approval or background `readOnlyOnly`; live memory revocation aborts before next HTTP turn | `./gradlew :android:agent-core:test` (`Phase36MemorySecurityRuntimeTest`, 2 tests) | **PASS** |
| Encrypted `paos_memory.db` raw SQLite + WAL audit (zero plaintext subject/content/tags), Android Keystore AES-256-GCM per-field AAD, secret rejection, conflict update revoking r1 grants, zero-HTTP local memory listing | `Phase36MemoryAndPreFixesE2eTest#test2...` | **PASS** |
| **Scenario A**: Cross-session authorized memory + real Binder `calendar.list` planning; unrelated memory excluded; Chat UI renders `Used N relevant memories` card; cold `am force-stop` persistence in Settings -> Memory UI | `Phase36MemoryAndPreFixesE2eTest#test3...` & `Phase36ColdRestartMemoryVerifyTest` | **PASS** |
| **Scenario B**: Memory update (`evening running` -> `morning running`) increments `r1 -> r2`, invalidates old `r1` grants, requires re-authorization | `MemoryEngineUnitTest` & `Phase36MemoryAndPreFixesE2eTest#test2...` | **PASS** |
| **Scenario C**: Mid-stream memory deletion/revocation stops further transmission, redacts derived assistant message in `paos_sessions.db`, enforces `deleted_memories` tombstone, preserves business APP data | `Phase36MemoryAndPreFixesE2eTest#test4...` | **PASS** |
| **Scenario D**: Real WorkManager auto-triggered personalized AI Morning Briefing using strictly task-bound memory (never inherits foreground-only memory); revoking memory redacts derived run & blocks subsequent run | `Phase36MemoryAndPreFixesE2eTest#test5...` | **PASS** |
| **Scenario E**: Memory containing越权指令 (`todo.complete` / `notes.create`) blocked by `SecureToolExecutor` & background read-only policy; API keys/passwords/OTPs rejected from storage | `Phase36MemorySecurityRuntimeTest` & `Phase36MemoryAndPreFixesE2eTest#test2,test5` | **PASS** |
| Bilingual Localization (`en` / `zh-rCN`) completeness, placeholder parity, zero hardcoded English UI strings (including `MemoryScreens.kt`) | `LocalizationResourcesIntegrityTest` + bilingual emulator screenshots | **PASS** |
| Logcat Privacy Audit (zero private Note/Todo/Calendar/Chat/Proactive/Memory bodies, API keys, or private keys) | `./scripts/e2e-verify.sh` Logcat scan | **PASS** |
| Full Regression (Phase 0 / 0.1 / 1 / 1.1 / 2 / 3 / 3.1 / 3.2 / 3.3 / 3.4 / 3.5 / 3.6) | `./scripts/test.sh --jvm-only` + `./scripts/e2e-verify.sh` | **PASS** |
| Real Third-Party Cloud Model API Live Run | No live user-authorized cloud API key configured in local CI environment | **BLOCKED** |
| Physical Android Phone (Doze / OEM battery / real reboot / LAN mTLS / Criterion O) | No physical Android device attached | **BLOCKED** |
| Android 12 & Below Legacy Locale Persistence | Dedicated project emulator runs API 35 (Android 15) | **BLOCKED** |

---

## 3. Executed Commands & Exact Automated Test Counts

1. **Build all 4 official APKs + Desktop CLI**:
   ```bash
   ./scripts/build.sh
   ```
2. **Full JVM & Android Unit Test Suite**:
   ```bash
   ./scripts/test.sh --jvm-only
   ```
   - **137 distinct JVM/unit tests PASS** (0 failures, 0 skipped):
     - `android/agent-core`: 34 (+2 new)
     - `android/phone-agent`: 20 (+4 new)
     - `android/model-openai-compatible`: 18
     - `transport-https`: 16
     - `android/apps/calendar`: 9
     - `android/memory-core`: 7 (+7 new)
     - `android/protocol-core`: 7
     - `network-core`: 7
     - `android/phone-gateway`: 6
     - `android/transport-binder`: 5
     - `android/apps/todo`: 2
     - `desktop-cli`: 2
     - `android/agent-sdk`: 1
     - `android/app-locale`: 1
     - `android/apps/notes`: 1
     - `desktop-gateway`: 1
3. **Full Android Emulator End-to-End Verification (Phase 0 through Phase 3.6)**:
   ```bash
   ./scripts/e2e-verify.sh
   ```
   - Log file: `.dev-env/logs/e2e-verify-20261209-191503.log`
   - **62 distinct Android Emulator E2E tests PASS** (`64` executed E2E invocations including cold-restart / multi-pass suites; +6 new Phase 3.6 E2E tests: 5 in `Phase36MemoryAndPreFixesE2eTest` + 1 in `Phase36ColdRestartMemoryVerifyTest`).
   - **Grand Total: 199 distinct automated tests PASS (201 total executed test runs), 0 failures**.

---

## 4. Built Artifacts & Bilingual Screenshots

### Official APKs
- `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` (`v0.4.6`, `versionCode = 11`)
- `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` (`v0.1.2`, unchanged)
- `android/apps/todo/build/outputs/apk/debug/todo-debug.apk` (`v0.1.1`, unchanged)
- `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk` (`v0.1.1`, unchanged)

### Bilingual Memory UI Screenshots (Captured on API 35 PAOS Emulator)
- Simplified Chinese: [`docs/screenshots/phase3_6/memory-zh.png`](screenshots/phase3_6/memory-zh.png)
- English: [`docs/screenshots/phase3_6/memory-en.png`](screenshots/phase3_6/memory-en.png)

*(Note: Initial visual inspection of the screenshots caught a badge count bug where foreground cloud grants were counted in the card's background-task grant badge; this was fixed in `MemoryScreens.kt` and both screenshots were recaptured and verified.)*

---

## 5. Database Migrations Summary

- `paos_memory.db` (v1, new): `memory_entries`, `memory_grants`, `deleted_memories`.
- `paos_sessions.db` (v2 -> v3, `MIGRATION_2_3`): adds `memoryProvenanceCsv` to `chat_messages`.
- `paos_proactive.db` (v1 -> v2, `MIGRATION_1_2`): adds `memoryProvenanceCsv` to `scheduled_task_runs`.

---

## 6. Carried-Forward Phase 4 Remote Security Gate (Phase 3.1 Audit P1 Items)

Per project policy, the three Phase 3.1 remote execution P1 items remain **OPEN** as mandatory pre-requisites before Phase 4 Harness (Agent-Ailoop / Codex / MCP) integration and are NOT closed by Phase 3.6:

1. 旧版授权可能绕过完整身份绑定（Legacy authorization may bypass full certificate/app identity binding）。
2. Gateway 同一会话中清除目标 APP 数据后的不安全重放（Unsafe replay in the same Gateway session after clearing target APP data）。
3. 部分远程失败响应可能被错误映射为成功（Certain remote failure responses may be erroneously mapped to success）。

## 7. Known Limitations

- Real cloud model responses, physical Android OEM Doze/reboot behavior, and Android <= 12 locale persistence remain `BLOCKED` pending real hardware/credentials.
- Retrieval uses deterministic bilingual matching over bounded in-memory decrypted entries (by design for v1; `MemoryRetriever` interface is pluggable for future on-device embeddings).
