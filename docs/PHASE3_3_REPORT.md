# PAOS Phase 3.3 (`v0.4.3`) Calendar APP & Three-APP Personal Task Management Report

## 1. Executive Summary

- **Base Commit**: `998c78a5701d69652c06378d131b49b33b3bdf04` (Phase 3.2 `v0.4.2`)
- **Versions & Official APKs Delivered**:
  - **PAOS Phone Agent (`com.paos.phoneagent`)**: `v0.4.3` (`versionCode = 8`) — `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` (`18M`)
  - **PAOS Calendar (`com.paos.calendar`)**: `v0.1.0` (`versionCode = 1`, offline, zero `INTERNET` & zero system calendar permissions verified via `aapt2`) — `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk` (`17M`)
  - **PAOS Notes (`com.paos.notes`)**: `v0.1.2` (`versionCode = 3`, unchanged) — `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` (`17M`)
  - **PAOS Todo (`com.paos.todo`)**: `v0.1.1` (`versionCode = 2`, unchanged) — `android/apps/todo/build/outputs/apk/debug/todo-debug.apk` (`17M`)
- **Objective**: Deliver an independent, offline **PAOS Calendar** APP (`paos.calendar`) with strict UTC/IANA/DST/conflict/revision/idempotency semantics, validate three-APP personal task collaboration (**Notes + Todo + Calendar**) through the generic `PhoneGateway` and `AgentRuntime` (zero Calendar-specific hardcoding), and close the 3 Phase 3.2 UX follow-up items.
- **Automated Verification Result**: **147 distinct automated tests (148 total test executions) PASSED** (**99** JVM/unit/real-mTLS/resource-integrity tests + **48** distinct / **49** executed Android Emulator E2E instrumentation passes; `0` failures, `0` errors, `0` skipped), plus static `aapt2` permission audit, cold-restart Calendar bilingual persistence screenshots, and Logcat zero-leak audit.
- **Scope Discipline**: Phase 4 (Agent-Ailoop, Codex, MCP, Harness) remains deferred; Calendar remote Mac permissions remain default-OFF.

---

## 2. Calendar APP & Three-APP Integration Highlights

See [`docs/CALENDAR_APP.md`](CALENDAR_APP.md) for the complete module and tool specification.

1. **Independent Offline Calendar APK (`android/apps/calendar`)**:
   - Separate APK, separate Linux UID/process, private Room SQLite database (`paos_calendar.db`), shared `CalendarRepository` for both Compose UI and AAP tools.
   - Verified via `aapt2 dump permissions`: requests **zero** `INTERNET`, `READ_CALENDAR`, `WRITE_CALENDAR`, or dangerous permissions; differently signed untrusted callers are rejected with `SecurityException` (`UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToCalendarService`).
2. **Time, DST, Half-Open Intervals & Transactional Writes**:
   - Strict IANA timezone validation and explicit ISO-8601 UTC offset protocol timestamps; spring-forward DST gaps and ambiguous fall-back local UI times are explicitly rejected without silent guessing.
   - Consistent half-open `[startAt, endAt)` semantics across `calendar.list` and conflict checks (adjacent events do not conflict; cross-midnight/month/year events span every touched day).
   - Serialized `writeMutex` + Room `withTransaction` with **idempotency-first** lookup (replaying a committed `idempotencyKey` returns `replayed=true` even after later overlapping events or revision increments), optimistic `expectedRevision` locking, and privacy-safe `METADATA` write receipts (zero private titles/descriptions echoed).
3. **Zero-Hardcoding Agent Integration (`AgentSystemPrompt v1.2.1`)**:
   - `PhoneGateway` automatically discovers `paos.calendar` alongside `paos.notes` and `paos.todo` without modifying `AgentRuntime` or `PhoneGateway` routing.
   - `AgentSystemPrompt` provides minimal generic device local date/time/day-of-week/IANA timeZone context (`nowZoned`, `timeZoneId`) with zero Calendar-specific instructions or tool names.

---

## 3. Phase 3.2 UX Fixes Delivered (Section 10)

