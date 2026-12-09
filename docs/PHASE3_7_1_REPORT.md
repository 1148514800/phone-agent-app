# PAOS Phase 3.7.1 (`v0.4.7.1`) — Hybrid Security & Stability Closure Report

- **Date**: 2026-12-09
- **Base Commit**: `755c271e26d719043c9f328eb43b11ec05de636f` (Phase 3.7 `v0.4.7`)
- **Target Version**: Phone Agent `v0.4.7.1` (`versionCode = 13`); Notes (`v0.1.2`), Todo (`v0.1.1`), Calendar (`v0.1.1`) unchanged
- **Overall Acceptance Verdict**: **`CONDITIONAL PASS`** — Both Phase 3.7.1 **P1 security issues (P1-01, P1-02)** and all **6 P2 stability/accuracy/file/metrics issues** are fixed and verified with request-level HTTP trap servers, concurrency tests, fault injection, **real `Qwen2.5-1.5B-Instruct` 3-APP tool calling (`Notes 2/2`, `Todo 2/2`, `Calendar 2/2`, `cloudHits == 0`)**, and **genuine Android OS-level offline testing (`svc wifi disable` + `svc data disable`, `realOsOnline == false`, zero test overrides)**. All **222 distinct / 224 executed automated tests (`153` JVM + `69` distinct / `71` executed Android Emulator E2E)** and the Logcat zero-leak audit **PASSED 100%**. External hardware/credential checks (physical Android phone / Criterion O Wi-Fi LAN / mobile GPU & thermal, live third-party Cloud API key, Android <= 12 locale persistence) remain **`BLOCKED`**, and the 3 carried-forward Phase 3.1 remote-execution P1 security items remain explicitly open prior to Phase 4.

---

## 1. Issues Identified & Remediation Summary

