# PAOS Phase 3.8 (`v0.4.8`) Acceptance Report — Mobile Productization & Legacy Security Closure

- **Version**: PAOS Phone Agent `v0.4.8` (`versionCode = 15`), Notes `v0.1.2`, Todo `v0.1.1`, Calendar `v0.1.1`
- **Base Commit**: `325610342e00829b01052f2333a08cb200972f7f` (`v0.4.7.2`)
- **Verification Date**: 2026-12-10
- **Acceptance Verdict**: **`CONDITIONAL PASS`** (All Phase 3.8 P0 security gates and all three carried-forward Phase 3.1 remote execution P1 gates are **CLOSED**; **247 distinct / 249 executed automated tests PASS** with **0 failures** and **0 Logcat leaks**; only external physical Android phone hardware, live third-party Cloud API credentials, and Android ≤ 12 hardware remain `BLOCKED`.)

---

## 1. Phase 3.8 Scope & Delivered Capabilities

1. **P0 Pre-Requisite Security Closure**:
   - Atomic `(apiKey, boundBaseUrl, credentialRevision)` snapshot consistency eliminating the key-rotation race between `KeystoreSecretStore`, `ModelConfigStore`, `ModelRoutingPolicy`, and `OpenAiCompatibleModelProvider`.
   - Complete closure of all **three carried-forward Phase 3.1 remote execution P1 security gates** (Legacy grant identity binding, same-session APP data-clear unsafe replay, and remote failure mis-mapping).
   - `LocalModelManager` residual crash-recovery hardening (preserving verified legacy `.backup` on restore failure; strict in-memory vs. persisted metadata reconciliation on commit failure).
2. **Mobile Productization (5-Tab Information Architecture)**:
   - Unified Phone Agent into five 1st-level tabs: **Chat (`聊天`)**, **Apps (`应用`)**, **Tasks (`任务`)**, **Memory (`记忆`)**, and **Settings (`设置`)**.
   - Full Material 3 **Light & Dark Theme** (`Follow System` / `Light` / `Dark` via `PaosTheme` + `ThemeSettingsStore`) and complete `zh-CN` / `en` localization parity.
   - Real AAP-sourced **Chat Home Dashboard** (PAOS status, active model mode, connected APPs strip, Today's Todos, Today's Calendar, Recent Notes, example prompts) with zero direct DB reads and zero unapproved cloud calls.
   - Extensible **APP Center** + dedicated **APP Detail** screen (dynamic icon, Open APP, read vs. write capability grouping, expandable raw JSON Schema, local permissions, cloud egress, per-APP recent call history, connection diagnostics).
   - Three-section **Task Center** (**Scheduled** / **Running** / **History**) wired to live `RunCoordinator` + `AgentSessionController` + `ProactiveTaskEngine`.
   - First-level **Memory Center** with explicit `Local Only` (`仅限本机`) vs. `Cloud Authorized` (`已授权云端`) usage badges.
   - Reorganized **Settings** hierarchy (**AI Models**, **Privacy & Security -> Unified Permission Center**, **Device Management**, **General**) plus skippable, upgrade-safe 5-step **First-Launch Onboarding**.
3. **On-Device Router Refinement & Product Delivery**:
   - Fixed `"我今天下午有什么安排吗？"` to route as `SIMPLE_READ_TOOL` (`calendar` -> `LOCAL_LLM`) while keeping mutating/destructive expressions strictly `BLOCKED` in `LOCAL` mode.
   - Added [`scripts/install.sh`](../scripts/install.sh) (ordered in-place `adb install -r` installation/upgrade preserving user data) and [`docs/USER_GUIDE.md`](USER_GUIDE.md), plus updated core docs.

---

## 2. Pre-Requisite Security Fixes (Section 3.1 & 3.3)

