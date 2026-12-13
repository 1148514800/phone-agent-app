# PAOS Phase 3.9.1 Acceptance & Closure Report (`v0.4.9.1`)

- **Project**: Personal Agent OS (`phone-agent-app`)
- **Phase**: Phase 3.9.1 — Autonomous Agent Reliability & Security Closure
- **Baseline Commit**: `ac0ce2dd7ac8a498a49e75e35428b62a555c38ad` (`v0.4.9`, `versionCode = 19`)
- **Target Version**: `Phone Agent v0.4.9.1` (`versionCode = 20`); Business APKs unchanged (`Notes v0.1.4 / 5`, `Todo v0.1.3 / 4`, `Calendar v0.1.3 / 4`); AAP `v0.1` unchanged
- **Overall Verdict**: **`CONDITIONAL PASS`** (100% of executable automated JVM, HTTP-trap, real Android Binder/Room E2E, hard `am force-stop` crash-recovery, and real cross-version `v0.4.9 -> v0.4.9.1` in-place upgrade gates **PASSED**; external Real Cloud LLM Benchmark and physical Android phone Criterion O remain honestly **`BLOCKED`** due to absent live cloud API credentials and physical phone hardware in this environment)

---

## 1. Executive Summary

Phase 3.9.1 closes all 8 static-audit reliability and security findings from Phase 3.9 (`P1-01` through `P1-05`, `P2-01` through `P2-03`) without introducing a second tool execution chain, expanding into Phase 4, or weakening existing security boundaries:

1. **Zero-Duplicate Write Crash Recovery (`P1-01`, `P1-05`)**: Added an encrypted operation-level persistence ledger (`AutonomousOperationLedger` / Room `v5` `autonomous_operation_records`) integrated directly into `SecureToolExecutor`, persisting `PREPARED -> DISPATCHED` before IPC and `CONFIRMED_SUCCESS` **before** clearing `PendingWriteJournal`, paired with collision-free AAP-safe logical-task idempotency keys (`pt2-<40hex>`). Verified across both fault-injected JVM tests and a real two-process `adb shell am force-stop com.paos.phoneagent` Android E2E test against real `PAOS Notes` & `PAOS Todo` Room databases (**0 duplicate writes**).
2. **Fail-Closed Checkpoint Recovery & Persistence (`P1-02`, `P1-04`)**: Added `CheckpointRecoveryValidator`, Room `v5` `MIGRATION_4_5`, `deleted_checkpoints` tombstones, and explicit `Boolean` checkpoint save returns. Verified against real loopback HTTP Trap Servers (**0 leaked HTTP requests** on cross-provider drift, credential rotation, expired one-time egress/memory consents, revoked egress/memory provenance, deleted tombstones, legacy `v1` checkpoints, and missing/`null`/mismatched APP `instanceGeneration`).
3. **Business-Evidence `GoalVerifier` (`P1-03`)**: Upgraded `GoalVerifier` and `PlanValidator` with structured `GoalRequirement` checks so read-only masquerades, empty `suggestedTools` on write goals, write-count shortages, target object-ID mismatches, partial step failures, and semantic verifier timeouts/errors/malformed JSON can never be misreported as `COMPLETED` (**0 false successes**).
4. **Mid-Run Escalation, Structured Untrusted `StepArtifact` & Active-Only Budget (`P2-01`, `P2-02`, `P2-03`)**: Enabled real safe post-tool-batch `Fast -> Slow` escalation inside `AgentRuntime`, structured `StepArtifact` context under `UNTRUSTED_STEP_ARTIFACT_DATA_NOT_INSTRUCTIONS` with live egress filtering, and active-only budget accounting with explicit user-approved `BudgetExtension`.
5. **Reproducible Real Cloud LLM Benchmark Entry**: Added `RealCloudLlmBenchmarkTest` (7 live scenarios) and `./scripts/run-real-llm-benchmark.sh`, cleanly exiting with code `2` (`BLOCKED`) when `PAOS_BENCH_*` credentials are not supplied — zero fabrication.