| # | Fix | Implementation | Verification |
| --- | --- | --- | --- |
| **10.1** | `SUCCESS_EGRESS_DENIED` eclipsed by `cloudEgressBlocked` | Updated `LocalizedStatusFormatter.resolveToolStatusResId()` and `ToolRecordPill` badge priority to evaluate `status == "SUCCESS_EGRESS_DENIED"` **before** `cloudEgressBlocked`. | `Phase33UxFixesUnitTest` + live Chinese UI verification in `Phase33CalendarAndTriAppE2eTest#test3...` (asserts `"已成功（返回数据未授权）"` on screen when user denies return-data egress after approved `calendar.create`). |
| **10.2** | Unsaved model settings lost on language switch | Migrated non-sensitive Settings draft fields (`providerName`, `baseUrl`, `modelId`, `timeoutSec`, `maxTokens`) to `rememberSaveable(savedConfigKey)`. Added RAM-only `TransientApiKeyDraftStore` (`CharArray` zeroed on save/clear/finish — never written to `SavedState`, disk, or logs). | `Phase33UxFixesUnitTest` + live language-switch recreation check in `Phase33CalendarAndTriAppE2eTest#test4...` + Logcat zero-leak check (`sk-ram-only-draft-999`). |
| **10.3** | Running foreground network service notification not refreshed on language switch | Added `PhoneNetworkForegroundService.ACTION_REFRESH_NOTIFICATION`, `refreshNotificationIfRunning(context)`, `onConfigurationChanged`, and locale-aware channel/title/content/stop-button rebuilding **without** restarting `PhoneNetworkServer` or dropping connections/approvals. Wired in `SettingsTab` and `MainActivity.onCreate`. | Live check in `Phase33CalendarAndTriAppE2eTest#test4...` verifying `PhoneNetworkServer` stays running on the exact same endpoint across `zh-CN` switch and notification refresh. |

---

## 4. Actual Running Calendar Screenshots (Android API 35 Emulator)

Captured automatically during `./scripts/e2e-verify.sh` after real cold `am force-stop` restarts with independent per-app locale settings:

| Simplified Chinese (`zh-CN`) | English (`en`) |
| --- | --- |
| ![Calendar ZH](screenshots/phase3_3/calendar-zh.png) | ![Calendar EN](screenshots/phase3_3/calendar-en.png) |

---

## 5. Executed Commands & Verification Matrix (Section 11)

### 5.1 Commands Executed
```bash
./scripts/doctor.sh
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### 5.2 Section 11 Acceptance Matrix (PASS / FAIL / BLOCKED)

| Area | Verification Scope | Status | Evidence |
| --- | --- | --- | --- |
| **11.1** | Calendar data & time unit tests (ISO-8601 offsets, IANA zones, cross-midnight/month/year, DST gap & overlap, half-open boundaries, range limits) | **PASS** | `CalendarTimeAndValidationUnitTest` (`9` JVM tests) |
| **11.2** | Calendar Room DB & 4 AAP tools (CRUD, sorting, pagination, adjacent non-conflict, conflict structured metadata, explicit `allowOverlap`, concurrent write transaction safety, `expectedRevision` optimistic lock, idempotency-first replay) | **PASS** | `CalendarRoomAndToolsTest` (`3` instrumented tests) |
| **11.3** | Calendar standalone UI & localization (month view, create/edit with native pickers, revision increment, explicit conflict prompt + allow-overlap save, `zh-CN` / `en` / `Follow System` / `ja-JP` fallback, cold-restart persistence, screenshots) | **PASS** | `CalendarUiAndLocalizationE2eTest` + `e2e-verify.sh` cold-restart `uiautomator dump` + `docs/screenshots/phase3_3/` + `LocalizationResourcesIntegrityTest` (expanded to 5 resource modules & 4 APPs) |
| **11.4** | Calendar permission & security isolation (zero `INTERNET` / calendar permissions, separate UID/process, untrusted caller rejected, per-APP local & cloud egress isolation, remote Mac Calendar perms default-OFF) | **PASS** | `e2e-verify.sh` `aapt2 dump permissions` + 4-UID check + `UntrustedCallerSecurityTest` (`3/3`) + `Phase33CalendarAndTriAppE2eTest#test1...` |
| **11.5** | Scenario A: Natural-language scheduling + conflict detection + reschedule (Mock HTTP OpenAI-compatible provider + real Binder IPC) | **PASS** | `Phase33CalendarAndTriAppE2eTest#test2...` |
| **11.6** | Scenarios B & C: Three-APP collaboration (Notes + Todo + Calendar) creating approved Calendar event & Notes summary without auto-completing pending Todos (Mock HTTP OpenAI-compatible provider + real Binder IPC) | **PASS** | `Phase33CalendarAndTriAppE2eTest#test3...` |
| **11.7** | Scenario D: Partial failure (approve 1st write, deny 2nd), stale `expectedRevision`, permission revocation, Calendar uninstalled -> Notes & Todo stay operational | **PASS** | `Phase33CalendarAndTriAppE2eTest#test4...` + `CalendarUninstallResilienceE2eTest` |
| **11.8** | Phase 3.2 UX Fixes 10.1, 10.2, 10.3 | **PASS** | `Phase33UxFixesUnitTest` (`3` JVM tests) + `Phase33CalendarAndTriAppE2eTest#test3...` & `#test4...` |
| **11.9** | Full regression of all 125 prior Phase 0–3.2 automated tests + Logcat zero-leak scan | **PASS** | `99` JVM/unit + `48` distinct (`49` executed) Emulator E2E = **147 distinct / 148 total PASS**, Logcat zero leaks (`.dev-env/logs/e2e-verify-20261208-183719.log`) |
| **11.10** | Real Cloud Model live Scenario C verification (user-authorized API key) | **BLOCKED** | No live cloud LLM API key configured in isolated test environment; Mock HTTP E2E is strictly separated and NOT reported as real cloud model verification. |
| **11.11** | Physical Android phone Wi-Fi LAN verification (Phase 3 Criterion O) | **BLOCKED** | No physical Android handset attached; emulator loopback/adb-forward mTLS remains verified separately. |
| **11.12** | Android 12 and below (`API <= 32`) runtime per-app locale persistence | **BLOCKED** | Isolated environment hosts Android 15 (API 35) AVD; `AppLocalesMetadataHolderService` wiring is verified statically by `LocalizationResourcesIntegrityTest`. |

