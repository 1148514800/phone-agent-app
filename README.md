# Personal Agent OS (PAOS) — `phone-agent-app`

**Phone Agent v0.9.0 · versionCode 40 · AAP v0.1**

Phone Agent coordinates seven independent Android apps. At startup it checks installed service identities. A greeting or a self-contained translation can run without binding a business app. Asking for the next alarm prepares Alarm. A request involving a meeting, an alarm and a to-do can prepare Calendar, Alarm and Todo together. Ambiguous requests, older components without an app ID constraint and explicit full refreshes may need broader discovery.

A saved record, an external action and a verified user goal have separate outcomes. If a write loses its receipt, check the original operation in the owning app before trying again. Local app access and cloud sharing remain independent.

[PAOS Expense 0.1.6](docs/EXPENSE.md) stores one offline ledger. Choose its currency before the first query. In Apps, grant `expense.read` for local access. Cloud sharing requires separate consent. Expense exposes only list, get and summary. Export is a private plaintext JSON file. Restore is limited to empty ledgers.

[0.9.0 trial candidate](docs/PAOS_0_9_0_REPORT.md) supports single-photo review in Camera capture details, Gallery photo details and the Phone Agent chat toolbar. The assistant previews one selected image locally and asks before sending it to a configured HTTPS vision model. All visible text may be disclosed. No image is sent to Expense. After review you can open an editable Expense form. Only tapping Save in Expense adds a record. Agent write access remains unavailable in the standard suite. A separate synthetic pilot requires explicit opt-in, ledger access and final approval per entry. The two Expense builds share a package ID. Never install the pilot over a personal ledger. Room schema 3 cannot be directly downgraded to an older schema.

[0.8.4 engineering candidate](docs/PAOS_0_8_4_REPORT.md) preserves the read-only AAP in the standard Expense APK. In the [isolated pilot](docs/PAOS_0_8_4_GATE.md), writing starts disabled and each entry requires explicit approval. Recovery checks the original record and commits task evidence before releasing the pending write. The pilot shares the standard package ID. Keep it off devices containing real financial records.

Version 0.8.1 checks source scope before approval and can finish verified local Notes and Todo creations when the model stops. See the [0.8.1 report](docs/PAOS_0_8_1_REPORT.md) for model limits, upgrade compatibility and open regressions. See also the [0.8.0 delivery and regression report](docs/PAOS_0_8_0_REPORT.md).

Version 0.7.2 improves task continuation, source checks and local feedback. See the [0.7.2 report](docs/PHONE_AGENT_0_7_2_REPORT.md) for measured results and limitations.

Version 0.7.0 elevates agent intelligence, model-assisted capability discovery, conditional & parallel-safe autonomous planning, structured 10-category error recovery, multi-turn `#ordinal` / `alarmId` object references, exhaustive post-read `Unavailable` Binder safety, pre-build signing verification, and an 86-task (64 Core + 22 Held-Out) intelligence evaluation harness (see the [0.7.0 delivery report](docs/PHONE_AGENT_0_7_0_REPORT.md), [intelligence architecture & recovery report](docs/PHONE_AGENT_0_7_0_ARCHITECTURE.md), [86-task evaluation & v0.6.2 comparison](docs/PHONE_AGENT_0_7_0_EVALUATION.md), and [regression & signing report](docs/PHONE_AGENT_0_7_0_REGRESSION.md)). Version 0.6.2 closed dispatch-boundary Binder revocation checks, undispatched cancellation/timeout receipt semantics, personal business query classification, and bounded single-shot Fast Path capability correction (see the [0.6.2 closure report](docs/PHONE_AGENT_0_6_2_REPORT.md), [Binder revocation report](docs/PHONE_AGENT_0_6_2_BINDER.md), [dynamic capability report](docs/PHONE_AGENT_0_6_2_DEMAND.md), and [regression report](docs/PHONE_AGENT_0_6_2_REGRESSION.md)). Version 0.6.1 isolated stalled Binder endpoints and budgeted discovery, verification and dispatch together ([0.6.1 report](docs/PHONE_AGENT_0_6_1_REPORT.md), [three-version comparison](docs/PHONE_AGENT_0_6_1_COMPARISON.md)).

See the [0.6.0 baseline](docs/PHONE_AGENT_0_6_0_REPORT.md), [discovery and Binder lifecycle](docs/PHONE_AGENT_BINDER.md), [receipts and recovery](docs/PHONE_AGENT_RECEIPTS.md) and [synthetic scale and request measurements](docs/PHONE_AGENT_SCALE.md).