| ID | Severity | Issue Identified in Phase 3.7 Audit | Remediation Implemented |
|---|---|---|---|
| **P1-01** | **P1** | `ProactiveTaskEngine` only checked `routingMode == LOCAL`; under `LOCAL_FIRST` with `allowCloudFallbackInLocalFirst == false`, background AI tasks could still invoke `modelConfigStore.buildProvider()`. Cloud Connection Test in `MainActivity` also bypassed `LOCAL` mode. | Introduced unified `ModelRoutingPolicy` (`DefaultModelRoutingPolicy`) + `PolicyEnforcingCloudModelProvider` + `OpenAiCompatibleModelProvider.preRequestAuthorizationGate`. All 4 cloud request origins (`FOREGROUND_CHAT`, `FOREGROUND_FALLBACK`, `BACKGROUND_PROACTIVE_AI`, `CONNECTION_TEST`) pass through the same policy gate inside `ModelConfigStore.buildProvider(...)`, `ProactiveTaskEngine`, `AgentSessionController`, and `MainActivity`. |
| **P1-02** | **P1** | `AgentSessionController` fallback evaluated stale start-of-run `activeRoutingMode` / `allowCloudFallbackInLocalFirst` / `networkAvailable` / `cloudProviderCandidate`; revoking cloud authorization mid-run (during local inference, memory/egress dialog wait, multi-turn cloud tool calling, or background AI execution) did not immediately abort active sockets or block next turns. | Added monotonic `ModelAuthorizationSnapshot.revision` + synchronized `withCloudAuthorizationGate(...)` + socket-tracking `OpenAiCompatibleModelProvider.cancelActiveRequest()`. Re-checks live policy at all 6 checkpoints (foreground send, background send, post-local-failure fallback using live state, every multi-turn `AgentRuntime` turn, immediately after async memory/egress confirmation, and connection tests). Revocation immediately disconnects active HTTP/SSE connections and blocks subsequent turns/tools without touching local rule or local LLM runs. |
| **P2-1** | **P2** | `LocalModelManager.runInference()` auto-loaded `engine.load()` outside full exception handling, risking permanent `LOADING` state; config changes (`backend`/`maxContextTokens`) were saved without reload consistency; cancelling an old request could abort a newer request. | Unified manual and auto loading into `ensureLoadedLocked()` with full exception/OOM/cancel cleanup (`engine.unload()`) and `finally` state guard; added `loadedBackend` / `loadedMaxContextTokens` / `requiresReload` / `reloadModel()` and automatic reload on config drift; added generation-scoped `cancelActiveGeneration(expectedGenerationId)`. |
| **P2-2** | **P2** | `HybridModelRouter` misclassified Chinese/English delete/cancel/clear/reschedule/multi-app-read/analysis prompts (e.g., `"删除昨天的笔记"`, `"取消明天的会议"`, `"清空已完成的待办"`, `"把这个日程改到下周"`, `"列出我的待办和日程"`, `"根据已有笔记分析项目进度"`) as `SIMPLE_CHAT`. | Added structured `TaskClassificationFeatures` extraction (`extractFeatures`), `MULTI_APP_READ` and `AMBIGUOUS_OR_ELLIPTICAL` complexity tiers, registered tool capability hints, multi-turn elliptical resolution, Chinese noun/verb disambiguation (e.g. `"日程安排"` read vs. `"安排..."` write), and strict `LOCAL_WRITE_UNSUPPORTED` refusal in `LOCAL` mode. |
| **P2-3** | **P2** | `LiteRtLocalModelProvider` used `takeLast(6)` + naive character truncation, risking truncation of current user prompts, system boundaries, or tool call/result pairs. | Implemented 6-tier priority `LocalContextBudgetManager` with `ConservativeTokenEstimator`, reserved output tokens, atomic tool-call/result pair preservation, `[UNTRUSTED_APP_DATA]` / `[PERSONAL_MEMORY_REFERENCE]` tag preservation, and explicit `ModelErrorType.CONTEXT_LIMIT_EXCEEDED` on overflow. |
| **P2-4** | **P2** | Real on-device `Qwen2.5-1.5B-Instruct` succeeded on `notes.list` and `calendar.list` in Phase 3.7, but failed `todo.list` due to missing date/enum format hints and `LiteRtLocalModelProvider` stripping the tool schema & appending `"Do not output JSON"` on `INVALID_ARGUMENTS` error turns. | Added `LocalStructuredToolCallParser.selectCandidateTools` (narrowing strictly within authorized tools), explicit schema format/enum/`YYYY-MM-DD`/ISO-8601 hints & schema-derived examples, and bounded validation-error correction retries (max 2 turns via `LocalContextBudgetManager` + 1 malformed-JSON retry in `LiteRtLocalModelProvider`) strictly preserving `JsonSchemaValidator` and `SecureToolExecutor`. |
| **P2-5** | **P2** | `LocalModelManager` deleted the existing target model file before renaming the staged file, risking loss of a working model on replacement failure. | Rewrote import as a transactional swap: stages to unique `*.<nonce>.importing`, checks disk space, exact expected size, min size, magic header, full SHA-256, and optional expected SHA-256 (`FINGERPRINT_AND_HEADER_ONLY` vs. `EXPECTED_SHA256_MATCHED`), moves same-named target to `.backup`, commits metadata synchronously via `commit()`, rolls back `.backup` on any failure/cancel, and recovers crashed `.importing`/`.backup` on startup. |
| **P2-6** | **P2** | `LocalInferenceEngineAdapter` equated streaming callback count to decoded tokens (`tok/s`) and character division to prefill tokens. | Verified via `javap` that `litertlm-android:0.8.0` `Session` exposes no tokenizer count API. Separated `streamedChunks` / `decodeChunksPerSec` (`chunks/s`), conservative `estimatedPromptTokens` / `estimatedOutputTokens`, and `actualPromptTokens = null` / `actualOutputTokens = null` / `actualDecodeTokensPerSec = null`. Updated UI and documentation accordingly. |

---

## 2. P1-01 & P1-02 Verification Evidence