### 5.3 Exact Automated Test Breakdown
- **JVM / Android Unit / Real mTLS / Resource Integrity (`99 / 99 PASS`)**:
  - `android/agent-core`: `25` (`AgentRuntimeTest` 16 + `SecureToolExecutorTest` 9)
  - `android/apps/calendar`: `9` (`CalendarTimeAndValidationUnitTest` 9)
  - `android/model-openai-compatible`: `9`
  - `transport-https`: `16` (`MutualTlsHttpsIntegrationTest` 8 + `Phase31SecurityClosureMtlsTest` 8)
  - `android/protocol-core`: `7`
  - `network-core`: `7`
  - `android/phone-agent`: `7` (`LocalizationResourcesIntegrityTest` 3 + `Phase33UxFixesUnitTest` 3 + `PhoneAgentUnitTest` 1)
  - `android/phone-gateway`: `6`
  - `android/transport-binder`: `5`
  - `desktop-cli`: `2`, `android/apps/todo`: `2`, `desktop-gateway`: `1`, `android/agent-sdk`: `1`, `android/app-locale`: `1`, `android/apps/notes`: `1`
- **Android Emulator Instrumented E2E (`48` distinct / `49` executed, `0` failures)**:
  - All `38` prior Phase 0–3.2 E2E tests + `1` UntrustedCaller Calendar rejection + `3` `CalendarRoomAndToolsTest` + `1` `CalendarUiAndLocalizationE2eTest` (+1 post-reinstall re-run) + `4` `Phase33CalendarAndTriAppE2eTest` + `1` `CalendarUninstallResilienceE2eTest`.
- **Log File**: `.dev-env/logs/e2e-verify-20261208-183719.log`

---

## 6. Carry-Forward Security & Hardware Gates (Explicitly Tracked)

1. **Phase 3.1 Audit Legacy P1 Security Items (Not Closed by Phase 3.3)**:
   The three P1 items identified in Phase 3.1 audit remain tracked as mandatory entry gates prior to Phase 4 remote Harness integration (Agent-Ailoop / Codex / MCP):
   - Unbounded/uncoordinated cross-device approval queueing and remote rate/budget hardening under automated multi-agent Harness load.
   - Mac Keychain / Secure Enclave private key backing for Desktop Gateway identity keys (currently `0600` isolated PKCS#12 under `$PAOS_ENV_ROOT/desktop`).
   - Physical-network LAN mTLS resilience, certificate rotation UX, and strict Harness-scoped remote policy enforcement.
2. **Pending Live Verifications**: Real Cloud Model Scenario C (`BLOCKED`), Physical Android Phone Wi-Fi LAN (`BLOCKED`), and Android <= 12 per-app locale runtime persistence (`BLOCKED`).