PAOS explores an Agent-native personal OS architecture where AI Agents and devices interact across independent apps and devices via structured, permissioned, idempotent tool calls (**AAP v0.1**) rather than screenshots, accessibility scraping, or simulated GUI clicks.

Phase 3 extends PAOS across **Mac and Android** over **Mutual TLS (mTLS) HTTPS with pinned SHA-256 X.509 certificates** while keeping `Notes` and `Todo` strictly offline:
1. **Unified Security Execution Layer (`SecureToolExecutor`)** (`android/agent-core/`) — protects ALL production call paths (Phone Agent local LLM, Manual Debug Console, Paired Mac remote requests, Safe Retry) under one shared `writeMutex`, durable `PendingWriteJournal`, live tool consistency checks, approval timeouts, and server-namespaced idempotency keys.
2. **Cross-Device Identity, Pairing & mTLS Transport** (`network-core/`, `transport-https/`) — pure Kotlin/JVM modules shared by both Android and Mac implementing EC P-256 X.509 v3 certificate generation, out-of-band SHA-256 fingerprint pinning, strict TLSv1.2/TLSv1.3 mTLS server/client (`HttpsDeviceServer`, `HttpsDeviceClient`), and unified local+remote tool discovery (`CompositeDeviceToolExecutor`).
3. **Mac Desktop Gateway & Mac CLI** (`desktop-gateway/`, `desktop-cli/`, `scripts/desktop.sh`) — isolated under `$PAOS_ENV_ROOT/desktop` (`0600` keys), exposing 3 strictly `READ_ONLY` synthetic demo tools (`paos.desktop`: `desktop.status`, `desktop.demo.list`, `desktop.demo.get`) with path-traversal & symlink defenses, plus runnable Mac CLI commands.
4. **Phone Gateway Network Service & Devices UI** (`android/phone-gateway/`, `android/phone-agent/` `v0.4.0`) — hardware-backed `AndroidKeyStore` EC P-256 device identity, default-OFF foreground mTLS HTTPS server (`PhoneNetworkServer`), new **Devices** tab (`Chat` / `Apps` / `Devices` / `Settings`), 3-layer cross-device authorization, and shared on-phone write approval modals.
5. **Independent Offline Business APKs** — **PAOS Notes** (`com.paos.notes`, `v0.1.4`), **PAOS Todo** (`com.paos.todo`, `v0.1.3`), **PAOS Calendar** (`com.paos.calendar`, `v0.1.4`), and **PAOS Alarm** (`com.paos.alarm`, `v0.1.2`), each with private Room SQLite storage, BuildConfig-unified AAP `APP_VERSION`, persisted `instanceGeneration` + target-APP pre-execution validation (`-32010 APP_INSTANCE_CHANGED`), idempotent read/write/delete AAP tools, independent per-app localization (`:android:app-locale`), and **zero `INTERNET` permission** (and zero system calendar permissions for Calendar).
6. **Phone Agent Daily Interaction Upgrade (`v0.4.4`)** — OpenAI-compatible SSE streaming (`stream=true`, multi-chunk `tool_calls`, stop/cancel), real-time `AgentRunEvent` updates, pure static Compose Markdown, AndroidKeyStore AES-256-GCM encrypted local history (`paos_sessions.db`, provenance-tracked revocation redaction, read-only viewing), on-device-first voice input (lifecycle-cancelled, composer-only, never auto-sends), and generic `BUSINESS_REJECTED` (`-32009`) write-outcome semantics.
7. **Proactive Scheduled Tasks (`v0.4.5` -> `v0.4.6`)** — User-configured **Local Rule (Offline, paginated)** and **Read-Only AI** scheduled tasks via AndroidX `WorkManager`, deterministic IANA/DST `ScheduleCalculator`, encrypted `paos_proactive.db` (`v2`) with `@Upsert` history retention and conditional stale-worker guards, unified `RunCoordinator`, independent revision-bound task authorization, and privacy-safe notifications (`POST_NOTIFICATIONS`, title & generic status only).
8. **Long-Term Memory & Personal Knowledge System (`v0.4.6`)** — Decoupled pure-JVM `:android:memory-core` engine + dedicated AndroidKeyStore AES-256-GCM encrypted `paos_memory.db` (zero plaintext index, `MemorySecretGuard` rejecting API keys/passwords/OTPs/cards), explicit confirmation & conflict resolution (`r1 -> r2` revoking old grants), deterministic zh-CN/en local retrieval, strict independent foreground-cloud & background-task memory grants (default DENY), untrusted reference framing (`UNTRUSTED_USER_MEMORY_REFERENCE_ONLY`), Settings -> **Memory / 长期记忆** UI, and live revocation provenance redaction across `paos_sessions.db` (`v3`) and `paos_proactive.db` (`v2`).
9. **On-Device LLM & Hybrid Intelligence (`v0.4.7` -> `v0.4.7.2`)** — Real on-device inference powered by **Google LiteRT-LM (`0.8.0`)** running `Qwen2.5-1.5B-Instruct` (`q8_ekv4096`, Apache-2.0, crash-safe Android SAF import using immutable versioned filenames + atomic metadata pointer commits + authoritative SHA-256 startup recovery, zero weights bundled in APK), unified `ModelProvider` + `ModelRoutingPolicy` + linearized request-level `CloudRequestPermit` (`REGISTERED -> IN_FLIGHT -> COMPLETED/CANCELLED`), immutable `TaskAuthorizationContext` preventing retroactive cloud privilege expansion and post-revocation resurrection, opaque monotonic `credentialRevision` for API-key-only rotation invalidation, upgraded `HybridModelRouter` + `LocalContextBudgetManager`, 3-APP offline read-only Binder tool calling (`Notes` / `Todo` / `Calendar` fixed `6/6` + open-ended `2/3`), honest `chunks/s` vs. `actualTokens` metrics, and full `zh-CN`/`en` Settings & Chat UI.