- **Core Implementation**:
  - `android/agent-core/src/main/kotlin/com/paos/agent/core/ModelRoutingPolicy.kt` (`DefaultModelRoutingPolicy`, `ModelAuthorizationSnapshot`, `PolicyEnforcingCloudModelProvider`)
  - `android/model-openai-compatible/src/main/kotlin/com/paos/model/openai/OpenAiCompatibleModelProvider.kt` (`preRequestAuthorizationGate`, socket-level `cancelActiveRequest()`)
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/ModelConfigStore.kt` (guarded `buildProvider(origin, expectedRevision)`)
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/proactive/ProactiveTaskEngine.kt` (unified policy check + live mid-run revocation observer)
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/session/AgentSessionController.kt` (live revocation observer, live fallback re-read, post-async-prompt re-check)
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/MainActivity.kt` (`ModelRequestOrigin.CONNECTION_TEST` guarded test button)
- **Automated Evidence**:
  - `Phase371PolicyRouterContextAndToolsTest#unifiedModelRoutingPolicyGovernsAllOriginsConsistently` (JVM) — PASS
  - `Phase371PolicyRouterContextAndToolsTest#midRunCloudPolicyRevocationStopsSubsequentCloudTurnsAndConcurrentRaces` (JVM, 16-thread `CountDownLatch` race + multi-turn `AgentRuntime` revocation) — PASS
  - `Phase371LocalLifecycleFileAndHttpGateTest#realHttpTrapServerVerifiesZeroCloudCallsInLocalAndUnauthorizedLocalFirstAndMidStreamRevocation` (JVM, real loopback `ServerSocket` HTTP/SSE trap server) — PASS
  - `Phase371HardeningAndRealToolE2eTest#test1_p1UnifiedPolicyAndLiveRevocationAcrossAllEntryPoints` (Android 15 Emulator, real `LoopbackMockHttpServer` trap across all 8 runtime entry-point & revocation scenarios; logcat: `All 8 P1 policy & live revocation E2E checks PASSED (finalCloudHits=3)`) — PASS

---

## 3. P2 Remediation Results

| P2 Area | Status | Primary Evidence |
|---|---|---|
| **P2-1 Model Lifecycle (`LocalModelManager`)** | **PASS** | `Phase371LocalLifecycleFileAndHttpGateTest#localModelManagerAutoLoadFaultRecoveryConfigDriftReloadAndGenerationScopedCancel` + `Phase37OnDeviceLlmAndHybridE2eTest#test1` |
| **P2-2 Router Classification (`HybridModelRouter`)** | **PASS** | `Phase371PolicyRouterContextAndToolsTest#upgradedHybridRouterClassifiesAuditEdgeCasesAndEllipticalFollowUpsAccurately` + `Phase371HardeningAndRealToolE2eTest#test2` (strict `LOCAL` blocks `"删除昨天的笔记"`, `"把这个日程改到下周"`; allows `"查询我今天的日程安排"`) |
| **P2-3 Context Budget (`LocalContextBudgetManager`)** | **PASS** | `Phase371PolicyRouterContextAndToolsTest#localContextBudgetManagerEnforcesPrioritiesAtomicToolPairsAndOverflowDetection` + `Phase371LocalLifecycleFileAndHttpGateTest#liteRtProviderRetriesMalformedToolJsonOnceAndRejectsOversizedContextCleanly` |
| **P2-4 On-Device Tool Calling (Notes / Todo / Calendar)** | **PASS** | `Phase371PolicyRouterContextAndToolsTest#candidateToolFilteringNarrowsStrictlyWithinAuthorizedToolsAndShowsFormatHints` + `Phase371HardeningAndRealToolE2eTest#test2` (**Notes 2/2, Todo 2/2, Calendar 2/2**) + `Phase37OnDeviceLlmAndHybridE2eTest#test3` (**Todo + Notes + Calendar 3/3**) |
| **P2-5 Transactional File Import & Crash Recovery** | **PASS** | `Phase371LocalLifecycleFileAndHttpGateTest#transactionalFileImportPreservesOldModelOnFailuresAndRecoversIncompleteImportsOnStartup` |
| **P2-6 Honest Metrics (`chunks/s` vs. `actualTokens`)** | **PASS** | `LocalInferenceEngineAdapter.kt`, `LocalModelSettingsCard.kt`, `Phase371LocalLifecycleFileAndHttpGateTest`, `PAOS_PHASE37_BENCHMARK`, `PAOS_PHASE371_OFFLINE` |
| **UI Bilingual Strings (`zh-CN` / `en`)** | **PASS** | `LocalizationResourcesIntegrityTest` PASS (zero missing keys / mismatched format args) |

---

## 4. Executed Commands & Exact Automated Test Counts