### 2.1 API Key & `credentialRevision` Atomic Snapshot Consistency (CLOSED)
- **Root Cause**: `scopedApiKeyProvider` previously read `credentialRevision` and API key in separate steps, and key persistence completed before `ModelRoutingPolicy.update(...)`, leaving a window where an older task could read a newly rotated key before policy invalidation propagated.
- **Implementation**:
  - Added redacted `BoundCredentialSnapshot` and `DefaultModelRoutingPolicy.bindLiveCredentialRevisionProvider(...)` in [`ModelRoutingPolicy.kt`](../android/agent-core/src/main/kotlin/com/paos/agent/core/ModelRoutingPolicy.kt) so `acquireRequestPermit` and `tryEnterNetworkSend` immediately observe live credential revisions under `stateLock` even before `routingPolicy.update(...)` runs.
  - Added lock-synchronized `KeystoreSecretStore.readCredentialSnapshotForRevision(baseUrl, expectedRevision)` + lock-free `AtomicLong` `cachedRevision` and `Boolean` commit results in [`KeystoreSecretStore.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/KeystoreSecretStore.kt) (revision never advances on persistence failure).
  - Serialized credential mutations in [`ModelConfigStore.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/ModelConfigStore.kt), wired fail-closed `cancelAllActivePermits(...)` on persistence failure, and routed [`OpenAiCompatibleModelProvider.kt`](../android/model-openai-compatible/src/main/kotlin/com/paos/model/openai/OpenAiCompatibleModelProvider.kt) through `resolveAuthorizedApiKey(permitSpec)` with `CloudDispatchTestHooks.onBeforeReadCredentialSnapshot`.
- **Verification**: All 6 synchronized-barrier concurrency tests against a real loopback HTTP Trap Server in [`Phase38CredentialConcurrencyBackupAndRouterTest.kt`](../android/phone-agent/src/test/kotlin/com/paos/phoneagent/Phase38CredentialConcurrencyBackupAndRouterTest.kt) PASS:
  1. Key rotated after revision check and before API key read -> old task blocked (`0` HTTP requests with new key).
  2. Request attempted after key saved and before policy updated -> old task blocked via live credential revision provider (`0` HTTP hits).
  3. Already-registered old-credential permit encounters rotation -> cancelled before network send (`0` HTTP hits).
  4. Key persistence failure -> fail-closed, revision unchanged, active permits cancelled.
  5. Cleared credential -> old task rejected (`0` HTTP hits).
  6. New task created after rotation -> succeeds cleanly with new key.

### 2.2 `LocalModelManager` Residual Hardening (CLOSED)
- Verified legacy `.backup` files are now added to `preservedFiles` if `renameTo` fails during startup recovery so orphan cleanup never deletes the sole recoverable artifact ([`LocalModelManager.kt`](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/localmodel/LocalModelManager.kt)).
- On import or metadata commit failure, in-memory `_status` is reconciled strictly against persisted `settingsStore.loadMetadata()` + verified disk state.
- Verified via injected rename-failure & metadata-commit-failure unit tests in [`Phase38CredentialConcurrencyBackupAndRouterTest.kt`](../android/phone-agent/src/test/kotlin/com/paos/phoneagent/Phase38CredentialConcurrencyBackupAndRouterTest.kt).

---

## 3. Closure Evidence for All Three Phase 3.1 Remote P1 Security Gates (Section 3.2)