---

<details>
<summary>Earlier release · Phone Agent v0.5.0</summary>

**Phase 3.10 — Phone Agent `v0.5.0` (`versionCode=22`): Agent Intelligence Evaluation & Enhancement.** Shifts focus from framework scaffolding to measurable agent intelligence while closing Phase 3.9.2 residuals without adding heavyweight multi-agent frameworks: (1) closes same-step & cross-step excess identical writes even under freshly generated `logicalOperationId`s with per-`(appId, actionKind)` quota scoping and mandatory non-auto-approvable `isAdditionalDuplicateWarning` confirmation (verified against real `PAOS Notes` Room DB), plus live send-time re-verification of one-time cloud egress in `StepArtifactManager`; (2) embeds optional compact `PlanIntentSummary` directly inside `PlanningEngine` JSON (zero extra intent LLM service, Fast Path unchanged), rejecting advice-only writes (`PLAN_UNSOLICITED_WRITE_FOR_ADVICE`), forbidden privilege keys inside `intent`, and pausing cleanly on ambiguous goals (`WAITING_USER / CLARIFICATION_REQUIRED`); (3) adds privacy-safe session-scoped `BusinessObjectReference` (`UNTRUSTED_RECENT_BUSINESS_OBJECTS_REFERENCE_ONLY`) for natural multi-turn follow-ups (`"把刚才创建的那个待办标记为已完成"` / `"move it to 3pm"`), schema `argHints` in `CapabilityCatalog`, low-cost in-step parameter self-correction, inline-text local tool filtering (`LocalStructuredToolCallParser`), and `AgentSystemPrompt` `v1.3.0`; (4) upgrades `GoalVerifier` to deterministic content-aware verification (`expectedTitle`, `expectedContentKeywords`, `expectedStatus`, `expectedDateOrTime`, `expectedDurationMinutes`, `expectedMaxCount`, `BUSINESS_CONTENT_MISMATCH`), reply-vs-status honesty across Fast & Slow paths, and execution efficiency telemetry (`planningDurationMs`, `promptTokensUsed`, `completionTokensUsed`, `userConfirmationsCount`); and (5) expands the real Cloud LLM benchmark (`RealCloudLlmBenchmarkTest`) to **20 real-world scenarios (`S01`–`S20`, Categories A–E)** with an 8-category failure taxonomy (`FailureCategory`), independent ground-truth `BenchmarkEvaluator`, and unified JSON/Markdown `BenchmarkSuiteReport` (strictly separating `REAL_CLOUD_LLM` from `DETERMINISTIC_MOCK_SUITE`; live cloud evaluation remains honestly `BLOCKED` with exit code `2` when `PAOS_BENCH_*` credentials are absent). See [`docs/AUTONOMOUS_AGENT.md`](docs/AUTONOMOUS_AGENT.md), [`docs/AGENT_SYSTEM_PROMPT.md`](docs/AGENT_SYSTEM_PROMPT.md), [`docs/USER_GUIDE.md`](docs/USER_GUIDE.md), and [`docs/PHASE3_10_REPORT.md`](docs/PHASE3_10_REPORT.md).

</details>

## Repository Structure

