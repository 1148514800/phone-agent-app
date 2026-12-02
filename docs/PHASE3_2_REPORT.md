# PAOS Phase 3.2 (`v0.4.2`) Multi-Language Support Acceptance & Verification Report

## 1. Executive Summary

- **Base Commit**: `798ccfee488e4342020eee6932a356e50e05ef3b` (Phase 3.1 `v0.4.1`)
- **Versions Delivered**:
  - **PAOS Phone Agent (`com.paos.phoneagent`)**: `v0.4.2` (`versionCode = 7`)
  - **PAOS Notes (`com.paos.notes`)**: `v0.1.2` (`versionCode = 3`, zero `INTERNET` permission verified via `aapt2`)
  - **PAOS Todo (`com.paos.todo`)**: `v0.1.1` (`versionCode = 2`, zero `INTERNET` permission verified via `aapt2`)
- **Objective**: Deliver complete, natural Simplified Chinese (`zh-CN`) and English (`en`, default/fallback) localization with independent per-app **Follow System / 简体中文 / English** settings across all three Android APKs without altering AAP v0.1 protocols, database enums, or Phase 3.1 security guarantees.
- **Automated Verification Result**: **125 / 125 automated tests PASSED** (**87** JVM/unit/real-mTLS/resource-integrity tests + **38** Android Emulator E2E instrumentation passes; `0` failures, `0` errors, `0` skipped), plus real cold-restart (`am force-stop`) independent 3-APP locale verification, 6 live bilingual screenshots, and Logcat zero-leak audit.
- **Scope Discipline**: Phase 4 (Agent-Ailoop, Codex, MCP, Harness) intentionally deferred; Phase 3.1 audit legacy P1 security items remain explicitly tracked in the future remote Harness integration gate and are NOT closed by localization.

---

## 2. Internationalization Technical Design

See [`docs/LOCALIZATION.md`](LOCALIZATION.md) for the complete architecture specification. Highlights:

- **Lightweight Shared Module (`:android:app-locale`)**: Provides `AppLanguageOption`, `AppLocaleManager` (wrapping official AndroidX `AppCompatDelegate.setApplicationLocales` + `LocaleListCompat`), localized ISO-8601 timestamp formatting (`DateTimeFormatter.ofLocalizedDateTime`), and reusable Compose picker widgets (`LanguageSelectorRadioGroup`, `LanguagePickerDialog`).
- **Official Android Per-App Language Configuration**:
  - All three `MainActivity` classes migrated cleanly from `ComponentActivity` to `AppCompatActivity` with `Theme.AppCompat.Light.NoActionBar`.
  - All three APKs declare `res/xml/locales_config.xml` (`en`, `zh-CN`), `android:localeConfig="@xml/locales_config"`, `android:label="@string/app_name"`, and `androidx.appcompat.app.AppLocalesMetadataHolderService` (`autoStoreLocales="true"`).
- **UI-Only Localization & Protocol Isolation**:
  - Added `LocalizedStatusFormatter.kt` and structured `SessionNoticeCode` in `AgentSessionController` so system notices, run states, side effects, data classifications, and device statuses localize dynamically in the UI layer while preserving raw protocol error codes, `appId`, `deviceId`, `toolName`, schemas, `idempotencyKey`, and Room DB enum strings (`pending`/`completed`/`low`/`normal`/`high`).
  - Updated `AgentSystemPrompt` Rule 13 so models follow the user's explicit or message language rather than forcing English replies.

---

## 3. Localization Coverage Across All 3 APPs

| APP | Language Entry Point | Localized Scope |
| --- | --- | --- |
| **PAOS Phone Agent** (`v0.4.2`) | **Settings -> App Language / 应用语言** inline radio card | Bottom navigation (`聊天`/`应用`/`设备`/`设置`), TopAppBar titles & plural subtitles, Chat (composer, welcome, cloud notice, live run states, `停止生成`, `工具调用`, `执行结果未知`, `安全重试`, `标记为已处理`), Apps (`已安装应用`, connection statuses, tools list, `本地应用权限`, `撤销全部权限`, `云端数据传输`, untrusted warnings), Devices (`本机设备`, `局域网服务`, `配对信息`, `配对设备`, SHA-256 verification, `在线`/`离线`, remote tools, `跨设备数据传输`, `解除配对`), Settings (language, model config fields, `保存配置`, `测试连接`, privacy, `高级诊断`), Advanced Diagnostics (tools/schemas, raw JSON mode, call history, unresolved-write warnings), all Security Modals (local/remote `写入` & high-risk `破坏性操作` approvals, `云端数据传输`, `跨设备数据传输`, high-sensitivity warnings), and `PhoneNetworkForegroundService` notification + `停止服务` button. |
| **PAOS Notes** (`v0.1.2`) | Top-bar globe icon (`btn_language_menu`) -> `LanguagePickerDialog` | App title (`PAOS 笔记` / `PAOS Notes`), plural note count, empty state, Create Note dialog (`新建笔记`, `标题`, `正文`, `保存`, `取消`, validation & error messages), Note Details (`笔记详情`, localized creation timestamp), while keeping user note title/content completely untouched. |
| **PAOS Todo** (`v0.1.1`) | Top-bar globe icon (`btn_language_menu`) -> `LanguagePickerDialog` | App title (`PAOS 待办` / `PAOS Todo`), summary metrics & filter chips (`全部`/`待完成`/`已完成`), Create Todo dialog (`新建待办`, `标题`, `描述`, `优先级`: `低`/`普通`/`高`, `截止日期`, `保存`/`取消`, validation errors), Todo Details (`创建时间`/`完成时间` localized, `标记为已完成`), while preserving Room DB canonical enum values (`pending`, `completed`, `low`, `normal`, `high`). |

