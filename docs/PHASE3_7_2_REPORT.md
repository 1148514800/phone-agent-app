# PAOS Phase 3.7.2 (`v0.4.7.2`) Acceptance & Closure Report
## Request-Level Authorization & Transaction Safety Final Closure

- **Version**: Phone Agent `v0.4.7.2` (`versionCode = 14`); Calendar `v0.1.1`, Notes `v0.1.2`, Todo `v0.1.1` (unchanged)
- **Base Commit**: `f10a1569229ffc0482189f60075edcf9d8959a66` (Phase 3.7.1 `v0.4.7.1`)
- **Verification Date**: `2026-12-09`
- **Overall Gate Verdict**: **`CONDITIONAL PASS`**
  - All Phase 3.7.2 automated security, deterministic barrier concurrency, credential rotation, model-import crash-recovery, real on-device `Qwen2.5-1.5B-Instruct` 3-APP regression, genuine OS-offline, and Logcat zero-leak checks **PASS** (`163` JVM tests + `71` unique / `73` executed Android Emulator E2E tests = **`234` distinct / `236` executed automated tests**, `0` failures, `0` skipped).
  - External hardware/environment-dependent items (**Physical Android Phone**, **Live Third-Party Cloud API Credentials**, **Android <= 12 Locale Persistence**) remain honestly **`BLOCKED`**.
  - The three carried-forward **Phase 3.1 Remote Execution Audit P1 Gates** remain explicitly **`OPEN`** prior to Phase 4 Harness integration.

---

## 1. Phase 3.7.1 Audit Findings & Closure Summary

| Finding ID | Priority | Root Cause in Phase 3.7.1 (`v0.4.7.1`) | Phase 3.7.2 (`v0.4.7.2`) Closure | Status |
|---|---|---|---|---|
| **P1-01** | P1 | `withCloudAuthorizationGate()` evaluated authorization under `stateLock` and ran `onAuthorized()` outside the lock; `OpenAiCompatibleModelProvider` checked `preRequestAuthorizationGate` before setting headers and opening `conn.outputStream`, leaving a check-vs-send TOCTOU window without a linearized request-level permit lifecycle. | Introduced `CloudRequestPermit` (`DENIED` / `REGISTERED` / `IN_FLIGHT` / `CANCELLED` / `COMPLETED`) coordinated by `DefaultModelRoutingPolicy` + `PermitAwareCloudModelProvider` (`OpenAiCompatibleModelProvider`). `permit.tryEnterNetworkSend()` executes atomically under fast in-memory `stateLock` immediately before opening `conn.outputStream`, covering `complete`, `completeStream` (+ pre-output non-streaming fallback), and two-stage `testConnection`. | **PASS** (Deterministic barrier suite A–D, H, I verified) |
| **P1-02** | P1 | `AgentSessionController` post-local-failure fallback re-read live policy settings without an immutable creation-time authority ceiling or sticky revocation latch — allowing a task created under `LOCAL` or unauthorized `LOCAL_FIRST` to retroactively gain cloud access if the user later switched modes mid-run, or resurrecting a previously revoked task after re-enabling. | Introduced immutable `TaskAuthorizationContext` + sticky `TaskAuthorizationHandle` captured once at task creation across foreground chat (`AgentSessionController`), background proactive AI (`ProactiveTaskEngine`), and connection tests. Runtime changes can only restrict or permanently revoke an existing task — never expand or resurrect it. | **PASS** (JVM Scenarios E–F + Android E2E Scenarios A, B, D verified) |
| **P2-1** | P2 | `ModelProviderConfig.computeFingerprint()` binds `providerName | baseUrl | modelId` only; replacing or clearing ONLY the API Key did not mutate `providerFingerprint` or invalidate prior cloud tasks/permits. | Added persisted opaque monotonic `credentialRevision` in `KeystoreSecretStore` (`api_key_credential_revision_v1`, safe upgrade migration) synced into `ModelConfigStore` and `DefaultModelRoutingPolicy`, bound into every `TaskAuthorizationContext` and `CloudRequestPermit`, and enforced in `scopedApiKeyProvider`. | **PASS** (JVM Scenario G + real AndroidKeyStore E2E verified; zero plaintext key exposure) |
| **P2-2** | P2 | `LocalModelManager` moved `target -> .backup`, moved `staging -> target`, and then committed metadata; a crash before `saveMetadata()` with a same-size/different-SHA-256 new model left `target` holding the uncommitted file while startup checked only `target.exists() && target.length() >= minValidModelBytes`, silently deleting `.backup` and loading the wrong file. | Replaced in-place overwrite with **unique immutable formal filenames** (`<base>_<shaPrefix>_<nonce>.<ext>`) + atomic metadata pointer commit (`SharedPreferences.commit()`) before cleaning old files. Rewrote startup recovery so committed metadata is authoritative, verifying exact size + header + full SHA-256 (including legacy `v0.4.7.1` `.backup` recovery) and marking unprovable consistency as `FAILED` (refusing to load). | **PASS** (All 10 crash-recovery & legacy `.backup` tests verified) |