| Gate | Legacy Vulnerability | Phase 3.8 Fix | Real Verification Evidence | Status |
|---|---|---|---|---|
| **Problem A** | Legacy string-key remote grants bypassed full identity binding | Removed ALL fallback to `toolGrants`/`egressGrants` in [`DeviceStores.kt`](../network-core/src/main/kotlin/com/paos/network/DeviceStores.kt); enforced `grantSchemaVersion >= 2` binding `peerDeviceId`, full 64-hex `peerCertSha256`, `targetDeviceId`, `targetAppScopeKey`, `appId`, `toolName`/`classification`, `toolDefinitionHash`, and `protocolVersion`. Added `countInvalidatedLegacyGrants()` & `purgeInvalidatedLegacyGrants()`. | Real mTLS HTTPS tests in [`Phase38RemoteSecurityClosureMtlsTest.kt`](../transport-https/src/test/kotlin/com/paos/transport/https/Phase38RemoteSecurityClosureMtlsTest.kt): legacy string grant denied; v1 grant denied; mismatched `peerCertSha256` / `targetDeviceId` / `targetAppScopeKey` / `toolDefinitionHash` all denied (`PERMISSION_DENIED`). | **CLOSED** |
| **Problem B** | Clearing target APP data (`pm clear`) within the same Gateway session allowed unsafe replay of old writes | [`AgentAapService.kt`](../android/agent-sdk/src/main/kotlin/com/paos/agent/sdk/AgentAapService.kt) persists a private per-APP `instanceGeneration` UUID (`paos_app_instance_lifecycle_v1`) returned in `app/describe`; [`PhoneGateway.kt`](../android/phone-gateway/src/main/kotlin/com/paos/gateway/PhoneGateway.kt) added `queryLiveAppInstanceGeneration(appId)`; [`SecureToolExecutor.kt`](../android/agent-core/src/main/kotlin/com/paos/agent/core/SecureToolExecutor.kt) binds `appInstanceGeneration` in `RemoteOperationLedger` & `PendingWriteJournal` and refuses replay/retry with `APP_INSTANCE_CHANGED` (`-32025`) whenever instance continuity cannot be proven. | 1) Real mTLS same-session APP-wipe replay test in `Phase38RemoteSecurityClosureMtlsTest` (`APP_INSTANCE_CHANGED`, `0` duplicate writes). 2) Real Android OS `adb shell pm clear com.paos.notes` in `Phase38ProductizationAndSecurityE2eTest#test3` & `test4`: live Binder generation rotated `inst-cf9246e1-...` -> `inst-fd9fa4e7-...`. | **CLOSED** |
| **Problem C** | Certain remote failures / non-2xx `"result"` / contradictory statuses could be mis-mapped to success | Tightened [`HttpsDeviceClient.kt`](../transport-https/src/main/kotlin/com/paos/transport/https/HttpsDeviceClient.kt) (`VALID_SUCCESS_TOOL_STATUSES = setOf("SUCCESS", "REPLAYED")`, rejecting non-2xx HTTP responses carrying `"result"`, `executionSucceeded == false`, `outcomeUncertain == true`, `egressStatus == ALLOWED && output == null`) and [`CompositeDeviceToolExecutor.kt`](../transport-https/src/main/kotlin/com/paos/transport/https/CompositeDeviceToolExecutor.kt) defense-in-depth error mapping (`EXECUTION_TIMEOUT`, `APP_INSTANCE_CHANGED`, `USER_CANCELLED`, etc.); uncertain writes never auto-retry. | Real mTLS HTTPS tests in `Phase38RemoteSecurityClosureMtlsTest`: HTTP 500 with `"result"`, `executionSucceeded=false`, `status=FAILED`, `status=OUTCOME_UNKNOWN`, `outcomeUncertain=true`, `ALLOWED + output=null`, and write timeouts all map cleanly to non-success / uncertain failure with `0` false-success and `0` auto-retry. | **CLOSED** |

---

## 4. Product Information Architecture

Phone Agent (`v0.4.8`) consolidates daily usage into five 1st-level tabs while keeping Notes, Todo, and Calendar as independent offline APKs:

1. **Chat (`聊天`)**: Empty-session Home Dashboard (real AAP summaries + status + mode + quick prompts) & streaming multi-turn chat with safe-only retry.
2. **Apps (`应用`)**: Dynamic extensible APP Center + dedicated APP Detail view (Open APP, read/write capabilities, expandable raw Schema, permissions, cloud egress, recent calls, diagnostics).
3. **Tasks (`任务`)**: Unified Task Center (`Scheduled` / `Running` / `History`).
4. **Memory (`记忆`)**: First-level encrypted Long-Term Memory Center (`Local Only` vs. `Cloud Authorized` scope indicators).
5. **Settings (`设置`)**: Structured into **AI Models**, **Privacy & Security (Unified Permission Center)**, **Device Management**, and **General** (Language, Appearance Light/Dark/System, Version, Setup Guide, User Guide, Security Overview, Advanced Diagnostics).

---

## 5. Five Top-Level Screens & Real Android Emulator Screenshots

All 9 screenshots below were captured directly from the live Android 15 (API 35) ARM64 emulator during `Phase38ProductizationAndSecurityE2eTest#test7_captureAllPhase38EmulatorScreenshots`:

| Screen | Screenshot | Highlights Verified |
|---|---|---|
| 1. Chat Home (Light) | [`01-chat-home-zh.png`](screenshots/phase3_8/01-chat-home-zh.png) | PAOS status, Local Offline banner (`Qwen2.5-1.5B-Instruct`), connected APPs strip, real AAP Today's Todos (`11 项待完成`), Today's Calendar (`今日 7 项`), Recent Notes (`PAOS v0.4.8 产品化清单`), quick prompts, 5-tab bar. |
| 2. Apps Center | [`02-apps-center-zh.png`](screenshots/phase3_8/02-apps-center-zh.png) | Dynamic 3-APP discovery (`11 项能力`), launcher icons, read/write/call counts, `查看详情` & `打开应用`, local & cloud-egress switches. |
| 3. APP Detail | [`03-app-detail-zh.png`](screenshots/phase3_8/03-app-detail-zh.png) | Package/version/instance diagnostics, `打开应用`, separated Read-Only vs. Write capabilities with expandable raw JSON Schema, per-APP call history. |
| 4. Tasks Center | [`04-tasks-center-zh.png`](screenshots/phase3_8/04-tasks-center-zh.png) | 3-section switcher (`定时任务 (4)` / `正在执行 (0)` / `执行历史 (9)`), global pause, Local Rule vs. AI Analysis badges, run-now/history/edit/delete. |
| 5. Memory Center | [`05-memory-center-zh.png`](screenshots/phase3_8/05-memory-center-zh.png) | 1st-level tab, search + category filter chips, `仅限本机` vs. `已授权云端` badges, revision tags (`r1`). |
| 6. Settings | [`06-settings-zh.png`](screenshots/phase3_8/06-settings-zh.png) | Clean section headers (`AI 模型`, `隐私与安全`, `设备管理`, `通用设置`), 4 routing modes with local read-only reminder, Local Model manager (`Qwen2.5-1.5B-Instruct`, `1.49 GB`). |
| 7. Unified Permission Center | [`07-permission-center-zh.png`](screenshots/phase3_8/07-permission-center-zh.png) | Explicit isolation notice + all 6 independent permission domains with direct store-backed `撤销` buttons. |
| 8. Onboarding Wizard | [`08-onboarding-zh.png`](screenshots/phase3_8/08-onboarding-zh.png) | Skippable 5-step setup wizard (`跳过` top-right, progress bar, Language -> Overview -> Discover APPs -> Optional AI Mode -> Ready). |
| 9. Chat Home (Dark Mode) | [`09-chat-dark-zh.png`](screenshots/phase3_8/09-chat-dark-zh.png) | Full dark color scheme (`PaosDarkColorScheme`), adaptive status banner & cards, real AAP items rendered cleanly. |

---

## 6. APP Discovery & Capability Management

- Verified dynamic discovery of `paos.notes`, `paos.todo`, and `paos.calendar` (11 total capabilities) with zero hardcoding of a 3-APP limit.
- Verified APP uninstall -> `APP_UNAVAILABLE` (no crash) -> reinstall -> re-discovery, duplicate `appId` quarantine (`IDENTITY_CONFLICT`), untrusted signature rejection, and live `pm clear` `instanceGeneration` rotation (`inst-cf9246e1-...` -> `inst-fd9fa4e7-...`).
- Verified APP Detail view opens cleanly, expands raw JSON Schema (`notes.list`), and displays privacy-safe per-APP call history.