```text
phone-agent-app/
├── protocol/                        # AAP v0.1 spec (SPEC.md), JSON schemas, examples
├── tests/conformance/               # Cross-language JSON conformance test vectors
├── network-core/                    # Pure Kotlin/JVM device identity, EC P-256 X.509, pairing, 3-layer stores, DeviceProtocol
├── transport-https/                 # Pure Kotlin/JVM strict mTLS HTTPS server/client & CompositeDeviceToolExecutor
├── desktop-gateway/                 # Mac Desktop Gateway & restricted read-only paos.desktop demo provider
├── desktop-cli/                     # Runnable Mac CLI (gateway, devices, apps, tools, call)
├── android/
│   ├── protocol-core/               # Pure Kotlin/JVM protocol engine & In-Memory transport
│   ├── memory-core/                 # Pure Kotlin/JVM Long-Term Memory models, secret guard, extractor, retriever, policy & context builder
│   ├── agent-core/                  # Pure Kotlin/JVM SecureToolExecutor, AgentRuntime, ToolRegistry, Privacy/Approval, Autonomous Planning/Routing/Verification (`autonomous/`)
│   ├── model-openai-compatible/     # Pure Kotlin/JVM OpenAI-compatible HTTPS + SSE streaming adapter (Native Tool Calling)
│   ├── transport-binder/            # Minimal AIDL + BoundedIpcExecutor + BinderAapTransport
│   ├── agent-sdk/                   # AgentAppRegistry & AgentAapService base Service
│   ├── app-locale/                  # Lightweight shared per-app i18n helper & Compose language pickers
│   ├── phone-gateway/               # Discovery, AndroidKeyStore identity, PhoneNetworkServer (mTLS), GatewayAgentToolExecutor
│   ├── phone-agent/                 # Independent Phone Agent APK (com.paos.phoneagent, v0.9.0, 5 Tabs: Chat/Apps/Tasks/Memory/Settings + Autonomous Plan Card + Encrypted Operation Ledger & Checkpoints + Unified Permission Center + Execution Authority Modes + Simple Mode)
│   └── apps/
│       ├── expense/                 # PAOS Expense (com.paos.expense, v0.1.6, offline, read-only AAP)
│       ├── notes/                   # Independent Offline Notes APK (com.paos.notes, v0.1.4, zero INTERNET)
│       ├── todo/                    # Independent Offline Todo APK (com.paos.todo, v0.1.3, zero INTERNET)
│       ├── calendar/                # Independent Offline Calendar APK (com.paos.calendar, v0.1.4, zero INTERNET / system calendar perms)
│       ├── alarm/                   # PAOS Alarm v0.1.2 (com.paos.alarm, AAP paos.alarm, offline, Direct Boot)
│       ├── camera/                  # AI Camera APK (com.paos.camera, v0.8.2, receipt handoff, Camera2, foreground commands, versioned visual tasks)
│       ├── gallery/                 # AI Gallery APK (com.paos.gallery, v0.5.2, receipt handoff, AAP paos.gallery, read-only MediaStore/Picker browsing, on-device SigLIP2 INT8 semantic index, NL search, smart categories, image-to-image search, scalable clustering & 3-tier duplicate detection, hardened multi-photo understanding & cross-APP collaboration, revision-guarded custom virtual albums with PRIVATE_CONTENT privacy & mandatory explicit approval, 14 AAP tools)
│       ├── untrusted-caller/        # Differently signed test APK for negative security tests
│       └── test-fixtures/           # Same-signed fixture APK for Binder/lifecycle/identity tests
├── scripts/                         # Isolated macOS dev environment, desktop.sh, build/test/emulator/e2e scripts
└── docs/                            # Architecture, Device Protocol, Pairing, Desktop Gateway, Reports
```

---

## Quickstart (macOS Isolated Project Environment)

All project-specific dependencies (Temurin JDK 17, Android SDK 35, Command-line Tools, Emulator, ARM64 system image, Gradle cache, and local dev signing keystores) are installed strictly inside `PAOS_ENV_ROOT` (default: `.dev-env/`). No `sudo`, no Homebrew installs, and no changes to `~/.zshrc`.

### 1. Bootstrap Environment

```bash
# Review Android SDK terms (https://developer.android.com/studio/terms) and bootstrap:
./scripts/bootstrap.sh --accept-licenses

# Verify environment & isolation
./scripts/doctor.sh
```

> Override the isolated environment root with `PAOS_ENV_ROOT=/your/path ./scripts/bootstrap.sh --accept-licenses` or `--env-root /your/path`.

### 2. Build Official APKs

```bash
./scripts/build.sh
```

