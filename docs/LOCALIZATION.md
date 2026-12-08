# PAOS Android Localization & Internationalization Guide (`v0.4.3`)

## 1. Architecture Overview

PAOS Phase 3.2 & Phase 3.3 establish a lightweight, extensible, Android-native localization architecture shared across all four independent Android APKs (**PAOS Phone Agent**, **PAOS Notes**, **PAOS Todo**, and **PAOS Calendar**) without introducing heavy third-party i18n frameworks or mutating global OS language settings.

| Component | Module | Responsibility |
| --- | --- | --- |
| **Per-App Locale Helper** | `:android:app-locale` | `AppLanguageOption` (`FOLLOW_SYSTEM`, `SIMPLIFIED_CHINESE`, `ENGLISH`), `AppLocaleManager` wrapping `AppCompatDelegate.setApplicationLocales` / `LocaleListCompat`, localized ISO-8601 date/time formatting, and reusable Compose picker UI (`LanguageSelectorRadioGroup`, `LanguagePickerDialog`). |
| **Native Android Resources** | `:android:phone-agent`, `:android:apps:notes`, `:android:apps:todo`, `:android:apps:calendar` | English default/fallback (`res/values/strings.xml`), Simplified Chinese (`res/values-zh-rCN/strings.xml`), `plurals`, and `res/xml/locales_config.xml`. |
| **Per-App Persistence & System Sync** | Each APK's `AndroidManifest.xml` | `android:localeConfig="@xml/locales_config"` (Android 13+ `LocaleManager` two-way sync), `AppLocalesMetadataHolderService` with `autoStoreLocales="true"` (Android 8–12 persistence), `android:label="@string/app_name"`, and `Theme.AppCompat.Light.NoActionBar`. |
| **UI-Layer Status Formatting** | `LocalizedStatusFormatter.kt` (`:android:phone-agent`) | Maps protocol-level enums (`RunState`, `SideEffect`, `DataClassification`, `AppConnectionStatus`, `DeviceType`, `SessionNoticeCode`) to localized UI strings without altering protocol payloads. |

---

## 2. Per-App Language Mechanism (API 26–35)

1. All three `MainActivity` classes extend `androidx.appcompat.app.AppCompatActivity` (a subclass of `ComponentActivity`, fully compatible with Jetpack Compose `setContent { ... }` and Material 3).
2. Selecting a language calls `AppLocaleManager.applyOption(option)` -> `AppCompatDelegate.setApplicationLocales(option.toLocaleListCompat())`:
   - **Follow System (`FOLLOW_SYSTEM`)**: sets `LocaleListCompat.getEmptyLocaleList()`. The app responds automatically to system locale changes and falls back to English for unsupported system locales.
   - **Simplified Chinese (`SIMPLIFIED_CHINESE`)**: sets `LocaleListCompat.forLanguageTags("zh-CN")`.
   - **English (`ENGLISH`)**: sets `LocaleListCompat.forLanguageTags("en")`.
3. **Android 13+ (API 33+)**: AppCompat delegates directly to the platform `LocaleManager`, keeping in-app selection and **System Settings -> Apps -> App Language** strictly synchronized.
4. **Android 8–12 (API 26–32)**: `AppLocalesMetadataHolderService` (`autoStoreLocales="true"`, `exported="false"`, zero extra permissions) automatically persists per-app locale choices across process restarts.
5. **Independence**: Each APK (`com.paos.phoneagent`, `com.paos.notes`, `com.paos.todo`, `com.paos.calendar`) maintains its own independent language preference and never modifies global device locale.

---

## 3. Lifecycle & Runtime Safety During Activity Recreation

When a user switches language, Android recreates the foreground `Activity`. PAOS guarantees zero duplicate execution or state loss:

- **Application-Scoped Singletons**: `PhoneGateway`, `SecureToolExecutor`, `AgentSessionController`, `SharedUiInteractionCoordinator`, `PhoneNetworkServer`, `ModelConfigStore`, `DeviceTrustStore`, `DevicePermissionStore`, `NotesRepository`, and `TodoRepository` all live on the `Application` object (never tied to `Activity` lifecycle).
- **Pending Approval Continuity**: Active write approval (`pendingApproval`) and cross-device egress (`pendingCrossDeviceEgress`) flows live in `SharedUiInteractionCoordinator`. Recreating `MainActivity` immediately re-renders the exact same pending modal in the new language without cancelling, auto-approving, or re-dispatching tools.
- **UI State Preservation**: Tab selection (`selectedTab`), diagnostics screen toggle (`showDebugConsole`), Notes detail selection (`selectedNoteId`), Todo filters (`statusFilter`), Calendar selected date/month, and non-sensitive Settings model draft fields (`providerName`, `baseUrl`, `modelId`, `timeoutSec`, `maxTokens`) use `rememberSaveable`. Unsaved API Key drafts live strictly in process RAM via `TransientApiKeyDraftStore` (zeroed on save/clear/finish — never written to `SavedState`, disk, or logs).
- **No Redundant Side Effects & In-Place Notification Refresh**: `MainActivity` guards initial `gateway.rescanApps()` when `apps` is already populated, and `PhoneNetworkServer` stays continuously running while `PhoneNetworkForegroundService.refreshNotificationIfRunning()` updates the notification channel, title, body, and stop button text in-place upon language change.

---

## 4. UI vs. Protocol & Data Isolation Rules

The following MUST NEVER change when switching UI language:

- AAP v0.1 protocol wire schema, JSON-RPC 2.0 fields, and error codes (`DEVICE_PERMISSION_DENIED`, `OUTCOME_UNKNOWN`, `IDEMPOTENCY_CONFLICT`, etc.).
- Identifiers: `appId`, `deviceId`, `toolName`, `ToolRegistry` model aliases (`notes__list`, `todo__create`), permission keys (`notes.read`, `todo.write`), `idempotencyKey`, and `operationId`.
- Database values and enums: Todo `status` (`pending`, `completed`) and `priority` (`low`, `normal`, `high`), ISO-8601 timestamps stored in SQLite/Room (formatted strictly in the UI layer via `AppLocaleManager.formatIsoTimestamp`).
- User-authored note titles/bodies, todo titles/descriptions, and chat messages.
- **Model Reply Language (`AgentSystemPrompt` Rule 13)**: The model follows the language explicitly requested by the user, or otherwise the language of the user's current message — never forcing English replies merely because the UI or tool schemas are in English.

---

## 5. Standardized Terminology Table

| English | 简体中文 |
| --- | --- |
| Chat | 聊天 |
| Apps | 应用 |
| Devices | 设备 |
| Settings | 设置 |
| Follow System | 跟随系统 |
| Pair Device | 配对设备 |
| Unpair | 解除配对 |
| Tool Call | 工具调用 |
| Approve | 允许执行 |
| Deny | 拒绝 |
| Allow Once | 仅允许本次 |
| Read Only | 只读 |
| Write | 写入 |
| Destructive | 破坏性操作 |
| Metadata | 元数据 |
| Private Content | 私人内容 |
| Sensitive | 敏感数据 |
| Cloud Egress | 云端数据传输 |
| Cross-device Egress | 跨设备数据传输 |
| Outcome Unknown | 执行结果未知 |
| Safe Retry | 安全重试 |
| Mark Resolved | 标记为已处理 |
| Advanced Diagnostics | 高级诊断 |

---

## 6. Adding a Future Language

1. Add a new `res/values-<bcp47>/strings.xml` matching every `<string>` and `<plurals>` key in `res/values/strings.xml` for `:android:app-locale`, `:android:phone-agent`, `:android:apps:notes`, `:android:apps:todo`, and `:android:apps:calendar`.
2. Add `<locale android:name="<tag>" />` to each app's `res/xml/locales_config.xml`.
3. Add a corresponding enum entry to `AppLanguageOption` in `android/app-locale/src/main/kotlin/com/paos/locale/AppLocaleManager.kt`.
4. Run `./scripts/test.sh --jvm-only` — `LocalizationResourcesIntegrityTest` automatically validates key parity, plural parity, format placeholder consistency, and zero leaked hardcoded English UI strings.