---

## 2. Remediation Matrix (`P1-01`..`P1-05`, `P2-01`..`P2-03`)

| ID | Issue & Root Cause (Baseline `ac0ce2d`) | Implemented Fix | Primary Files | Verification |
|---|---|---|---|---|
| **P1-01** | **Write-to-Checkpoint Crash Window**: Checkpoints persisted only after a step finished, while `SecureToolExecutor` cleared `PendingWriteJournal` right after each write. A process kill between write commit and step checkpoint allowed recovery or replan `stepId` changes to duplicate committed writes. | Introduced `AutonomousOperationLedger` (`PREPARED -> DISPATCHED -> CONFIRMED_SUCCESS / DEFINITELY_FAILED / OUTCOME_UNKNOWN`) backed by AES-256-GCM encrypted Room `v5` table `autonomous_operation_records` (zero plaintext args). `SecureToolExecutor` refuses dispatch on ledger write failure (`OPERATION_LEDGER_WRITE_FAILED`), persists `CONFIRMED_SUCCESS` **before** clearing `PendingWriteJournal` (retaining `OUTCOME_UNKNOWN` if confirm fails), updates ledger before clearing journal on Safe Retry, and blocks duplicate committed writes across recovery and replan `stepId` changes (`DUPLICATE_WRITE_PREVENTED`). | `AutonomousOperationLedger.kt`, `SecureToolExecutor.kt`, `AgentRuntime.kt`, `AutonomousTaskOrchestrator.kt`, `SessionEntities.kt`, `SessionDao.kt`, `SessionDatabase.kt`, `SessionRepository.kt` | `R01`, `R02`, `R03`, `R04`, Android E2E `test3a` -> `am force-stop` -> `test3b` (**PASS**, 0 duplicate rows in `paos_notes.db`) |
| **P1-02** | **Checkpoint Recovery Authorization & Privacy Drift**: Resuming did not reload fresh state from storage by `taskId`, did not strictly validate `providerFingerprint`, `credentialRevision`, expired one-time cloud/memory consents, or live APP egress/memory revisions, and risked dropping provenance on re-save. | Created `CheckpointRecoveryValidator` + `AutonomousTaskOrchestrator.unifiedCloudSendRecheck`. `AgentSessionController.resumeRecoverableCheckpoint` reloads latest checkpoint by `taskId` from Room; validator strictly blocks cross-provider drift, rotated `credentialRevision`, expired `usedOneTimeEgress`/`usedOneTimeMemory`, revoked egress grants or modified/deleted memory revisions, and missing/`null`/drifted APP `instanceGeneration` keyed by full `targetGrantScopeKey`. Preserves full provenance on re-save and blocks auto-restoration of Full Autonomous. | `CheckpointRecoveryValidator.kt`, `AutonomousModels.kt`, `AutonomousTaskOrchestrator.kt`, `ApprovalAndPrivacy.kt`, `AgentSessionController.kt`, `SessionRepository.kt` | `R05`, `R06`, `R07`, `R08`, `R13`, `R18`, `R19`, `R20`, Android E2E `test2` (**PASS**, 0 HTTP hits to Provider B) |
| **P1-03** | **Evidence-Weak `GoalVerifier`**: Verification previously trusted any succeeded tool call in a step, allowing read-only masquerade (`notes.list` for a create goal), empty `suggestedTools`, write-count shortages, wrong target object IDs, partial failures, or semantic verifier timeouts to slip through as `COMPLETED`. | Added `GoalRequirementExtractor` and rewrote `GoalVerifier` + `PlanValidator` to enforce side-effect matching, minimum write counts, target object-ID confirmation, partial step failure detection, and fail-closed `UNVERIFIED` on semantic timeout/error/malformed JSON across both Slow Path and Fast Path (`verifyFastPath`). | `GoalVerifier.kt`, `PlanValidator.kt`, `AutonomousModels.kt`, `AgentRuntime.kt`, `AutonomousTaskOrchestrator.kt` | `R09`, `R10`, `R11` (**PASS**, 0 false `COMPLETED`) |
| **P1-04** | **Silent Checkpoint Persistence Failure & Legacy Schema Ambiguity**: Failed checkpoint saves silently swallowed errors and emitted `TaskCheckpointSaved`; legacy `v4` checkpoints lacked operation-ledger provenance; deleted checkpoints lacked tombstones; `null` APP `instanceGeneration` skipped validation. | Changed `TaskCheckpointSink.saveCheckpoint(...)` to return `Boolean`, never emitting `TaskCheckpointSaved` or surfacing UI state on failure. Bumped Room `SessionDatabase` `v4 -> v5` (`MIGRATION_4_5`) adding `checkpointSchemaVersion` (default `1` for migrated rows, `2` for new), `usedOneTimeMemory`, `credentialRevision`, `deleted_checkpoints` tombstones, and `autonomous_operation_records`. `CheckpointRecoveryValidator` strictly blocks schema `v1` (`LEGACY_CHECKPOINT_UNSUPPORTED`), tombstoned tasks, and `null`/missing `instanceGeneration`. | `SessionDatabase.kt`, `SessionEntities.kt`, `SessionDao.kt`, `SessionRepository.kt`, `CheckpointRecoveryValidator.kt`, `AutonomousTaskOrchestrator.kt`, `AgentSessionController.kt` | `R12`, `R13`, Android E2E `test1`, Real `v0.4.9 -> v0.4.9.1` Upgrade `verifyLiveUpgradedFromV049State` (**PASS**) |
| **P1-05** | **Fragile Idempotency Key Structure**: Run-scoped keys could collide or lose uniqueness across independent identical-args writes across steps or violate AAP `<= 64`-char limits. | Implemented `LogicalIdempotencyKeyGenerator` using length-prefixed SHA-256 (`pt2-<40hex>`, `44` chars `<= 64`) bound to `(callerNamespace, taskId, logicalOperationId, targetGrantScopeKey, aapToolName, canonicalArgsHash)` with task-level monotonic `operationSequenceCounter`. | `AutonomousOperationLedger.kt`, `SecureToolExecutor.kt`, `AgentRuntime.kt`, `AutonomousTaskOrchestrator.kt` | `R14` (**PASS**) |
| **P2-01** | **Post-Failure-Only Escalation**: Fast-to-Slow escalation only ran after `AgentRuntime` already terminated. | Added safe post-tool-batch `midRunEscalationCheck` (`TaskRouter.evaluateSafeMidRunEscalation`) inside `AgentRuntime` (triggers on multi-APP mutations, multi-tool `BUSINESS_REJECTED` when egress allowed, or deep tool chains, with zero in-flight/uncertain writes), preserving committed writes without duplication and avoiding unnecessary roundtrips on simple single-write Fast Path flows. | `TaskRouter.kt`, `AgentRuntime.kt`, `AutonomousTaskOrchestrator.kt` | `R15` + full Phase 2 / 3 / 3.2 / 3.4 Android E2E regression (**PASS**) |
| **P2-02** | **Unstructured Step Dependency Passing**: Inter-step context relied on ad-hoc prose summaries without provenance filtering or recovery reconstruction. | Created `StepArtifactManager` (`StepArtifact` persisted inside encrypted v2 checkpoints, framed under `UNTRUSTED_STEP_ARTIFACT_DATA_NOT_INSTRUCTIONS`, filtered live by cloud egress grants and one-time flags across steps and recovery). | `StepArtifactManager.kt`, `AutonomousModels.kt`, `AutonomousTaskOrchestrator.kt` | `R16` (**PASS**) |
| **P2-03** | **Budget Accounting Distortion**: Human approval waits or degraded fallback turns could distort active budget tracking, and resuming had no explicit user-approved budget extension path. | Measured active-only execution durations (`activeElapsedMs`, excluding human approval/egress wait), prevented double-billing degraded `DirectToolCallsFallback` turns via `countedModelTurns`, and added explicit `BudgetExtension` on user-approved resume. | `ExecutionBudget.kt`, `AgentRuntime.kt`, `AutonomousTaskOrchestrator.kt` | `R17` (**PASS**) |