---

## 4. Actual Running Bilingual Screenshots (Android API 35 Emulator)

Captured automatically during `./scripts/e2e-verify.sh` after real cold `am force-stop` restarts with independent per-app language settings:

| APP | Simplified Chinese (`zh-CN`) | English (`en`) |
| --- | --- | --- |
| **PAOS Phone Agent** | ![Phone Agent ZH](screenshots/phase3_2/phone-agent-zh.png) | ![Phone Agent EN](screenshots/phase3_2/phone-agent-en.png) |
| **PAOS Notes** | ![Notes ZH](screenshots/phase3_2/notes-zh.png) | ![Notes EN](screenshots/phase3_2/notes-en.png) |
| **PAOS Todo** | ![Todo ZH](screenshots/phase3_2/todo-zh.png) | ![Todo EN](screenshots/phase3_2/todo-en.png) |

---

## 5. Language Switching & Cold-Restart Persistence Verification

Verified automatically on the isolated Android 35 emulator (`.dev-env/logs/e2e-verify-20261202-200220.log`):

1. **Independent Per-App Languages Across Cold Restarts**:
   - Set `com.paos.phoneagent = zh-CN`, `com.paos.notes = en`, `com.paos.todo = zh-CN`, ran `am force-stop` on all 3 packages, relaunched all 3:
     - Phone Agent cold-launched in Simplified Chinese (`PAOS 助手`, `聊天`).
     - Notes cold-launched independently in English (`PAOS Notes`) while Phone Agent & Todo remained Chinese.
     - Todo cold-launched in Simplified Chinese (`PAOS 待办`, `待完成`).
   - Swapped to `com.paos.phoneagent = en`, `com.paos.notes = zh-CN`, `com.paos.todo = en`, ran `am force-stop` on all 3 packages, relaunched all 3: verified `PAOS Agent`, `PAOS 笔记`, `PAOS Todo` independently persisted across cold restarts, then cleanly restored all 3 to `Follow System`.
2. **In-Flight Approval Continuity During Live Language Switch**:
   - In `Phase32LocalizationE2eTest#test2...`, switched Phone Agent `zh-CN -> en -> zh-CN` **while the Write Approval modal was open**. Verified the exact same approval dialog re-rendered in English (`Confirm Write Action`) and back in Chinese (`确认写入操作`) with **zero duplicate writes** (delta = 1) and **zero duplicate model turns** (3 turns total), and confirmed live `PhoneNetworkServer` + paired peer mTLS `device/describe` remained operational after switching.

---

## 6. Executed Commands & Test Acceptance Matrix (Section 11)