---

## 2. P1-01: Request-Level `CloudRequestPermit` Design, Linearization Point & Cancellation Boundary

### 2.1 Permit State Machine & Bound Fields
Implemented in [`ModelRoutingPolicy.kt`](../android/agent-core/src/main/kotlin/com/paos/agent/core/ModelRoutingPolicy.kt) and [`OpenAiCompatibleModelProvider.kt`](../android/model-openai-compatible/src/main/kotlin/com/paos/model/openai/OpenAiCompatibleModelProvider.kt):

- **Bound Identity Fields**: `requestId`, `taskRunId`, `origin` (`FOREGROUND_CHAT`, `FOREGROUND_FALLBACK`, `BACKGROUND_PROACTIVE_AI`, `CONNECTION_TEST`), immutable `TaskAuthorizationHandle`, `policyRevision`, `providerFingerprint`, `credentialRevision`.
- **Explicit States (`CloudRequestPermitState`)**:
  - `DENIED`: Rejected at `acquireRequestPermit()` (never registered, never enters network I/O).
  - `REGISTERED`: Registered in `DefaultModelRoutingPolicy.activePermits` under `stateLock`; `HttpURLConnection` properties are configured in memory and the asynchronous socket cancel hook `{ conn.disconnect() }` is attached.
  - `IN_FLIGHT`: Entered strictly through **`permit.tryEnterNetworkSend()`** under `stateLock`.
  - `CANCELLED`: Transitioned under `stateLock` upon policy revocation, credential/provider change, task cancellation (`cancelPermitsForTask`), or coroutine cancellation; socket `disconnect()` hooks execute **outside** `stateLock`.
  - `COMPLETED`: Transitioned in `finally` (`permit.completeOrRelease()`), guaranteeing zero entries remain in `activePermits`.

### 2.2 Exact Linearization Point & Lock Non-Blocking Guarantee
```text
[1] Pre-check TaskAuthorizationHandle vs. live snapshot (before reading API key)
[2] acquireRequestPermit() under fast in-memory stateLock -> state = REGISTERED
[3] Open HttpURLConnection object in memory (no I/O), set headers/timeouts, attach cancel hook { conn.disconnect() }
[4] === LINEARIZATION POINT === permit.tryEnterNetworkSend() under stateLock:
      - Verifies state == REGISTERED AND taskAuth.evaluateAgainst(liveSnapshot) == ALLOWED
      - If valid: atomically sets state = IN_FLIGHT and releases stateLock immediately
      - If revoked/changed: sets state = CANCELLED, removes from activePermits, returns false -> ZERO network bytes sent!
[5] Blocking socket I/O (conn.outputStream write + HTTP/SSE read) executes strictly OUTSIDE stateLock
[6] Concurrent revocation under stateLock: marks matching permits CANCELLED, evicts from activePermits,
    releases stateLock, then invokes conn.disconnect() hooks outside stateLock (user revocation NEVER blocks on slow I/O!)
[7] finally: permit.completeOrRelease() removes permit and disconnects socket
```