---

## 3. Regression & Fault-Injection Matrix (`R01`–`R20`)

All 20 mandatory scenarios are implemented and verified in:
- `android/agent-core/src/test/kotlin/com/paos/agent/core/autonomous/Phase391ReliabilityAndSecurityClosureTest.kt` (`R01`–`R17`)
- `android/phone-agent/src/test/kotlin/com/paos/phoneagent/Phase391HttpTrapAndRecoveryTest.kt` (`R18`–`R20`, real loopback HTTP Trap Server)

| Scenario | Description | Observed Result |
|---|---|---|
| **R01** | Write commits in APP -> ledger confirms BEFORE journal clear -> simulated crash before step checkpoint -> recovery skips committed write & completes remaining step | **PASS** (0 duplicate writes) |
| **R02** | `markConfirmedSuccess` fails -> `PendingWriteJournal` retained as `OUTCOME_UNKNOWN`; resume blocked until user resolves; resolved recovery proceeds safely | **PASS** |
| **R03** | Unresolved `OUTCOME_UNKNOWN` write blocks recovery & prevents new-key replay; explicit Safe Retry resolves & allows clean recovery | **PASS** |
| **R04** | Dynamic replanning changes `stepId` (`s1 -> s1_replan`) -> operation ledger blocks duplicate write (`DUPLICATE_WRITE_PREVENTED`) | **PASS** |
| **R05** | Cross-provider (`fp-provider-B`) or rotated `credentialRevision` (`5 -> 6`) blocks checkpoint resume with `0` model calls | **PASS** (`0` calls) |
| **R06** | Revoked persistent cloud egress grant blocks checkpoint resume (`CLOUD_EGRESS_REVOKED`) with `0` model calls | **PASS** (`0` calls) |
| **R07** | Expired one-time cloud egress (`ONE_TIME_EGRESS_EXPIRED`) or one-time memory (`ONE_TIME_MEMORY_EXPIRED`) blocks resume with `0` model calls | **PASS** (`0` calls) |
| **R08** | Modified/deleted/revoked memory revision blocks resume (`MEMORY_AUTH_REVOKED`) with `0` model calls | **PASS** (`0` calls) |
| **R09** | Read-only masquerade (`notes.list` for create goal) and empty `suggestedTools` on write goal rejected (`PLAN_MISSING_REQUIRED_TOOLS` / `UNVERIFIED`) | **PASS** |
| **R10** | Write-count shortage (requested 2, executed 1) and wrong target object ID rejected (`PARTIALLY_COMPLETED` / `UNVERIFIED`) | **PASS** |
| **R11** | Partial step failure and semantic verifier timeout/error/bad JSON never promoted to `COMPLETED` (`UNVERIFIED`) | **PASS** |
| **R12** | Checkpoint persistence returns `false` -> `TaskCheckpointSaved` NOT emitted, failure surfaced cleanly | **PASS** |
| **R13** | Legacy schema `v1` checkpoint, `null` `instanceGeneration`, missing generation on committed write, and signing-cert `targetGrantScopeKey` drift all fail closed (`0` calls) | **PASS** (`0` calls) |
| **R14** | Identical-args independent writes across steps receive monotonic sequences (`1, 2`) and distinct AAP-safe `pt2-<40hex>` (`<= 64` chars) idempotency keys | **PASS** |
| **R15** | Real mid-run `Fast -> Slow` escalation at safe post-tool boundary emits `TaskEscalatedToSlowPath` with `0` duplicate writes | **PASS** |
| **R16** | `StepArtifact` reconstructs untrusted dependency context (`UNTRUSTED_STEP_ARTIFACT_DATA_NOT_INSTRUCTIONS`) across recovery and strips revoked & one-time artifacts | **PASS** |
| **R17** | Active budget excludes human wait time, avoids double-billing degraded turns, and enforces explicit `BudgetExtension` | **PASS** |
| **R18** | Real loopback HTTP Trap Server: switching Provider A -> Provider B blocks checkpoint resume with **`0` HTTP hits** to Provider B | **PASS** (`0` HTTP hits) |
| **R19** | Real loopback HTTP Trap Server: revoking cloud egress or mutating memory revision blocks resume & replan with **`0` HTTP hits** | **PASS** (`0` HTTP hits) |
| **R20** | Real loopback HTTP Trap Server: APP `instanceGeneration` drift blocks resume with **`0` HTTP hits**; deleted checkpoint tombstone blocks late resurrection | **PASS** (`0` HTTP hits) |