### Commands Executed
```bash
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### Exact Test Breakdown (`222` Distinct / `224` Total Executions — `100%` PASS, `0` Failures)
- **JVM Unit Tests (`153` PASS, `0` failures; `+9` new in Phase 3.7.1)**:
  - `android/agent-core`: `43` (`+5`: `Phase371PolicyRouterContextAndToolsTest`)
  - `android/phone-agent`: `27` (`+4`: `Phase371LocalLifecycleFileAndHttpGateTest`)
  - `android/model-openai-compatible`: `18`
  - `transport-https`: `16`
  - `android/apps/calendar`: `9`
  - `android/memory-core`: `7`
  - `android/protocol-core`: `7`
  - `network-core`: `7`
  - `android/phone-gateway`: `6`
  - `android/transport-binder`: `5`
  - `android/apps/todo`: `2`
  - `desktop-cli`: `2`
  - `android/agent-sdk`: `1`
  - `android/app-locale`: `1`
  - `android/apps/notes`: `1`
  - `desktop-gateway`: `1`
- **Android Emulator Instrumentation E2E Tests (`69` distinct / `71` executed — `100%` PASS; `+3` new in Phase 3.7.1)**:
  - Phase 0–3.7 regression suites: `66` distinct / `68` executed PASS
  - `Phase371HardeningAndRealToolE2eTest`: **`3` PASS** (`test1` P1 policy & live revocation, `test2` real 3-APP on-device tool calling, `test3` genuine OS-level offline test)
- **Static & Privacy Audits**:
  - `aapt2` Calendar zero `INTERNET`/system calendar permissions: **PASS**
  - `aapt2` Phone Agent zero exact-alarm/ignore-battery-optimization permissions: **PASS**
  - Logcat zero-leak scan (private notes/todos/calendar/chat/proactive/memory bodies & all API/private keys): **PASS**

---

## 5. Actual Network Request Interception Test Results

| Scenario | Entry Point | Mode / Config | Expected HTTP Hits | Actual HTTP Hits | Status |
|---|---|---|---|---|---|
| Strict Local Mode | Foreground Chat, Fallback, Background AI, Connection Test | `LOCAL` (`fallback=true`) | `0` | `0` | **PASS** |
| Local-First Unauthorized | Foreground Write, Background AI (`SKIPPED`), Connection Test | `LOCAL_FIRST` (`fallback=false`) | `0` | `0` | **PASS** |
| Local-First Authorized | Foreground complex/fallback cloud call | `LOCAL_FIRST` (`fallback=true`) | `1` | `1` | **PASS** |
| Mid-Local-Inference Revocation | Turn off `allowCloudFallbackInLocalFirst` while local runs -> fail local | `LOCAL_FIRST` -> `fallback=false` | `0` | `0` | **PASS** |
| Mid-Memory-Prompt Switch to `LOCAL` | Open cloud memory egress dialog -> switch to `LOCAL` -> tap Allow | `CLOUD` -> `LOCAL` | `0` | `0` | **PASS** |
| Mid-Multi-Turn Cloud Tool Calling Revocation | Turn 1 returns `notes.list` -> revoke to `LOCAL` -> block Turn 2 | `CLOUD` -> `LOCAL` | `1` (Turn 1 only) | `1` (Turn 2 blocked) | **PASS** |
| Mid-Background-AI-Task Revocation | Turn 1 returns `todo.list` -> revoke to `LOCAL` -> block Turn 2 | `CLOUD` -> `LOCAL` | `1` (Turn 1 only) | `1` (Turn 2 blocked) | **PASS** |
| Mid-Stream SSE Revocation | Revoke to `LOCAL` after SSE chunk 1 received | `LOCAL_FIRST` -> `LOCAL` | Aborted (`AUTHORIZATION_REVOKED`) | Socket disconnected, `AUTHORIZATION_REVOKED` | **PASS** |
| Concurrent Config-vs-Dispatch Race | 16 threads hitting gate with stale revision after revocation | `LOCAL_FIRST` (`fallback=true -> false`) | `0` stale passes | `0` | **PASS** |
| Local Rule & Local LLM Unaffected | Local `RULE` proactive task + local LLM under `LOCAL` mode | `LOCAL` | `0` | `0` (`COMPLETED`) | **PASS** |
| Genuine OS Offline (NO Test Override) | `adb shell svc wifi disable` + `svc data disable`, `testNetworkAvailableOverride=null` | `LOCAL`, `realOsOnline=false` | `0` (OS offline) | `0` (Chat + `todo.list:SUCCESS`) | **PASS** |

---

## 6. Real On-Device `Qwen2.5-1.5B-Instruct` Tool Calling Across All 3 APPs

> Measured on real `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` (`LiteRT-LM 0.8.0` CPU) in strict `LOCAL` mode with `cloudHits == 0` and real Binder IPC (`AgentRuntime` -> `JsonSchemaValidator` -> `SecureToolExecutor` -> `PhoneGateway`). Zero mocks, zero prompt hardcoding.

| APP | Prompt (Natural Language) | Expected Tool | Actual Tool Record(s) | Route Source | Cloud Hits | Result |
|---|---|---|---|---|---|---|
| **PAOS Notes** | `请帮我列出我的笔记列表` | `notes.list` | `[notes.list:SUCCESS]` | `LOCAL_LLM` | `0` | **PASS** |
| **PAOS Notes** | `查看本地有哪些笔记` | `notes.list` | `[notes.list:SUCCESS]` | `LOCAL_LLM` | `0` | **PASS** |
| **PAOS Todo** | `查看我有哪些未完成的待办事项` | `todo.list` | `[todo.list:SUCCESS]` | `LOCAL_LLM` | `0` | **PASS** |
| **PAOS Todo** | `列出我的待办清单` | `todo.list` | `[todo.list:SUCCESS]` | `LOCAL_LLM` | `0` | **PASS** |
| **PAOS Calendar** | `查询我今天的日程安排` | `calendar.list` | `[calendar.list:SUCCESS]` | `LOCAL_LLM` | `0` | **PASS** |
| **PAOS Calendar** | `看看今天日历上有什么会议或日程` | `calendar.list` | `[calendar.list:SUCCESS]` | `LOCAL_LLM` | `0` | **PASS** |
| **Strict Write Guard** | `删除昨天的笔记` / `把这个日程改到下周` | Blocked | `[]` (`LOCAL_WRITE_UNSUPPORTED`) | `BLOCKED` | `0` | **PASS** |

- **Per-APP Success Rates**: **Notes `2/2` (`100%`)**, **Todo `2/2` (`100%`)**, **Calendar `2/2` (`100%`)** (plus `3/3` in `Phase37OnDeviceLlmAndHybridE2eTest#test3` and `todo.list:SUCCESS` under genuine OS offline in `test3`).
- **Known Limitation Note**: Compact 1.5B models remain read-only (`supportsWriteTools = false`) and can still exhibit phrasing sensitivity on complex multi-constraint queries; multi-APP planning, writes, and ambiguous tasks continue to require Cloud LLM under explicit authorization.