---

## 7. Unified Permission Center Verification

- Verified `UnifiedPermissionCenterScreen` displays all 6 independent domains without merging switches: Model Routing & Cloud Policy (`policyRevision` / `credentialRevision`), APP Local Tool Permissions, APP Cloud Egress, Memory Cloud Permissions, Proactive Scheduled Tasks, and Remote Device Permissions (including invalidated legacy v1 grant audit & cleanup).
- **Live Revocation E2E (`test2`)**: Clicking `btn_perm_center_revoke_local_paos.notes_notes.read` immediately removed `notes.read` from `PhoneGateway.permissionStore`, and the subsequent real Binder call `gateway.callTool("paos.notes", "notes.list", ...)` immediately returned `PERMISSION_DENIED` (`-32001`).

---

## 8. Proactive Tasks & Long-Term Memory Verification

- **Tasks Center**: Verified 3-section switcher (`Scheduled` / `Running` / `History`) preserves all Phase 3.5 & 3.6 guarantees: `@Upsert` edit preserves historical runs, WorkManager real auto-trigger fires cleanly, stale-worker guards hold, and `RunCoordinator` enforces single active run with manual chat priority.
- **Memory Center**: Verified 1st-level `tab_memory` displays encrypted `paos_memory.db` entries surviving `am force-stop`, distinguishes `Local Only` vs. `Cloud Authorized` entries clearly, and maintains revision- & provider-bound cloud grants + prompt-injection defenses.

---

## 9. Onboarding & In-Place Upgrade Verification

- **Onboarding (`test1`)**: Verified all 5 steps advance cleanly to `Enter PAOS`, `Skip` exits straight to Chat from any step, and neither completing nor skipping expands any local APP or cloud egress permission.
- **In-Place Upgrade (`scripts/install.sh` + `test6`)**: Executed `./scripts/install.sh --serial "$SERIAL"` (ordered `adb install -r`: Phone Agent `v0.4.8` `versionCode=15` -> Notes `v0.1.2` -> Todo `v0.1.1` -> Calendar `v0.1.1`) followed by `am force-stop com.paos.phoneagent`. Confirmed persisted cloud model config, encrypted memories, and valid local permissions survived intact AND onboarding did **not** re-trigger.

---

## 10. Real On-Device LLM Benchmark & Router Regression (Section 11)

Executed on real **Google LiteRT-LM `0.8.0`** running **`Qwen2.5-1.5B-Instruct`** (`q8_ekv4096.litertlm`, `1.49 GiB`, strict `LOCAL` mode with loopback HTTP Trap Server verifying `cloudHits == 0` and `activePermits == 0`):

### 10.1 Fixed 6-Case Tool-Calling Benchmark (`Phase372SecurityAndToolRegressionE2eTest#test2`)
| Case | Suite | APP / Tool | Tool Exec | Schema Valid | Exact Marker in Reply | `cloudHits` |
|---|---|---|---|---|---|---|
| 1 | FIXED | `paos.notes` / `notes.list` | PASS | true | true | 0 |
| 2 | FIXED | `paos.notes` / `notes.list` | PASS | true | false (`reflectsData=true`, multi-note summary) | 0 |
| 3 | FIXED | `paos.todo` / `todo.list` | PASS | true | false (`reflectsData=true`, 11 pending todos) | 0 |
| 4 | FIXED | `paos.todo` / `todo.list` | PASS | true | true | 0 |
| 5 | FIXED | `paos.calendar` / `calendar.list` | PASS | true | false (short 9-char reply over 7 seeded events) | 0 |
| 6 | FIXED | `paos.calendar` / `calendar.list` | PASS | true | true | 0 |
| **Summary** | **FIXED** | **Notes `2/2`, Todo `2/2`, Calendar `2/2`** | **`6/6` (100%)** | **`6/6`** | **`3/6` verbatim (honest 1.5B variance)** | **`0`** |