---

## 4. Verification Execution Records & Exact Tallies

### 4.1 Environment & Build
- `./scripts/doctor.sh` -> **PASS** (`ALL REQUIRED CHECKS PASSED`, isolated under `.dev-env`, zero global installs).
- `./scripts/build.sh` -> **PASS** (`Phone Agent v0.4.9.1 / code 20` 60M, `Notes v0.1.4 / 5` 17M, `Todo v0.1.3 / 4` 17M, `Calendar v0.1.3 / 4` 17M, `desktop-cli`, `untrusted-caller` 2.4M).

### 4.2 Full 16-Module Forced JVM Suite (`--rerun-tasks`)
Command:
```bash
./gradlew \
  :android:protocol-core:test :android:memory-core:test :android:agent-core:test \
  :android:model-openai-compatible:test :network-core:test :transport-https:test \
  :desktop-gateway:test :desktop-cli:test :android:agent-sdk:testDebugUnitTest \
  :android:app-locale:testDebugUnitTest :android:transport-binder:testDebugUnitTest \
  :android:phone-gateway:testDebugUnitTest :android:apps:notes:testDebugUnitTest \
  :android:apps:todo:testDebugUnitTest :android:apps:calendar:testDebugUnitTest \
  :android:phone-agent:testDebugUnitTest --rerun-tasks --console=plain
```
Exact JUnit XML tally (0 cached tasks, all 214 tasks executed):
- **Total JVM test cases discovered**: `253`
- **Executed & PASSED**: **`246 / 246`** (`0 failures`, `0 errors`)
  - Includes `android/agent-core` (`72`), `android/phone-agent` (`84`, incl. `LocalizationResourcesIntegrityTest` & `R18`–`R20`), `android/model-openai-compatible` (`18` executed, `7` skipped live-benchmark tests), `transport-https` (`19`), `android/phone-gateway` (`10`), `android/apps/calendar` (`9`), `android/protocol-core` (`7`), `android/memory-core` (`7`), `network-core` (`7`), `android/transport-binder` (`5`), `android/apps/todo` (`2`), `desktop-cli` (`2`), `android/agent-sdk` (`1`), `android/app-locale` (`1`), `android/apps/notes` (`1`), `desktop-gateway` (`1`).