Built artifacts:
- **Phone Agent (`v0.9.0`, `versionCode=40`)**: `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk`
- **Expense (`v0.1.6`, `versionCode=7`, offline)**: `android/apps/expense/build/outputs/apk/debug/expense-debug.apk`
- **Notes (`v0.1.4`, `versionCode=5`, offline)**: `android/apps/notes/build/outputs/apk/debug/notes-debug.apk`
- **Todo (`v0.1.3`, `versionCode=4`, offline)**: `android/apps/todo/build/outputs/apk/debug/todo-debug.apk`
- **Calendar (`v0.1.4`, `versionCode=5`, offline)**: `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk`
- **Alarm (`v0.1.2`, `versionCode=3`, offline)**: `android/apps/alarm/build/outputs/apk/debug/alarm-debug.apk`
- **AI Camera (`v0.8.2`, `versionCode=11`, receipt handoff, AAP `paos.camera`)**: `android/apps/camera/build/outputs/apk/debug/camera-debug.apk`
- **AI Gallery (`v0.5.2`, `versionCode=7`, receipt handoff, AAP `paos.gallery`, read-only keyset-paged browsing, pinned-SHA-256 SigLIP 2 INT8 local semantic index, bilingual NL search, 11-category zero-shot smart albums, image-to-image search, scalable 3-tier duplicate/similar clustering & dynamic best-photo picks, fail-closed multi-photo understanding [up to 8 photos, Room v6 `questionHash`-bound cache isolation with legacy 0.4/0.5 cache invalidation, live pre/post-upload & pre-dispatch verification across normal/resume/retry paths, ambiguous item pause & conflict-choice value consistency] & explicitly user-confirmed cross-APP collaboration, revision-guarded persistent custom virtual albums [`PRIVATE_CONTENT`, mandatory explicit approval even in Full Autonomous, conflict-checked 1-tap undo], 14 AAP tools)**: `android/apps/gallery/build/outputs/apk/debug/gallery-debug.apk` (see [`docs/AI_GALLERY_0_5_1_REPORT.md`](docs/AI_GALLERY_0_5_1_REPORT.md))
- **Desktop Gateway & Mac CLI**: `desktop-cli/build/install/desktop-cli/bin/desktop-cli` (managed via `./scripts/desktop.sh`)
- **Untrusted Caller (Security Test)**: `android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk`

**PAOS Alarm v0.1.2 remains a release candidate.** The [cold-start and process-recovery failures](docs/ALARM_0_1_2_REPORT.md) remain open. Keep a system alarm as a backup for important wake-ups. Alarm runs without a model or an agent. Open it once, allow notifications and check the system access screen. An unregistered alarm remains visible with a warning. Phone Agent 0.6.0 verifies local write receipts and Android registration separately. For source-derived alarms, Phone Agent verifies the selected time and rechecks the authorized source after approval. Grant `alarm.read`, `alarm.write` and `alarm.delete` independently in Apps. Deletion requires approval. Open the assistant from Alarm or a saved Calendar event, review the draft, then send. A matching signer is required for in-place upgrades and trusted IPC. Check the installed certificate before upgrading and keep the old installation if it differs.

See [Alarm behavior and API](docs/ALARM_APP.md), [cross-app requests](docs/ALARM_CROSS_APP_COLLABORATION.md), [0.1.2 verification](docs/ALARM_0_1_2_REPORT.md), [source consistency](docs/ALARM_SOURCE_VALIDATION.md), [24 scenarios and 4 counterexamples](docs/ALARM_AGENT_BENCHMARK.md) and [device validation](docs/ALARM_DEVICE_VALIDATION.md).

AI Camera works standalone. For assistant handoff, update both APKs and allow `camera.read` and `camera.write` in the Apps center. Grant `camera.control` for local adjustments or `camera.analyze` for analysis requests. Try “帮我把 ISO 调到 200” or “准备拍夜景，尽量保护灯光细节”. Approve the request and use **Open APP** to open the selected task. Check the foreground verification result in Camera. Uploading one frame requires a tap on Analyze. The shutter stays manual. After saving, request the task result and approve a separate Notes write to record measured settings. Camera keeps its own model configuration.