---

## 7. Model Lifecycle & Transactional File Import Fault Tests

- **Auto-Load Failure Recovery**: Injected native load exception inside `runInference()` -> verified state transitions cleanly to `FAILED` (never stuck in `LOADING`), `engine.unload()` cleans partial resources, and subsequent retry loads to `READY`.
- **Config-Drift Reload**: Changing `backend` (`CPU -> GPU`) or `maxContextTokens` (`2048 -> 4096`) while loaded sets `requiresReload = true`, exposes **Reload Model** in Settings UI, and automatically reloads the engine on next inference with the exact updated config.
- **Generation-Scoped Cancellation**: Verified `cancelActiveGeneration(staleGenId)` does not cancel a newer active `activeGenId`.
- **Transactional Replacement & Crash Recovery**: Verified corrupt header, truncated size mismatch, wrong expected SHA-256, insufficient disk space, and failed synchronous metadata `commit()` all fail cleanly while keeping the previously installed model intact and usable (`keptPreviousModel == true`). Verified startup recovery removes orphaned `*.importing` files and restores a valid `.backup` file when a target is missing after a simulated crash.

---

## 8. Corrected On-Device Inference Performance Statistics

> Measured on Apple M5 macOS host running dedicated Android 15 (`API 35`, `arm64-v8a`) Emulator (`4096 MB` RAM, `4` vCPU, `arm64.nosme`). **Emulator metrics are NOT equivalent to physical mobile phone SoC/thermal/battery performance.**