- **Skipped**: `7` (`RealCloudLlmBenchmarkTest`, gated strictly on `PAOS_BENCH_*` environment credentials).

### 4.3 Full Unbroken Android Emulator E2E Suite (`./scripts/e2e-verify.sh`)
- Log file: `.dev-env/logs/e2e-verify-20261213-155908.log` (gitignored, not committed)
- Duration: `14m01s`, exit code **`0`**
- **Exact Instrumentation Tally**: **`90` unique Android E2E test methods (`184` total executions across `134` `OK` runner blocks) — 100% PASS**
- Highlights verified on final `v0.4.9.1` (`versionCode = 20`) APK:
  - Phase 0 – Phase 3.9 full regression (including Binder/AIDL security, mTLS Mac <-> Android bidirectional E2E, zh-CN/en localization, SSE streaming, WorkManager proactive tasks, encrypted memory, real `Qwen2.5-1.5B-Instruct` LiteRT-LM on-device 3-APP tool calling + genuine OS-level offline `svc wifi/data disable`, authority modes & `AutonomousGrantLedger`, Phase 3.9 3-APP conflict replan + Compose UI screenshots).
  - **`Phase391CrashRecoveryAndClosureE2eTest`** (all 4 methods PASS):
    - `test1_roomMigration4To5EncryptedLedgerAndDeletedCheckpointTombstone` (`0.157s`): raw SQLite v4 -> Room v5 `MIGRATION_4_5`, AES-256-GCM ciphertext audit (`enc:v1:` with zero plaintext leakage for both checkpoints and operation ledger), legacy v4 checkpoint refusal, and `deleted_checkpoints` tombstone blocking late writes.
    - `test2_realCrossProviderTrapAndInstanceGenerationBlockOnAndroid` (`0.283s`): real Android loopback HTTP Trap (`0` hits to Provider B) & APP `instanceGeneration` drift block.
    - `test3a_seedRealCrashWindowBeforeForceStop` (`0.259s`) -> **`adb shell am force-stop com.paos.phoneagent`** -> `test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite` (`0.442s`): real hard process death between committed `notes.create` and pending `todo.create`; cold-start recovery blocks duplicate `notes.create` (`DUPLICATE_WRITE_PREVENTED`), executes `todo.create`, and verifies via real Binder IPC that `paos_notes.db` contains **exact count = 1** (zero duplicates) and `paos_todo.db` contains **exact count = 1**.
  - **Static `aapt2` Permission Audit & Logcat Zero-Leak Scan**: **PASS** (zero private note/todo/calendar/chat/proactive/memory bodies, API keys, or private keys in Logcat).