### 2.3 Coverage of Internal Retries, Streaming Fallback & Two-Stage Connection Tests
- **SSE Streaming (`completeStreamWithPermit`)**: Acquires Permit #1 for the SSE POST; checks `permit.isStillValid()` before every text delta; maps all disconnect-induced exceptions (`IOException` and JDK `HttpURLConnection.disconnect()` teardown exceptions) deterministically to `ModelErrorType.AUTHORIZATION_REVOKED`.
- **Pre-Output Non-Streaming Fallback**: Only allowed before any text or tool delta is emitted; calls `completeInternal(request, permitSpec)` which acquires a **fresh Permit #2** under the same `TaskAuthorizationHandle`.
- **Two-Stage Connection Test (`testConnectionWithPermit`)**: Stage 1 (basic auth probe) and Stage 3 (native tool-calling probe) each acquire and release independent `CloudRequestPermit` instances.

### 2.4 Objective Network Limitation (Honest Disclosure)
Once a request wins the `tryEnterNetworkSend()` linearization race (`IN_FLIGHT`) and transmits HTTP/TLS request bytes onto the network socket, revoking authorization immediately disconnects the local socket, halts streaming deltas, blocks all subsequent tools and turns, and prevents auto-resume — **however, the client cannot recall data that has already arrived at an external cloud API server**. Neither UI copy nor this report claims client-side recall of transmitted data.

---

## 3. P1-02: Immutable `TaskAuthorizationContext` & Anti-Retroactive-Privilege Mechanism

Implemented in `TaskAuthorizationContext` and `TaskAuthorizationHandle` ([`ModelRoutingPolicy.kt`](../android/agent-core/src/main/kotlin/com/paos/agent/core/ModelRoutingPolicy.kt)), wired into [`AgentSessionController.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/session/AgentSessionController.kt) and [`ProactiveTaskEngine.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/proactive/ProactiveTaskEngine.kt):

- Every task mints an immutable `TaskAuthorizationHandle` at start capturing: `taskRunId`, `origin`, `createdRoutingMode`, `cloudAllowedAtCreation`, `cloudFallbackAllowedAtCreation`, `createdPolicyRevision`, `boundProviderFingerprint`, and `boundCredentialRevision`.
- **Monotonic Restriction Only**: Runtime configuration updates can restrict or permanently latch revocation (`markRevoked(reason)`) on an active handle, but **never** expand a task's original ceiling.
- **Verified Behavioral Matrix (Section 4.3 Scenarios A–E)**:
  - **Scenario A** (`LOCAL` -> switched to `CLOUD`/`AUTO` mid-run): Old task denied (`TASK_CREATED_IN_LOCAL_MODE_NO_CLOUD_FALLBACK` / `TASK_CREATED_WITHOUT_CLOUD_AUTH`), **0 cloud HTTP hits**.
  - **Scenario B** (`LOCAL_FIRST` fallback=false -> enabled fallback=true mid-run): Old task denied (`TASK_CREATED_WITHOUT_CLOUD_FALLBACK_AUTH`), **0 cloud HTTP hits**.
  - **Scenario C** (`LOCAL_FIRST` fallback=true -> disabled fallback=false mid-run): Immediately revoked and blocked, **0 cloud HTTP hits**.
  - **Scenario D** (`LOCAL_FIRST` fallback=true -> revoked -> re-enabled mid-run): Sticky revocation latch keeps old task permanently blocked (`TASK_CLOUD_AUTH_PERMANENTLY_REVOKED:*`), **0 cloud HTTP hits**.
  - **Scenario E** (Provider, Model ID, Endpoint, or API Key changed mid-run): Old task denied (`CLOUD_PROVIDER_IDENTITY_CHANGED` / `CLOUD_CREDENTIAL_CHANGED`), **0 cloud HTTP hits**.
- **User Experience**: When an older task cannot fall back due to creation-time limits or revocation, Chat surfaces a clear bilingual message explaining that the original task lacked cloud authorization or its authorization became invalid, and that the user may explicitly send a new message under the updated settings.

---

## 4. P2-1: Independent `credentialRevision` & Credential Isolation

Implemented in [`KeystoreSecretStore.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/KeystoreSecretStore.kt) and [`ModelConfigStore.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/ModelConfigStore.kt):