### 10.2 Open-Ended Natural-Language Benchmark (Separated from Fixed Benchmark)
| Case | Prompt | APP / Tool | Tool Exec | Schema Valid | Exact Marker in Reply | `cloudHits` |
|---|---|---|---|---|---|---|
| 7 | `"我之前记了什么东西，翻一下笔记"` | `paos.notes` / `notes.list` | PASS | true | true | 0 |
| 8 | `"今天还有哪些事情没做完？"` | `paos.todo` / `todo.list` | PASS | true | true | 0 |
| 9 | `"我今天下午有什么安排吗？"` *(Phase 3.8 router fix)* | `paos.calendar` / `calendar.list` | **PASS** *(up from BLOCKED in v0.4.7.2)* | true | false (`reflectsData=true`, 53-char reply) | 0 |
| **Summary** | **OPEN_ENDED** | **3/3 APPs** | **`3/3` (100%)** | **`3/3`** | **`2/3` verbatim** | **`0`** |

### 10.3 Dedicated Phase 3.8 Router & Write-Guard E2E (`Phase38ProductizationAndSecurityE2eTest#test5`)
- `"我今天下午有什么安排吗？"` -> routed to `LOCAL_LLM`, executed `calendar.list:SUCCESS`, `replyLen=61`, `cloudHits=0`.
- All 4 mutating/destructive prompts (`"帮我安排今天下午的会议"`, `"把今天的日程改到明天"`, `"删除这个会议"`, `"取消下午的安排"`) -> strictly `BLOCKED` (`LOCAL_WRITE_UNSUPPORTED`), `0` tools invoked, `0` writes, `0` cloud hits.

---

## 11. Full Automated Regression Results