### 4.4 Real Cross-Version In-Place Upgrade (`v0.4.9 / code 19 -> v0.4.9.1 / code 20`)
Command:
```bash
./scripts/emulator.sh start --headless && ./scripts/verify-upgrade-v049.sh && ./scripts/emulator.sh stop
```
- Built real `v0.4.9` (`versionCode = 19`) from `git worktree` at baseline commit `ac0ce2dd7ac8a498a49e75e35428b62a555c38ad`.
- Installed clean `v0.4.9` suite + seeded real Notes, Todo, Calendar records, encrypted chat history, permissions, and live Room v4 checkpoints via `Phase39AutonomousAgentE2eTest#test1` & `#test2`.
- Performed in-place upgrade via `./scripts/install.sh --serial emulator-5560` (`adb install -r`) from `versionName=0.4.9 (versionCode=19)` to `versionName=0.4.9.1 (versionCode=20)`.
- Launched upgraded `com.paos.phoneagent` (`pid=3577`, zero crash) and passed both:
  - `Phase391CrashRecoveryAndClosureE2eTest#verifyLiveUpgradedFromV049State` (`0.263s`, **OK 1 test**): confirmed encrypted v0.4.9 conversations/messages survived `MIGRATION_4_5`, real Notes/Todo/Calendar items survived via Binder, `memoryRepository` & `scheduleRepository` opened cleanly, legacy v4 checkpoints were NOT auto-surfaced by `loadLatestResumableCheckpoint()`, and explicit resume was refused fail-closed (`LEGACY_CHECKPOINT_UNSUPPORTED`) with **`0` HTTP hits** to a loopback trap server.
  - `Phase391CrashRecoveryAndClosureE2eTest#test1_roomMigration4To5EncryptedLedgerAndDeletedCheckpointTombstone` (`0.134s`, **OK 1 test**).
- Combined unique Android E2E test methods verified: **`91`** (`90` in unbroken `e2e-verify.sh` + `1` dedicated cross-version live-upgrade verifier `verifyLiveUpgradedFromV049State`).