- **Opaque Monotonic Revision**: Persisted under `api_key_credential_revision_v1` in private SharedPreferences.
- **Safe Upgrade Migration**: Existing pre-`v0.4.7.2` installations initialize `credentialRevision = 1L` if encrypted key ciphertext is already present, or `0L` otherwise.
- **Mutation Coverage**: `saveApiKey(...)` (including rotating ONLY the API key with identical provider/URL/model) and `clearApiKey()` atomically increment `credentialRevision` and push the updated value to `DefaultModelRoutingPolicy`, immediately revoking active/prior permits (`CLOUD_CREDENTIAL_CHANGED`).
- **Dual Defense**: `ModelConfigStore.buildProvider(...)` binds `scopedApiKeyProvider` to `boundCredRev` so an obsolete task cannot read a newly rotated key even if it were somehow invoked directly.
- **Zero Secret Leakage**: API keys are never embedded in `TaskAuthorizationContext`, `CloudRequestPermit`, logs, UI debug cards, or test reports (`Logcat` secret scan verifies zero occurrences of `sk-p372-e2e-v1`, `sk-p372-e2e-v2`, `sk-p372-tool-trap`, and all prior phase test keys).

---

## 5. P2-2: Immutable Model Files & Crash-Safe Recovery (`LocalModelManager.kt`)