Executed commands:
```bash
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

| Suite | Module / Scope | Count | Result |
|---|---|---|---|
| Pure-JVM & Android Unit Tests (`./scripts/test.sh --jvm-only`) | `agent-core` (43), `phone-agent` (40), `transport-https` (19), `model-openai-compatible` (18), `apps/calendar` (9), `memory-core` (7), `network-core` (7), `protocol-core` (7), `phone-gateway` (6), `transport-binder` (5), `apps/todo` (2), `desktop-cli` (2), `agent-sdk` (1), `app-locale` (1), `apps/notes` (1), `desktop-gateway` (1) | **169** | **169 / 169 PASS** (0 fail, 0 skip) |
| Android Emulator E2E (`./scripts/e2e-verify.sh`, API 35 ARM64) | Phase 0 through Phase 3.8 across 58 `am instrument` runs (including real `Qwen2.5-1.5B-Instruct`, real OS `svc wifi/data disable`, real macOS Desktop Gateway/CLI over mTLS, real WorkManager auto-trigger, real `pm clear` Binder rotation, real `./scripts/install.sh` upgrade, 9 screenshots) | **78 distinct / 80 executed** | **80 / 80 PASS** |
| Static `aapt2` Permission Audits | Calendar zero `INTERNET`/system-calendar perms; Phone Agent zero exact-alarm/battery-opt perms | **2** | **PASS** |
| Logcat Secret & PII Scan | 48 private bodies, tokens, API keys & PEM markers checked | **48** | **0 leaks (PASS)** |
| **Combined Automated Total** | **JVM + Android E2E** | **247 distinct / 249 executed** | **100% PASS** |

---

## 12. Physical Android Phone & External Environment Verification (Section 14)

Checked via `adb devices` (`List of devices attached` — empty; no physical Android phone or live third-party Cloud API key present in this environment):

| Verification Item | Status | Notes / User Self-Verification Steps |
|---|---|---|
| Physical Android Phone (APK install/upgrade, local model import, CPU/GPU latency, thermal/memory, foreground/background, WorkManager Doze, Wi-Fi LAN Mac mTLS — Criterion O) | **`BLOCKED`** | Connect a physical Android 13+ phone via USB debugging -> run `./scripts/install.sh --launch` -> import `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` in Settings -> test Local/Auto/Cloud modes, WorkManager tasks, and Wi-Fi LAN pairing with `./scripts/desktop.sh`. |
| Live Third-Party Cloud API (OpenAI / DeepSeek / compatible HTTPS endpoint) | **`BLOCKED`** | Configure a real HTTPS API endpoint & key in Settings -> AI Models -> tap Test Connection -> verify hybrid routing, streaming, write approval, and cloud egress prompts. (Loopback HTTP trap servers are **not** counted as live cloud API verification.) |
| Android ≤ 12 (`API 26–32`) Per-App Locale Persistence | **`BLOCKED`** | Requires an Android 12 or lower device/AVD image (`AppLocalesMetadataHolderService` `autoStoreLocales="true"` is configured and statically verified, not runtime-tested on API ≤ 32). |

---

## 13. Known Limitations & Open Items

1. **1.5B On-Device Summarization Variance**: `Qwen2.5-1.5B-Instruct` reliably triggers the right read-only tools (`6/6` fixed + `3/3` open-ended), but when many items exist in Notes/Todo/Calendar (7–11 seeded entries), the 1.5B model occasionally summarizes briefly without repeating every exact ASCII marker verbatim (`fixedExactMarker=3/6`, `openExactMarker=2/3`).
2. **On-Device Model Write Limitation**: By design, `LiteRtLocalModelProvider` declares `supportsWriteTools = false`; mutating/destructive commands remain conservatively blocked in strict `LOCAL` mode and require a write-capable model plus explicit approval.
3. **External Hardware/API Gates**: Physical Android phone (Criterion O), live third-party Cloud API, and Android ≤ 12 runtime locale persistence remain `BLOCKED` pending external hardware/credentials.
4. **Irreversibility of Already-Transmitted Cloud Data**: Request-level `CloudRequestPermit` and atomic credential snapshots prevent unpermitted sends and cancel in-flight sockets promptly, but data already received by an external server cannot be recalled client-side.

---

## 14. Git Workspace & Build Hygiene

- Isolated project environment under `.dev-env/` (`PAOS_ENV_ROOT`) strictly preserved; zero `sudo`, zero global installs, zero host shell config edits.
- Zero model weights (`.litertlm`), SDKs, Gradle caches, or build APKs staged or committed to Git.
- Untouched historical screenshots (`docs/screenshots/phase3_2..phase3_7`) restored cleanly; only new Phase 3.8 screenshots (`docs/screenshots/phase3_8/01..09`) are added.
- Committed locally on `main` (not pushed to remote without explicit user authorization).

---

## 15. Final Acceptance Verdict

**`CONDITIONAL PASS`**

- **Security Gates**: **100% CLOSED** — atomic API key + `credentialRevision` concurrency consistency, all three Phase 3.1 legacy remote execution P1 gates (Problems A, B, C), and `LocalModelManager` backup/commit consistency are closed with real HTTP Trap Server, real mTLS HTTPS, and real Android OS `pm clear` Binder evidence.
- **Productization & Regression**: **100% PASS** — all 5 official tabs, Light/Dark theme, real AAP Home Dashboard, extensible APP Center & Detail, 3-section Task Center, 1st-level Memory Center, Unified Permission Center, upgrade-safe Onboarding, `scripts/install.sh`, `docs/USER_GUIDE.md`, and **247 distinct / 249 executed automated tests** pass with zero failures and zero Logcat leaks.
- **Condition**: Physical Android phone (Criterion O), live external Cloud API credentials, and Android ≤ 12 hardware validation remain `BLOCKED` strictly due to absence of external hardware/credentials in this macOS development environment.