For **visual understanding & multi-step autonomous execution (0.8 / 0.8.1)**, select the vision mode in Camera or grant the additional `camera.vision` permission and ask the assistant a single-step or multi-step visual goal (for example, “阅读会议记录，生成笔记，将行动事项添加到待办，并创建下次会议日程” or multi-page document summaries). The agent plans across authorized APPs, pauses the task in `WAITING_HANDOFF` (even in Full Autonomous mode) when a visual capture is needed, and saves an encrypted checkpoint without storing raw or derived sensitive vision text (across step summaries, clarification questions, artifacts, and replans). Open the task in Camera, frame the document and confirm single-frame upload, then return and tap **Read result and continue** in Chat or Task Center to resume the exact same task and operation ledger (repeated clicks never duplicate writes). Task-level structural uncertainty persists across steps, replans, and restarts without requiring model re-reads; missing required fields pause in `WAITING_CLARIFICATION` with precise per-field/per-version clarification binding (`ClarificationMatcher` distinguishes partial answers, task cancellation, new tasks, and unrelated chat, and validates final write arguments against user-confirmed values), while date-only Todos and plain Notes are not over-restricted. Re-analyzing in Camera (`sourceId`/`version` change) programmatically purges stale ephemeral vision context, supersedes old clarifications, and blocks duplicate creation or unauthorized overwrites of committed historical records. Sending extracted text to the assistant cloud model always requires fresh one-time consent, and all writes after vision data always require explicit user approval. See [`docs/AI_CAMERA_0_8_1_REPORT.md`](docs/AI_CAMERA_0_8_1_REPORT.md) and [`docs/AI_CAMERA_0_8_REPORT.md`](docs/AI_CAMERA_0_8_REPORT.md).

#### Upgrading from Phone Agent 0.7.2

The package remains `com.paos.phoneagent`. Use the existing PAOS signer to update code 33 to 34 in place. The six existing business apps retain their versions and AAP v0.1 contracts. Existing local alarm schedules are owned by Alarm. Updating Phone Agent requires no changes to them.

Check the installed signer first. If it differs, keep the installation and data intact until the original signing key or a valid signing lineage is available. In particular, the historical v0.5.2 certificate differs from the current development certificate. An older remote operation can also return `TOOL_DEFINITION_CHANGED` after the stricter definition check. Verify the original operation in its app before proceeding.

The install helper uses `adb install -r` for Phone Agent, Notes, Todo, Calendar and Alarm in that order. For all eight apps, also install Expense, Camera and Gallery from the same build. Select the intended device explicitly.

```bash
./scripts/emulator.sh start --headless
SERIAL="$(./scripts/emulator.sh serial)" || exit 1
./scripts/install.sh --serial "$SERIAL"
```

See [`docs/USER_GUIDE.md`](docs/USER_GUIDE.md) for the complete installation, setup, AI model, and troubleshooting guide, and [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](docs/DEVICE_ACCEPTANCE_GUIDE.md) for the 12-step physical Android phone self-acceptance checklist.

### 3. Run Automated Tests

```bash
# Host unit tests, including loopback HTTP, mTLS and failure cases
./scripts/test.sh --jvm-only

# Dedicated project AVD ONLY. Reinstalls test apps and clears test Notes data.
# Checks successful completions, exact counts and instrumentation status. Local-model stages
# require the pinned LiteRT-LM weights; screenshots and logs go under .dev-env/logs.
./scripts/e2e-verify.sh

# Separate upgrade check. This resets the test apps on the dedicated AVD before seeding data.
# v0492 upgrades v0.4.9.2 to the working tree. v0472, v049 and v0491 replay historical pairs.
./scripts/emulator.sh start --headless
./scripts/verify-upgrade-v0492.sh
./scripts/emulator.sh stop

# 20-scenario Real Cloud LLM Benchmark (exits 2 / BLOCKED if PAOS_BENCH_* env vars are unset)
./scripts/run-real-llm-benchmark.sh

# Mac Desktop Gateway & CLI shortcuts
./scripts/desktop.sh start --bind 127.0.0.1 --port 8443
./scripts/desktop.sh status
./scripts/desktop.sh cli identity show --endpoint https://127.0.0.1:8443
./scripts/desktop.sh stop
```

### 4. Manual Emulator / Device Installation & Walkthrough

Install **Phone Agent** first for AAP. It owns the signature permission `com.paos.permission.BIND_AGENT_APP`. Business APKs use the same PAOS keystore. For standalone wake-up alarms, only the Alarm APK is required.

```bash
# Start the isolated emulator without a window
./scripts/emulator.sh start --headless

# Load isolated adb into current shell session and install in canonical order
source scripts/env.sh
SERIAL="$(./scripts/emulator.sh serial)" || exit 1
adb -s "$SERIAL" install -r android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk
adb -s "$SERIAL" install -r android/apps/notes/build/outputs/apk/debug/notes-debug.apk
adb -s "$SERIAL" install -r android/apps/todo/build/outputs/apk/debug/todo-debug.apk
adb -s "$SERIAL" install -r android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk
adb -s "$SERIAL" install -r android/apps/alarm/build/outputs/apk/debug/alarm-debug.apk
adb -s "$SERIAL" install -r android/apps/camera/build/outputs/apk/debug/camera-debug.apk
adb -s "$SERIAL" install -r android/apps/gallery/build/outputs/apk/debug/gallery-debug.apk
```