| Metric | Value (`PAOS_PHASE37_BENCHMARK` / `PAOS_PHASE371_OFFLINE`) | Measurement Basis |
|---|---|---|
| **Model & Backend** | `Qwen2.5-1.5B-Instruct` (`1.49 GiB`, `q8_ekv4096`, `LiteRT-LM 0.8.0` CPU) | Real model, zero mocks |
| **Import Time (`1.49 GiB` + full SHA-256)** | `2,802 ms` | Measured wall clock |
| **Model Cold Load Time** | `3,728 ms` | Measured wall clock |
| **Time to First Chunk (TTFT)** | `2,064 ms` | Measured wall clock |
| **Streaming Throughput (`chunks/s`)** | `25.40 chunks/s` (short chat, `11` chunks) / `30.75 chunks/s` (offline tool summary, `287` chunks) | Exact `ResponseCallback.onNext` callback rate (`chunks/s`, NOT mislabelled as native `tok/s`) |
| **Estimated Prompt / Output Tokens** | `102` / `23` (short chat); `1,470` / `292` (offline tool summary) | Conservative `ConservativeTokenEstimator` heuristic |
| **Actual Native Token Counts** | `null` (`actualPromptTokens = null`, `actualOutputTokens = null`) | LiteRT-LM `0.8.0` `Session` API does not expose tokenizer counts |
| **Process PSS Memory** | Baseline `179 MB` -> Loaded `2,027 MB` -> Peak Inference `2,830 MB` -> Post-Unload `233 MB` | `Debug.getMemoryInfo().totalPss` |

---

## 9. Unfinished Items, External Blockers & Carried-Forward History

### External Environment `BLOCKED` Items (Unchanged — Never Fabricated)
1. **Physical Android Phone Hardware (`BLOCKED`)**: Real mobile SoC CPU/GPU/NPU inference speed, thermal throttling, battery impact, OEM Doze scheduling, and Criterion O physical Wi-Fi LAN mTLS pairing remain untested without a physical Android phone attached.
2. **Live Third-Party Cloud API Verification (`BLOCKED`)**: Automated verification uses real loopback HTTP/SSE servers; live third-party Cloud API testing requires user-provided API credentials.
3. **Android <= 12 Per-App Locale Persistence (`BLOCKED`)**: Carried forward from Phase 3.2 (only Android 15 API 35 AVD is present).

### Carried-Forward Phase 3.1 Remote-Execution P1 Security Gates (Still **OPEN** for Phase 4)
Phase 3.7.1 intentionally focused on hybrid local/cloud security & stability and does **NOT** close the three carried-forward Phase 3.1 cross-device remote-execution P1 audit items:
1. Legacy grants may bypass full identity binding (旧版授权可能绕过完整身份绑定).
2. Unsafe replay after clearing target APP data within the same Gateway session (Gateway 同一会话中清除目标 APP 数据后的不安全重放).
3. Certain remote failure responses may be erroneously mapped to success (部分远程失败响应可能被错误映射为成功).

These remain mandatory pre-entry blockers before expanding remote control or starting Phase 4 Harness/MCP integration.

---

## 10. Built Artifacts & Git Status

### Built Artifacts (Verified, Zero Bundled Weights)
- **Phone Agent (`v0.4.7.1`, `versionCode = 13`)**: `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` (`58 MB`)
- **Notes (`v0.1.2`, offline)**: `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` (`17 MB`)
- **Todo (`v0.1.1`, offline)**: `android/apps/todo/build/outputs/apk/debug/todo-debug.apk` (`17 MB`)
- **Calendar (`v0.1.1`, offline)**: `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk` (`17 MB`)
- **Desktop CLI / Gateway**: `desktop-cli/build/install/desktop-cli/bin/desktop-cli`

### Git Workspace & Commit
- Model weights remain strictly isolated inside gitignored `.dev-env/models/` (zero `.litertlm` / `.task` / `.gguf` files tracked or committed).
- Committed locally on `main` (not pushed to GitHub without explicit user authorization).

---

## 11. Final Acceptance Verdict

**`CONDITIONAL PASS`**

- All Phase 3.7.1 **P1 security issues (P1-01, P1-02)** and all **P2 stability, routing, context budget, 3-APP real on-device tool calling, transactional import, and metrics accuracy items** are fixed and verified with real HTTP trap servers, concurrency races, real `Qwen2.5-1.5B-Instruct` inference across Notes/Todo/Calendar (`6/6`), genuine OS-level offline testing, and full regression (`222` distinct / `224` executed automated tests, `0` failures, Logcat zero-leak audit PASS).
- Physical Android phone hardware verification, live external Cloud API runs, Android <= 12 locale persistence, and the 3 carried-forward Phase 3.1 remote P1 security gates remain transparently tracked as `BLOCKED` / open prior to Phase 4.