### 6.1 Commands Executed
```bash
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### 6.2 Section 11 Verification Matrix (15 Requirements)

| # | Requirement | Status | Verified Evidence |
| --- | --- | --- | --- |
| **1** | Simplified Chinese system locale defaults to Chinese across all 3 APPs | **PASS** | `NotesLocalizationE2eTest`, `TodoLocalizationE2eTest`, `Phase32LocalizationE2eTest#test1...` (`Locale.SIMPLIFIED_CHINESE` resource configuration check) |
| **2** | English system locale defaults to English across all 3 APPs (+ unsupported locale fallback) | **PASS** | Same 3 E2E tests (`Locale.US` + unsupported `Locale.FRANCE`/`Locale.GERMANY`/`Locale.JAPAN` -> English) + `AppLocaleUnitTest` |
| **3** | Switching Chinese -> English updates UI immediately | **PASS** | `NotesLocalizationE2eTest`, `TodoLocalizationE2eTest`, `Phase32LocalizationE2eTest#test1...` |
| **4** | Switching English -> Chinese updates UI immediately | **PASS** | `NotesLocalizationE2eTest`, `TodoLocalizationE2eTest`, `Phase32LocalizationE2eTest#test1...` |
| **5** | Manual language persists after APP cold restart | **PASS** | `e2e-verify.sh` real `am force-stop` cold restart across all 3 APPs (`uiautomator dump` + screenshots) |
| **6** | Restoring Follow System works accurately | **PASS** | `NotesLocalizationE2eTest`, `TodoLocalizationE2eTest`, `Phase32LocalizationE2eTest#test1...`, `e2e-verify.sh` |
| **7** | All 3 APPs maintain independent language settings | **PASS** | `e2e-verify.sh` simultaneous `Agent=zh-CN, Notes=en, Todo=zh-CN` & `Agent=en, Notes=zh-CN, Todo=en` cold restart check |
| **8** | Notes creates & queries notes normally in Chinese UI | **PASS** | `NotesLocalizationE2eTest#notesResolvesSystemLocalesSwitchesZhAndEnAndCreatesChineseNote` |
| **9** | Todo creates & completes todos in Chinese UI while preserving DB enums | **PASS** | `TodoLocalizationE2eTest#todoResolvesSystemLocalesSwitchesZhAndEnAndCreatesCompletesTodoPreservingDbEnums` |
| **10** | Phone Agent calls real Notes & Todo tools in Chinese UI | **PASS** | `Phase32LocalizationE2eTest#test2ChineseUiCallsNotesAndTodoToolsAndLocaleSwitchDuringApprovalNeverDuplicatesWriteOrBreaksMtls` |
| **11** | Chinese Write Approval & Cloud Data Egress modals behave accurately | **PASS** | `Phase32LocalizationE2eTest#test2...` (`确认云端数据传输` / `仅允许本次`, `确认写入操作` / `允许执行`) |
| **12** | Switching language does NOT duplicate tool execution or writes | **PASS** | `Phase32LocalizationE2eTest#test2...` (language switched mid-approval; exact delta = 1 todo, exact 3 model turns) |
| **13** | Switching language does NOT break device pairing or mTLS communication | **PASS** | `Phase32LocalizationE2eTest#test2...` (`PhoneNetworkServer` stays running, paired peer retained, live mTLS `device/describe` succeeds) |
| **14** | Resource completeness, format placeholder consistency & zero leaked hardcoded English | **PASS** | `LocalizationResourcesIntegrityTest` (3 tests across all 4 resource modules, all 3 manifests/locales_config, and all 5 Compose UI files) |
| **15** | Full regression of all 117 prior automated tests | **PASS** | **125 / 125 PASS** (`87` JVM/unit/real-mTLS + `38` Android Emulator E2E + Logcat zero-leak audit) |

### 6.3 Full Automated Test Count Summary (125 / 125 PASS)
- **JVM / Unit / Real mTLS / Integrity Tests (`87 / 87 PASS`)**: 83 prior Phase 0–3.1 tests + `AppLocaleUnitTest` (`1`) + `LocalizationResourcesIntegrityTest` (`3`).
- **Android Emulator Instrumented E2E Tests (`38 / 38 PASS`)**: 34 prior Phase 0–3 tests + `NotesLocalizationE2eTest` (`1`) + `TodoLocalizationE2eTest` (`1`) + `Phase32LocalizationE2eTest` (`2`).
- **Log Evidence**: `.dev-env/logs/e2e-verify-20261202-200220.log` (`0` failures, `0` errors, `0` skipped, zero Logcat leaks).

---

## 7. Untranslated Content & Rationale

Per Section 9 (UI vs. Protocol Isolation), the following remain intentionally untranslated:
- **Protocol & Technical Identifiers**: AAP v0.1 JSON-RPC fields, protocol error codes (`OUTCOME_UNKNOWN`, `IDEMPOTENCY_CONFLICT`, etc.), `appId` (`paos.notes`, `paos.todo`, `paos.desktop`), `deviceId`, `toolName` (`notes.create`, `todo.create`), permission strings (`notes.read`, `todo.write`), `idempotencyKey`, and raw JSON Schema / output payloads in Advanced Diagnostics.
- **Database Canonical Enums**: Room DB `status` (`pending`, `completed`) and `priority` (`low`, `normal`, `high`) — localized strictly at UI render time.
- **User Content**: User-authored notes, todos, and chat history.
- **Third-Party Provider Raw Diagnostics**: Sanitized upstream model HTTP error summaries (`ConnectionTestReport.summary`, third-party error messages) are retained alongside localized UI status rows/prefixes.
- **Mac CLI Terminal Output**: Phase 3.2 scope covers the three Android APKs (`Phone Agent`, `Notes`, `Todo`); Mac CLI (`desktop-cli`) remains English developer tooling.

---

## 8. Known Compatibility Limitations & Carry-Forward Gates

1. **Android 12 and Below (API 26–32) On-Device Persistence Verification — `BLOCKED`**:
   - Manifest wiring (`AppLocalesMetadataHolderService` with `autoStoreLocales="true"`) and AppCompat theme compatibility (`minSdk = 26`) are implemented and verified by `LocalizationResourcesIntegrityTest`. However, the isolated environment currently hosts only an Android 15 (API 35) AVD (`paos_api35_arm64_v8a_df5d888d`); live runtime persistence on an Android 8–12 device/emulator remains `BLOCKED` until tested on API <= 32 hardware or AVD.
2. **Physical Android Phone Wi-Fi LAN (Phase 3 Criterion O) — `BLOCKED`**:
   - Remains `BLOCKED` pending physical Android handset verification.
3. **Phase 3.1 Audit Legacy P1 Security Items (Section 13)**:
   - The three P1 security items recorded during Phase 3.1 audit remain tracked in the future remote Harness integration gate and are explicitly NOT closed by Phase 3.2 multi-language work.