#### Trying the assistant with Notes

1. Open **PAOS Phone Agent** -> switch to **Settings** -> configure your HTTPS OpenAI-compatible **Provider Name**, **API Base URL**, **Model ID**, and **API Key** -> tap **Save Configuration** -> tap **Test Connection** to verify Network/TLS, Auth, and Native Tool Calling.
2. In **Apps**, select **Notes** (`paos.notes`) and connect if prompted. The initial list can show installed apps before their tools load. Set **Local App Permissions** (`notes.read`, `notes.write`) and **Cloud Data Egress** separately.
3. Switch to **Chat** -> ask a general question (no tools called), ask to create a note (confirm via the **Write Approval** dialog -> verify in **PAOS Notes**), or ask to read/summarize notes (observe default-deny **Cloud Data Egress** protection).
4. Manual Phase 0 tool & schema inspection remains available under **Settings -> Open Advanced Debug Console** (isolated from Agent Runtime).
5. Stop the project emulator cleanly when finished: `./scripts/emulator.sh stop`.

---

## Documentation

- [AAP v0.1 Protocol Specification](protocol/SPEC.md)
- [System Architecture & Trust Boundaries](docs/ARCHITECTURE.md)
- [Agent Runtime Architecture (`agent-core`)](docs/AGENT_RUNTIME.md)
- [Model Provider & OpenAI-Compatible Adapter](docs/MODEL_PROVIDER.md)
- [Agent System Prompt (`v1.3.0`)](docs/AGENT_SYSTEM_PROMPT.md)
- [Agent-Native APP Development Guide](docs/APP_DEVELOPMENT_GUIDE.md)
- [PAOS Todo APP Specification](docs/TODO_APP.md)
- [PAOS Calendar APP Specification (`v0.1.1`)](docs/CALENDAR_APP.md)
- [PAOS AI Gallery 0.1 Delivery & Verification Report (`v0.1.0`)](docs/AI_GALLERY_0_1_REPORT.md)
- [PAOS AI Gallery 0.2 Semantic Index & NL Search Report (`v0.2.0`)](docs/AI_GALLERY_0_2_REPORT.md)
- [PAOS AI Gallery 0.3 Smart Categorization & Similar/Duplicate Detection Report (`v0.3.0`)](docs/AI_GALLERY_0_3_REPORT.md)
- [Streaming Model & Real-Time Agent Events (`v0.4.4`)](docs/STREAMING_MODEL.md)
- [Encrypted Local Session Management & Voice Input (`v0.4.4`)](docs/SESSION_MANAGEMENT.md)
- [Proactive Agent & Scheduled Tasks Architecture (`v0.4.5`)](docs/PROACTIVE_AGENT.md)
- [Android Task Scheduler & DST Semantics (`v0.4.5`)](docs/TASK_SCHEDULER.md)
- [Long-Term Memory Engine (`v0.4.6`)](docs/MEMORY_ENGINE.md)
- [Long-Term Memory Security & Authorization Policy (`v0.4.6`)](docs/MEMORY_POLICY.md)
- [Phase 1 Security & Privacy Model](docs/SECURITY_AND_PRIVACY.md)
- [Isolated macOS Environment Guide](docs/ENVIRONMENT.md)
- [Phased Development Roadmap](docs/ROADMAP.md)
- [Phase 0 Acceptance Report](docs/PHASE0_REPORT.md)
- [Phase 0.1 (`v0.1.1`) Closure & Acceptance Report](docs/PHASE0_1_REPORT.md)
- [Phase 1 (`v0.2.0`) Acceptance & Delivery Report](docs/PHASE1_REPORT.md)
- [Phase 1.1 (`v0.2.1`) Closure & Remediation Report](docs/PHASE1_1_REPORT.md)
- [Phase 2 (`v0.3.0`) Acceptance Report](docs/PHASE2_REPORT.md)
- [Cross-Device Network Protocol (`v0.1`)](docs/DEVICE_PROTOCOL.md)
- [Mac Desktop Gateway & CLI Guide](docs/DESKTOP_GATEWAY.md)
- [Secure Device Pairing & Trust Model](docs/DEVICE_PAIRING.md)
- [Phase 3 (`v0.4.0`) Acceptance & Verification Report](docs/PHASE3_REPORT.md)
- [Phase 3.1 (`v0.4.1`) Security Closure Acceptance Report](docs/PHASE3_1_REPORT.md)
- [Android Localization & Internationalization Guide](docs/LOCALIZATION.md)
- [Phase 3.2 (`v0.4.2`) Multi-Language Acceptance Report](docs/PHASE3_2_REPORT.md)
- [Phase 3.3 (`v0.4.3`) Calendar APP & Three-APP Collaboration Report](docs/PHASE3_3_REPORT.md)
- [Phase 3.4 (`v0.4.4`) Phone Agent UX Upgrade Acceptance Report](docs/PHASE3_4_REPORT.md)
- [Phase 3.5 (`v0.4.5`) Scheduled Tasks & Proactive Agent Acceptance Report](docs/PHASE3_5_REPORT.md)
- [Phase 3.6 (`v0.4.6`) Long-Term Memory & Personal Knowledge System Acceptance Report](docs/PHASE3_6_REPORT.md)
- [On-Device LLM Runtime (`v0.4.7.2`)](docs/ON_DEVICE_LLM.md)
- [Hybrid Model Router & Request-Level Routing Policy (`v0.4.7.2`)](docs/HYBRID_ROUTER.md)
- [Phase 3.7 (`v0.4.7`) On-Device LLM & Hybrid Intelligence Acceptance Report](docs/PHASE3_7_REPORT.md)
- [Phase 3.7.1 (`v0.4.7.1`) Hybrid Security & Stability Closure Report](docs/PHASE3_7_1_REPORT.md)
- [Phase 3.7.2 (`v0.4.7.2`) Request-Level Authorization & Transaction Safety Closure Report](docs/PHASE3_7_2_REPORT.md)
- [Phase 3.8 (`v0.4.8`) Mobile Productization & Legacy Security Closure Report](docs/PHASE3_8_REPORT.md)
- [Phase 3.8.1 (`v0.4.8.1`) Mobile MVP Final Delivery & Security Acceptance Report](docs/PHASE3_8_1_REPORT.md)
- [Phase 3.8.3 (`v0.4.8.3`) Permission Revocation Reliability & Legacy Authorization Migration Report](docs/PHASE3_8_3_REPORT.md)
- [Autonomous Planning & Intelligent Execution Agent Architecture (`v0.6.0`)](docs/AUTONOMOUS_AGENT.md)
- [Phase 3.9 (`v0.4.9`) Autonomous Agent Acceptance & Benchmark Report](docs/PHASE3_9_REPORT.md)
- [Phase 3.9.1 (`v0.4.9.1`) Autonomous Agent Reliability & Security Closure Report](docs/PHASE3_9_1_REPORT.md)
- [Phase 3.9.2 (`v0.4.9.2`) Final Autonomous Agent Reliability Closure Report](docs/PHASE3_9_2_REPORT.md)
- [Phase 3.10 (`v0.5.0`) Agent Intelligence Evaluation & Enhancement Report](docs/PHASE3_10_REPORT.md)
- [PAOS AI Camera 0.1 (`v0.1.0`) Delivery & Verification Report](docs/AI_CAMERA_0_1_REPORT.md)
- [PAOS AI Camera 0.2 (`v0.2.0`) Camera Parameter Control & Pro Mode Report](docs/AI_CAMERA_0_2_REPORT.md)
- [PAOS AI Camera 0.2.1 (`v0.2.1`) Parameter Control Closure & Xiaomi 15 Pro Acceptance Report](docs/AI_CAMERA_0_2_1_REPORT.md)
- [PAOS AI Camera 0.4 implementation and acceptance](docs/AI_CAMERA_0_4_REPORT.md) · [Synthetic cloud latency](docs/AI_CAMERA_0_4_LATENCY.md) · [AUTO vs AI photography, pending manual review](docs/AI_CAMERA_0_4_PHOTO_EVALUATION.md)
- [PAOS AI Camera 0.5 phone assistant handoff and validation](docs/AI_CAMERA_0_5_REPORT.md)
- [PAOS AI Camera 0.6 foreground controls and verification](docs/AI_CAMERA_0_6_REPORT.md)
- [PAOS AI Camera 0.7 visual tasks, consent and verification](docs/AI_CAMERA_0_7_REPORT.md)
- [PAOS AI Camera Device Capability Validation Guide (Xiaomi 15 Pro)](docs/AI_CAMERA_DEVICE_VALIDATION.md)
- [User Installation & Setup Guide (`v0.5.0`)](docs/USER_GUIDE.md)
- [Physical Android Phone Self-Acceptance Guide (`v0.4.8.1`)](docs/DEVICE_ACCEPTANCE_GUIDE.md)