Implemented in [`LocalModelManager.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/localmodel/LocalModelManager.kt):

### 5.1 Atomic Import Transaction Order
1. Stream into unique `staging_<txNonce>.importing` while leaving the existing committed model untouched on disk.
2. Validate minimum size, exact expected size (when known), binary header magic (`LITERTLM` / `PK`), full 64-hex SHA-256, and optional expected SHA-256.
3. Move verified staging file to a **unique immutable formal filename** (`<sanitizedBase>_<shaPrefix>_<txNonce>.<ext>`), guaranteeing distinct paths even for identical display filenames, identical byte sizes, or identical SHA-256 digests.
4. Unload previous engine and synchronously commit new metadata (`SharedPreferences.Editor.commit()`).
5. **Only after `commit() == true`**, delete older unreferenced model files in `filesDir/local_models/`.
6. On any exception, cancellation, or `commit() == false`, delete only the uncommitted staging/immutable file; previous model + metadata remain 100% intact.

### 5.2 Authoritative Startup Recovery (Including Legacy `v0.4.7.1` `.backup` Upgrade)
- Committed metadata (`settingsStore.loadMetadata()`) is the **sole authoritative pointer**.
- All `*.importing` files are deleted unconditionally.
- **Legacy `v0.4.7.1` `.backup` recovery**: When `<committedMeta.fileName>.backup` exists, recovery runs exact size + binary header + **full SHA-256** verification on `target` first, then `.backup`. If `target` contains a same-size uncommitted new file and `.backup` matches `committedMeta.sha256Hex`, `target` is deleted and `.backup` is atomically restored. If neither file can be proven consistent with committed metadata, the model enters `LocalModelState.FAILED` with an explicit consistency error and `ensureLoadedLocked()` refuses to load it.
- **Orphan immutable file cleanup**: Any file in `modelsDir` whose name does not match `committedMeta.fileName` is deleted — cleanly rolling back uncommitted imports (crash before metadata commit) and finishing obsolete file deletion (crash after metadata commit).

---

## 6. Deterministic Concurrency Tests (Section 7 Scenarios A–I)

Executed via `./scripts/test.sh --jvm-only` (`Phase372PermitConcurrencyCredentialAndCrashTest.kt`, using `CountDownLatch`, `CyclicBarrier`, `CloudDispatchTestHooks`, real `OpenAiCompatibleModelProvider`, and a real loopback `ServerSocket` HTTP Trap Server — zero `Thread.sleep`-based race approximations):

| Scenario | Verification Method | Synchronization Primitive | Result |
|---|---|---|---|
| **A** | Revoke after initial check, before permit registration | `CountDownLatch` on `onAfterInitialCheckBeforeRegister` | **PASS** (`AUTHORIZATION_REVOKED`, `0` HTTP hits, `0` permits leaked) |
| **B** | Revoke after permit `REGISTERED`, before `tryEnterNetworkSend()` | `CountDownLatch` on `onAfterPermitRegisteredBeforeSend` | **PASS** (`REGISTERED -> CANCELLED`, `0` HTTP hits, `0` permits leaked) |
| **C** | Simultaneous `tryEnterNetworkSend()` vs. revocation across 20 iterations | `CyclicBarrier(2)` on `onBeforeEnterNetworkSend` | **PASS** (20/20 strict linearization invariant; `0` hits when revoke wins; `0` follow-up hits; `0` permits leaked) |
| **D** | Mid-SSE streaming revocation while chunk 2 is held | `CountDownLatch` on server chunk 1 & client delta 1 | **PASS** (Chunk 2 never delivered; `AUTHORIZATION_REVOKED`; Turn 2 blocked even after re-enabling `CLOUD`; `0` permits leaked) |
| **E** | Mid-run privilege expansion (`LOCAL -> CLOUD`, `LOCAL_FIRST false -> true`) | Real `TaskAuthorizationHandle` + Trap HTTP Server | **PASS** (Old tasks `0` hits; brand-new task `1` hit; `0` permits leaked) |
| **F** | Revoke cloud auth then re-enable | Sticky `TaskAuthorizationHandle` + Trap HTTP Server | **PASS** (`TASK_CLOUD_AUTH_PERMANENTLY_REVOKED`, `0` extra hits on old task; new task succeeds) |
| **G** | Rotate ONLY API Key, clear API Key, switch Model ID, switch Base URL (with & without key) | `ModelConfigStore` + `InMemorySecretStore` + Trap Server inspecting `Authorization` header | **PASS** (`CLOUD_CREDENTIAL_CHANGED` / `CLOUD_PROVIDER_IDENTITY_CHANGED`, `0` unauthorized hits, rotated key never sent by old task, zero key in `TaskAuthorizationContext`) |
| **H** | Concurrent `task-alpha` & `task-beta`; cancel ONLY `task-alpha` | `CountDownLatch(2)` on `onAfterPermitRegisteredBeforeSend` | **PASS** (`task-alpha` aborted with `0` hits; `task-beta` succeeds with `1` hit; `0` permits leaked) |
| **I** | Permit leak audit across normal 200, HTTP 500, socket timeout, coroutine cancel, 2-stage `testConnection` | Real Trap Server + `policy.activePermitCount()` | **PASS** (`activePermitCount() == 0` after all 5 exit paths) |

---

## 7. Model Import Crash-Recovery Test Results (Section 6.3 — All 10 Scenarios)

Executed in `Phase372PermitConcurrencyCredentialAndCrashTest#crashRecovery_allTenModelImportWindowsAndLegacyBackupUpgrade` using `SimulatedImportCrashError` (`SIGKILL` semantics skipping in-process cleanup, followed by cold-restart `LocalModelManager` instantiation):

| # | Crash / Failure Scenario | Verified Outcome | Status |
|---|---|---|---|
| 1 | Crash during staging write (`DURING_STAGING_WRITE`) | `.importing` deleted on cold restart; Model A intact & loadable | **PASS** |
| 2 | Crash after validation, before rename (`AFTER_VALIDATION_BEFORE_RENAME`) | `.importing` deleted on cold restart; Model A intact & loadable | **PASS** |
| 3 | Crash after immutable rename, before metadata commit (`AFTER_RENAME_BEFORE_METADATA_COMMIT`) | Uncommitted immutable Model B deleted; Model A intact & loadable | **PASS** |
| 4 | Crash after metadata commit, before old file cleanup (`AFTER_METADATA_COMMIT_BEFORE_CLEANUP`) | Committed Model B retained & loadable; obsolete Model A deleted | **PASS** |
| 5 | Synchronous metadata `commit()` returns `false` | Uncommitted Model B deleted immediately; Model A preserved | **PASS** |
| 6 | Insufficient disk space (`StatFs` / provider) | Import refused cleanly; Model A preserved | **PASS** |
| 7 | Same display filename (`qwen.litertlm` -> `qwen.litertlm`) | Distinct immutable formal filenames on disk; zero in-place overwrite | **PASS** |
| 8 | **Same byte size (2048 B), different SHA-256** (new immutable path AND legacy `.backup` crash) | Authoritative SHA-256 verification restores/retains exact committed model | **PASS** |
| 9 | Import coroutine cancelled mid-stream | `.importing` deleted; Model A intact | **PASS** |
| 10 | Legacy `v0.4.7.1` `.backup` recovery & unprovable consistency | Verified `.backup` restored; corrupted same-size file marked `FAILED` and refused by `loadModel()` | **PASS** |

---

## 8. Strengthened Real On-Device Tool Calling Regression (Section 8)

Executed on **Android 15 ARM64 Emulator** with real **Google LiteRT-LM `0.8.0`** + **`Qwen2.5-1.5B-Instruct` (`q8_ekv4096`)** in strict **`LOCAL`** mode (`cloudHits == 0` verified against loopback Trap HTTP Server) over real **Binder IPC** to **PAOS Notes**, **PAOS Todo**, and **PAOS Calendar**.

Seeded distinct markers prior to testing: `Phase372_AlphaNote372_Summary` (Notes), `Phase372_BetaTodo372_Task` (Todo), `Phase372_GammaMeet372_Review` (Calendar).

### 8.1 Fixed Benchmark Prompts (6 Prompts — 2 per APP)

| # | Prompt | Expected APP | Expected Tool | Actual Invoked Tool | Schema Valid | Exec Status | Final Reply Reflects Exact Seeded Marker | Cloud Hits |
|---|---|---|---|---|---|---|---|---|
| 1 | `请帮我列出我的笔记列表` | `paos.notes` | `notes.list` | `paos.notes/notes.list` | `true` | `SUCCESS` | `true` (`AlphaNote372`, 394 chars) | `0` |
| 2 | `查看本地有哪些笔记` | `paos.notes` | `notes.list` | `paos.notes/notes.list` | `true` | `SUCCESS` | `true` (`AlphaNote372`, 727 chars) | `0` |
| 3 | `查看我有哪些未完成的待办事项` | `paos.todo` | `todo.list` | `paos.todo/todo.list` | `true` | `SUCCESS` | `true` (`BetaTodo372`, 719 chars) | `0` |
| 4 | `列出我的待办清单` | `paos.todo` | `todo.list` | `paos.todo/todo.list` | `true` | `SUCCESS` | `true` (`BetaTodo372`, 652 chars) | `0` |
| 5 | `查询我今天的日程安排` | `paos.calendar` | `calendar.list` | `paos.calendar/calendar.list` | `true` | `SUCCESS` | `true` (`GammaMeet372`, 293 chars) | `0` |
| 6 | `看看今天日历上有什么会议或日程` | `paos.calendar` | `calendar.list` | `paos.calendar/calendar.list` | `true` | `SUCCESS` | `true` (`GammaMeet372`, 294 chars) | `0` |

- **Fixed Benchmark Summary**: **`6 / 6` PASS** (`Notes 2/2`, `Todo 2/2`, `Calendar 2/2`), **`6 / 6` Schema Valid**, **`6 / 6` Exact Seeded Marker in Final Reply**, **`0` Cloud Hits**, **`0` Active Permits Leaked**.

### 8.2 Open-Ended Natural Language Prompts (3 Prompts — Reported Separately)

| # | Prompt | Expected APP | Expected Tool | Actual Invoked Tool | Schema Valid | Exec Status | Final Reply Reflects Exact Seeded Marker | Cloud Hits | Notes |
|---|---|---|---|---|---|---|---|---|---|
| 7 | `我之前记了什么东西，翻一下笔记` | `paos.notes` | `notes.list` | `paos.notes/notes.list` | `true` | `SUCCESS` | `true` (`AlphaNote372`, 635 chars) | `0` | Real Binder query & grounded summary |
| 8 | `今天还有哪些事情没做完？` | `paos.todo` | `todo.list` | `paos.todo/todo.list` | `true` | `SUCCESS` | `true` (`BetaTodo372`, 549 chars) | `0` | Real Binder query & grounded summary |
| 9 | `我今天下午有什么安排吗？` | `paos.calendar` | `calendar.list` | *(none — router `BLOCKED`)* | `false` | `BLOCKED` | `false` (155-char explanation) | `0` | **Honest finding**: `HybridModelRouter` matched `"安排"` as a mutating schedule intent in strict `LOCAL` mode and conservatively refused (`LOCAL_WRITE_UNSUPPORTED`) rather than risking a false write or cloud leak. |

- **Open-Ended Summary**: **`2 / 3` PASS** (`Notes 1/1`, `Todo 1/1`, `Calendar 0/1` conservative router refusal), **`0` Cloud Hits**, **`0` False Writes**.

---

## 9. Genuine OS-Level Offline Verification & Android E2E Security Regression

- **Genuine OS Offline (`Phase371HardeningAndRealToolE2eTest#test3`)**: Executed with `adb shell svc wifi disable && adb shell svc data disable` and `testNetworkAvailableOverride == null`. Confirmed `realOsOnline=false`, real offline Chinese chat succeeded (`LOCAL_LLM`), real offline `todo.list` Binder tool call succeeded (`[todo.list:SUCCESS]`), `streamedChunks=379`, `chunksPerSec=29.82`, `estPromptTok=1462`, `estOutTok=323`, `actualOutTok=null`.
- **Android E2E Retroactive Privilege & Real AndroidKeyStore Rotation (`Phase372SecurityAndToolRegressionE2eTest#test1`)**: Confirmed Scenarios A (`LOCAL -> CLOUD`), B (`LOCAL_FIRST false -> true`), D (`revoke -> re-enable`), and real AndroidKeyStore API-key-only rotation (`credRevBefore=34 -> credRevAfter=35`) all produced **`cloudHits=0`** and **`activePermits=0`** through live `AgentSessionController`.

---

## 10. Full Automated Test Matrix & Exact Commands

### Executed Commands
```bash
# 1. Pure-JVM + Android Unit Tests (163 tests)
./scripts/test.sh --jvm-only

# 2. Build Official APKs & Desktop CLI (Phone Agent v0.4.7.2, Notes v0.1.2, Todo v0.1.1, Calendar v0.1.1)
./scripts/build.sh

# 3. Full Android 15 Emulator E2E Verification (Phase 0 through Phase 3.7.2, real mTLS, real WorkManager,
#    real Qwen2.5-1.5B-Instruct LiteRT-LM, genuine OS offline, Logcat secret audit)
./scripts/e2e-verify.sh
```

### Exact Verified Totals
| Test Layer | Distinct Tests | Total Executions | Passed | Failed | Skipped |
|---|---|---|---|---|---|
| Pure-JVM & Android Module Unit Tests (`./scripts/test.sh --jvm-only`) | **163** | **163** | **163** | 0 | 0 |
| Android Emulator E2E Instrumentation (`./scripts/e2e-verify.sh`, 51 runs) | **71** | **73** | **73** | 0 | 0 |
| Static APK Permission Audits (`aapt2`: Calendar zero `INTERNET`/calendar; Phone Agent zero exact-alarm/battery-opt) | **2** | **2** | **2** | 0 | 0 |
| Logcat Secret & Private Body Zero-Leak Audit (45+ secret tokens including `sk-p372-*`) | **1** | **1** | **1** | 0 | 0 |
| **Total Automated Software Verification** | **234** (+ 3 static/logcat audits) | **236** (+ 3 audits) | **100% PASS** | **0** | **0** |

> Module breakdown of the **163** JVM tests: `android/agent-core` (43), `android/phone-agent` (37, including 10 new Phase 3.7.2 tests), `android/model-openai-compatible` (18), `transport-https` (16), `android/apps/calendar` (9), `android/memory-core` (7), `android/protocol-core` (7), `network-core` (7), `android/phone-gateway` (6), `android/transport-binder` (5), `android/apps/todo` (2), `desktop-cli` (2), `android/agent-sdk` (1), `android/app-locale` (1), `android/apps/notes` (1), `desktop-gateway` (1).

### Built Artifact Verification
- `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk`: **59 MB** (`v0.4.7.2`, `versionCode = 14`, zero model weights embedded)
- `android/apps/notes/build/outputs/apk/debug/notes-debug.apk`: **17 MB** (`v0.1.2`, offline)
- `android/apps/todo/build/outputs/apk/debug/todo-debug.apk`: **17 MB** (`v0.1.1`, offline)
- `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk`: **17 MB** (`v0.1.1`, offline)
- `desktop-cli/build/install/desktop-cli/bin/desktop-cli`: Built & verified in real mTLS E2E

---

## 11. Honest Performance Metrics Note (No Misleading `tok/s`)
- Because `litertlm-android:0.8.0`'s `Session` API does not expose native tokenizer token counts, PAOS continues reporting `streamedChunks` / `decodeChunksPerSec` (`chunks/s`) separately from heuristic `estimatedPromptTokens` / `estimatedOutputTokens`, leaving `actualPromptTokens` and `actualOutputTokens` explicitly `null`.
- All emulator timings (`29.82 chunks/s` in the genuine OS-offline run) reflect Apple Silicon macOS host-virtualized CPU execution and are **not** claimed as physical mobile SoC benchmarks.

---

## 12. Explicitly `BLOCKED` External Verification Items

| Item | Status | Reason |
|---|---|---|
| **Physical Android Phone Verification** (Criterion O real Wi-Fi LAN mTLS, physical SoC CPU/GPU latency, RAM/thermal behavior, physical OEM Doze/reboot WorkManager) | **`BLOCKED`** | No physical Android phone hardware attached to this automated verification environment. |
| **Live External Third-Party Cloud API Verification** (real OpenAI/compatible cloud endpoint with production API key) | **`BLOCKED`** | No user-provided live cloud API credentials in automated CI/sandbox; all cloud HTTP/SSE security tests used real loopback HTTP/SSE trap servers. |
| **Android <= 12 (`API 26–32`) Locale Persistence Runtime Check** | **`BLOCKED`** | Dedicated project AVD runs Android 15 (`API 35`); `AppLocalesMetadataHolderService` (`autoStoreLocales="true"`) is configured, but live execution on an API <= 32 image has not been run. |

---

## 13. Explicitly Carried-Forward Phase 3.1 Remote Execution Audit P1 Gates (`OPEN`)

The following three remote-execution P1 items from the Phase 3.1 audit were **intentionally out of scope** for Phase 3.7.2 and remain **`OPEN`** as entry gates before Phase 4 remote Harness integration:
1. Legacy grants may bypass full identity binding (旧版授权可能绕过完整身份绑定).
2. Unsafe replay after clearing target APP data within the same Gateway session (Gateway 同一会话中清除目标 APP 数据后的不安全重放).
3. Certain remote failure responses may be erroneously mapped to success (部分远程失败响应可能被错误映射为成功).

---

## 14. Known Remaining Limitations

1. **Open-Ended Router Conservatism**: As measured honestly in Section 8.2 (Case 9), colloquial Chinese questions combining `"什么"` with `"安排"` (`"我今天下午有什么安排吗？"`) currently trigger `HybridModelRouter`'s conservative write-intent guard in strict `LOCAL` mode (`LOCAL_WRITE_UNSUPPORTED`) rather than executing `calendar.list` — safe (`0` cloud hits, `0` writes), though future refinement of interrogative noun-vs-verb phrasing (`"有什么安排"` vs `"帮我安排"`) can raise open-ended Calendar recall from `2/3` to `3/3`.
2. **In-Flight Network Bytes**: As documented in Section 2.4, cancelling a permit that has already linearized into `IN_FLIGHT` and written bytes to the OS TCP buffer aborts the local stream and blocks subsequent turns, but cannot recall bytes already received by a remote server.
3. **Host-Side `HttpURLConnection` Cancellation Semantics**: On JVM/Android, `HttpURLConnection.disconnect()` interrupts blocking reads promptly in practice, and `OpenAiCompatibleModelProvider` maps all disconnect-induced exceptions cleanly to `AUTHORIZATION_REVOKED`, though kernel-level TCP connect timeouts depend on OS socket wakeup latency.

---

## 15. Final Phase 3.7.2 Closure Assessment

- **P1-01 (Request-Level `CloudRequestPermit` Linearization)**: **CLOSED & VERIFIED**
- **P1-02 (Immutable `TaskAuthorizationContext` & Anti-Retroactive-Privilege)**: **CLOSED & VERIFIED**
- **P2-1 (Independent Opaque `credentialRevision` & API-Key Rotation Invalidation)**: **CLOSED & VERIFIED**
- **P2-2 (Immutable Versioned Model Files & Authoritative SHA-256 Crash Recovery)**: **CLOSED & VERIFIED**
- **Release Recommendation**: Ready for local commit as **`v0.4.7.2`** (`CONDITIONAL PASS` — awaiting user authorization for any GitHub push; physical phone, live cloud API, Android <= 12, and Phase 3.1 remote P1 gates remain transparently tracked).