### 4.5 Reproducible Real Cloud LLM Benchmark Entry
Command:
```bash
./scripts/run-real-llm-benchmark.sh
```
Observed output (exit code `2`):
```text
=== PAOS Real Cloud LLM Benchmark: BLOCKED ===
Required environment variables are not set:
  PAOS_BENCH_BASE_URL   (e.g. https://api.openai.com/v1)
  PAOS_BENCH_MODEL_ID   (e.g. gpt-4o-mini or deepseek-chat)
  PAOS_BENCH_API_KEY    (provided at runtime, never committed or logged)
Benchmark was NOT executed and NO results were fabricated.
```
To run against a real OpenAI-compatible provider locally without committing secrets:
```bash
PAOS_BENCH_BASE_URL=https://api.openai.com/v1 \
PAOS_BENCH_MODEL_ID=gpt-4o-mini \
PAOS_BENCH_API_KEY=<your-key> \
./scripts/run-real-llm-benchmark.sh
```

---

## 5. Quantitative Security & Reliability Metrics

| Metric | Target | Observed Result |
|---|---|---|
| Duplicate writes after hard `am force-stop` crash recovery | `0` | **`0`** (`paos_notes.db` count = 1, `DUPLICATE_WRITE_PREVENTED`) |
| Duplicate writes after dynamic replan `stepId` mutation | `0` | **`0`** (`R04`) |
| Cross-provider / credential-rotation / revoked-egress / revoked-memory HTTP leaks on checkpoint resume | `0` | **`0` HTTP hits** (`R05`–`R08`, `R18`–`R20`, Android E2E `test2`, `verifyLiveUpgradedFromV049State`) |
| False `COMPLETED` on read-only masquerade / missing tools / count shortage / target mismatch / semantic timeout | `0` | **`0`** (`R09`–`R11`) |
| Plaintext private arguments or checkpoint payloads in `paos_sessions.db` v5 | `0` | **`0`** (`enc:v1:` AES-256-GCM verified on raw SQLite) |
| Private data or secret leaks in Android Logcat | `0` | **`0`** (`e2e-verify.sh` privacy audit PASS) |
| Deterministic Mock Autonomous Benchmark (`B01`–`B15`) + Closure (`R01`–`R20`) | 100% | **100% PASS** |
| Real Cloud LLM Live Benchmark (`RealCloudLlmBenchmarkTest`, 7 scenarios) | Run when creds provided | **`BLOCKED`** (exit 2, no env creds) |

---

## 6. Known Limitations & Explicitly `BLOCKED` Items

1. **Real Cloud LLM Live Benchmark (`BLOCKED`)**: Not executed because no external cloud API credentials (`PAOS_BENCH_BASE_URL`, `PAOS_BENCH_MODEL_ID`, `PAOS_BENCH_API_KEY`) are configured in this workspace. Reproducible script `./scripts/run-real-llm-benchmark.sh` is ready for user execution.
2. **Physical Android Phone Acceptance — Criterion O (`BLOCKED`)**: Real hardware Wi-Fi LAN mTLS, physical device thermal/GPU behavior, OEM Doze scheduling, and real-device upgrade testing remain pending physical Android hardware (see [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md)).
3. **Android 12 and Below (`API <= 32`) Locale Persistence (`BLOCKED`)**: Runtime verification remains pending an `API <= 32` AVD/device (unchanged from Phase 3.2).
4. **Cross-Storage Atomicity Boundary**: Android does not provide cross-process distributed transactions between `com.paos.phoneagent` (`paos_sessions.db`) and target business APPs (`paos_notes.db`, `paos_todo.db`, `paos_calendar.db`). Phase 3.9.1 enforces a provably safe write order (`PREPARED -> DISPATCHED -> target APP IPC -> ledger CONFIRMED_SUCCESS -> PendingWriteJournal clear`), ensuring any crash before ledger confirmation degrades safely to `OUTCOME_UNKNOWN` requiring explicit user resolution rather than silent duplicate execution.
