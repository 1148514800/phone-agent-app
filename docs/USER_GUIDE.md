# PAOS User Guide (v0.5.0)

This guide explains how to install, upgrade, configure, and use **PAOS (Personal Agent OS)** on Android, including its four standalone apps:

- **PAOS Phone Agent** (`com.paos.phoneagent`, `v0.5.0`, `versionCode=22`) — Unified autonomous assistant, APP capability gateway, task center, memory manager, execution authority controls, and permission hub.
- **PAOS Notes** (`com.paos.notes`, `v0.1.4`, `versionCode=5`) — Standalone offline notes app with read/write/delete AAP tools.
- **PAOS Todo** (`com.paos.todo`, `v0.1.3`, `versionCode=4`) — Standalone offline task list app with read/write/delete AAP tools.
- **PAOS Calendar** (`com.paos.calendar`, `v0.1.3`, `versionCode=4`) — Standalone offline calendar app with conflict-safe read/write/delete AAP tools.
- **PAOS AI Camera** (`com.paos.camera`, `v0.3.0`, `versionCode=4`, optional standalone companion) — Independent Camera2 AUTO/PRO camera with Shutter/ISO/Focus/WB controls, per-parameter locking, tap-to-focus, logical rear lens switching, closed-loop `CaptureResult` verification, **user-triggered HTTPS Cloud Multimodal AI Photography** (single full-frame preview analysis, optional shooting intent, structured strategy auto-apply, AndroidKeyStore AES-256-GCM URL-bound API key, scene-drift protection, Undo AI / Restore AUTO), JPEG gallery capture (`Pictures/PAOS AI Camera`), and Camera2 capability diagnostics / JSON export (see [`docs/AI_CAMERA_0_3_REPORT.md`](AI_CAMERA_0_3_REPORT.md) and [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md)).

For physical Android phone step-by-step self-acceptance, also see [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md).

---

## 1. Installing & Upgrading the 4 APKs

### Required Install Order
Install **PAOS Phone Agent first**, then **Notes**, **Todo**, and **Calendar**. Phone Agent defines the signature-level AAP permission used to verify trusted cross-app Binder calls.

```bash
# Build all 4 official APKs
./scripts/build.sh

# Install (or upgrade in-place) on a connected Android phone or emulator
./scripts/install.sh --launch

# Or target a specific device serial
./scripts/install.sh --serial <device-serial> --launch
```

### Upgrading to `v0.5.0` (including from `v0.4.9.2` / `v0.4.9.1` / `v0.4.9` / `v0.4.8.3` / `v0.4.8.2`)
- `./scripts/install.sh` always uses `adb install -r` (in-place upgrade) and **never uninstalls or clears data**.
- `paos_sessions.db` keeps full Room v5 compatibility (`v0.4.9.2 -> v0.5.0` requires zero schema migration; earlier versions automatically migrate via `MIGRATION_3_4` + `MIGRATION_4_5`) while preserving all existing conversations, messages, notes, todos, calendar events, memories, scheduled tasks, model configuration, and verified user permissions.
- Any legacy `v0.4.9` (schema v1) autonomous checkpoint created before `v0.4.9.1` lacks operation-ledger provenance and is conservatively blocked from automatic or unsafe resume (`LEGACY_CHECKPOINT_UNSUPPORTED`); simply start a fresh request if needed. Any corrupted or unreadable operation-ledger record fails closed (`OPERATION_LEDGER_UNAVAILABLE`) instead of silently allowing duplicate writes.
- Existing users are **not** forced back through the first-launch onboarding wizard.
- **Legacy Model Routing Mode Migration**: PAOS now uses two explicit model running modes (**Cloud** and **Local**). If your previous installation used `LOCAL_FIRST` or `AUTO`, it is safely migrated to strict **Local** mode (never silently expanding cloud access). Users migrating from `AUTO` see a one-time notice allowing them to actively switch to **Cloud** mode if desired.
- **Review old grants**: All three previous modes could leave grants of uncertain origin. Even the first ledger format sometimes marked these as user grants. PAOS now checks local APP permissions, APP cloud scopes and foreground memory grants on startup. An unverifiable grant is removed and blocked from automatic reuse. Dismissing the notice does not authorize anything.
- After verification completes, use **Apps → Details** to confirm selected local permissions and cloud scopes. In **Memory**, open an entry and confirm cloud use for its current revision and provider. Editing the entry invalidates the old authorization. Scheduled task access remains separate; review it in **Tasks**.
- Any legacy v1 remote device grants lacking full v2 identity binding are automatically invalidated (default-deny) and can be reviewed or cleaned up in **Settings -> Privacy, Permissions & Memory -> Unified Permission Center**.

---

## 2. First-Launch Setup (Onboarding)

When opening PAOS for the first time on a fresh install, a concise 5-step skippable setup guide helps you:
1. Choose your language (**Follow System**, **简体中文**, or **English**).
2. Review how PAOS isolates apps and enforces explicit permissions.
3. Discover installed PAOS APPs (`Notes`, `Todo`, `Calendar`, or any future signed AAP APP).
4. Optionally select an AI running mode (**Skip**, **Local**, or **Cloud**).
5. Enter **Chat Home** immediately — you are never forced to download a local model or enter a cloud API key.

Completing setup **never** auto-grants APP, cloud egress, memory, or remote device permissions. You can replay the setup guide anytime in **Settings -> General -> Replay First-Launch Setup Guide**.

---

## 3. Five Main Tabs

1. **Chat (`聊天`)**:
   - **New-Session Home**: Displays PAOS status, current model mode, connected APPs, live AAP-sourced summaries for Today's Todos, Today's Schedule, and Recent Notes (strictly respecting existing read permissions; zero direct DB reads and zero unapproved cloud calls), and quick prompt chips.
   - **Conversation**: Multi-turn context-retaining text chat, streaming responses, collapsible tool execution details, **Autonomous Task Plan Card** (for multi-step / multi-app goals showing real plan progress, dynamic replanning badges, goal verification status, and Stop control; collapses step details by default in Simple Mode while preserving safety/verification notices), **Safe Checkpoint Recovery** banner (explicit user-initiated Resume after interruptions; never auto-resumes or duplicates completed writes), explicit write/delete approval & cloud-egress dialogs (with **Always Allow** or **Allow Once** for non-sensitive data), and safe-only retry on failed read requests.
   - **Simple Mode (`简洁模式`)**: Available at the top of **Settings** to hide technical details, model banners, and empty dashboard cards while **always** keeping Execution Authority safety warnings visible.
2. **Apps (`应用`)**:
   - Dynamically lists all discovered signed AAP APPs (not hardcoded to 3), with status, version, read/write capability counts, authorization summary, **Open APP**, and **Details** (expandable raw JSON Schema, per-APP permissions, cloud egress, and recent call history).
3. **Tasks (`任务`)**:
   - Organized into **Scheduled** (WorkManager Rule & read-only AI tasks), **Running** (live foreground/background execution stage & legal cancel), and **History** (all execution outcomes preserved across edits).
4. **Memory (`记忆`)**:
   - Manage encrypted long-term personal preferences and facts, search/filter by category, enable/disable/edit/delete, and clearly inspect whether each memory is **Local Only** or **Cloud Authorized** (bound to memory revision and cloud provider).
5. **Settings (`设置`)**:
   - **Simple Mode (`简洁模式`)** and **Execution Authority Mode (`执行权限模式`)**: Choose between **Standard Safety Mode (Default)**, **Auto-Approve Writes**, and **Full Autonomous Mode**.
   - **AI Models**: Running mode (**Cloud** or **Local**), On-Device Local Model manager, Cloud OpenAI-Compatible config & connection test.
   - **Privacy, Permissions & Memory**: **Unified Permission Center** aggregating all 6 independent permission domains (displaying `User` / `Auto` / `Legacy` provenance tags) for inspection and immediate real revocation without merging them.
   - **Device Interconnect**: Local device identity, mTLS pairing, LAN server toggle (default OFF), and per-device v2 remote grants.
   - **Language & Appearance / About & Help**: Language, Appearance (**Follow System / Light / Dark**), App version, Setup Guide, User Guide, Privacy & Security overview, and Advanced Diagnostics.

---

## 3.1 Execution Authority Modes & Grant Lifecycle

PAOS provides three explicit foreground-chat authority levels under **Settings -> Execution Authority**:

1. **Standard Safety Mode (Default)**: Every `WRITE`, `DESTRUCTIVE` (delete), and first-time cloud upload requires explicit confirmation.
2. **Auto-Approve Writes**: Foreground `local:agent` `WRITE` operations execute directly without prompting; `DESTRUCTIVE` (delete) operations and ungranted cloud uploads still require explicit confirmation.
3. **Full Autonomous Mode (Max Authority)**:
   - Requires explicit confirmation in Settings before enabling.
   - Automatically grants traceable (`AUTONOMOUS_GRANTED`) local tool permissions **only** to whitelisted first-party PAOS APPs (`paos.notes`, `paos.todo`, `paos.calendar`); third-party and remote APPs are strictly excluded.
   - Uses **run-scoped** (`ALLOW_ONCE`) authorization for non-sensitive cloud egress and eligible memories — never creating permanent `CloudEgressStore` or `MemoryCloudGrant` entries.
    - **`SENSITIVE` APP data always requires explicit single-use confirmation** even in Full Autonomous Mode. Sensitive memories and entries rejected by the secret guard cannot be uploaded.
   - **Active User Revocation Always Wins**: Any permission, cloud egress grant, or memory cloud grant you actively revoke (including **Revoke All Cloud Egress**) is recorded as a revocation override and is never automatically re-granted or bypassed by Full Autonomous Mode until you explicitly re-grant it.
   - **Automatic Reclamation & Restart Safety**: Switching back to Standard / Auto-Write stops any active run and reclaims **only** `AUTONOMOUS_GRANTED` permissions while preserving every `USER_GRANTED` permission. Restarting the app always resets Full Autonomous Mode back to **Standard** and reclaims leftover autonomous grants until you explicitly re-confirm in-process.
   - **Always-Visible Safety Banner**: The Full Autonomous warning banner remains visible in Chat even when **Simple Mode** is enabled.
   - Remote device requests, Manual Debug Console calls, and Proactive Scheduled Tasks continue enforcing their own independent approval and authorization rules regardless of foreground authority mode.

---

## 4. Configuring AI Models

### Option A: On-Device Local Model (Offline, Zero Cloud Upload)
1. Download the recommended quantized model (not bundled in the APK):
   - Model: `Qwen2.5-1.5B-Instruct` INT8 (`Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm`, ~1.49 GiB, Apache-2.0)
2. Open **Settings -> AI Models -> On-Device Local Model -> Import Model** and select the `.litertlm` file.
3. Tap **Load** and **Test Model**.
4. Choose **Local (Strict Offline)** mode.
   - *Note*: The on-device model currently supports verified read-only tool calls (Notes, Todo, Calendar) and general conversation. Write/destructive actions are safely blocked in Strict Local mode with zero cloud fallback.

### Option B: Cloud Model (OpenAI-Compatible)
1. Open **Settings -> AI Models -> Cloud Model Configuration**.
2. Enter **Provider Name**, **HTTPS Base URL**, **API Key** (stored encrypted via Android Keystore), and **Model ID**.
3. Tap **Save Configuration**, then **Test Connection**.
4. When cloud models read private APP data or memories, PAOS enforces per-APP/per-provider cloud egress authorization and per-memory revision-bound authorization.

---

## 5. Querying Todos, Schedule, Notes & Write Confirmation

- **Grant Read Permissions**: In **Apps** (or **Unified Permission Center**), grant `notes.read`, `todo.read`, or `calendar.read` to enable live Home Dashboard summaries and agent queries.
- **Natural-Language Queries**: Ask `"我今天下午有什么安排吗？"`, `"我还有哪些未完成的待办事项？"`, or `"查看我最近的笔记"`.
- **Write Actions**: Creating/updating notes, todos, or calendar events requires the corresponding `.write` permission, a write-capable model, and explicit user confirmation in the approval modal.

---

## 6. Scheduled Tasks & Long-Term Memory

- **Scheduled Tasks**: Open **Tasks -> +** to create a deterministic **Local Rule** task (runs offline without any LLM) or a read-only **AI Analysis** task (requires explicit tool & cloud-scope authorization; editing a task preserves run history and requires re-authorization for substantive changes).
- **Long-Term Memory**: Open **Memory -> +** to add a preference manually, or tap **Save as Memory** on any chat reply. Memories remain **Local Only** by default unless you explicitly authorize cloud use for a specific provider and revision.

---

## 7. Managing Permissions & Remote Devices

- Open **Settings -> Privacy & Security -> Unified Permission Center** to inspect and immediately revoke:
  1. Model routing & cloud policy (including one-tap switch to Strict Local Mode)
  2. APP local tool permissions
  3. APP cloud data egress grants
  4. Memory cloud grants
  5. Enabled proactive tasks
  6. Paired remote device v2 grants (and clean up any invalidated legacy v1 grants)
- Open **Settings -> Device Management** to pair with macOS Desktop Gateway over mTLS. The Phone LAN Server is **OFF by default** and runs as a visible foreground service with a Stop button only while enabled.

---

## 8. Troubleshooting

- **Revoking / revocation failed / permission state uncertain**: Wait for the final result. A disabled switch alone does not prove the stored grant was removed. If verification fails, the app stops the affected run, disables Full Autonomous and blocks unverified access. Restore writable storage, restart PAOS, and check the permission center before resuming work. Do not clear business app data. If the warning persists, keep cloud use off. If no storage location could be updated, recheck and repeat the revocation after restart; the app cannot prove it survived a process death.
- **APP shows "Not Installed" or "Permission Required"**: Install all 4 APKs with `./scripts/install.sh` (Phone Agent first), then open **Apps -> Rescan** and enable the desired permissions.
- **Strict Local Mode blocks a write request**: Expected safety behavior — local 1.5B inference currently supports verified read-only tools only. Switch to a configured cloud/hybrid mode or perform the edit directly in the standalone APP (`Apps -> Open APP`).
- **Cloud connection test fails**: Check network connectivity, HTTPS Base URL, API key validity, and ensure Model Routing Mode is not set to Strict Local.
- **Remote call rejected with `APP_INSTANCE_CHANGED`**: The target APP's data was cleared/reinstalled; PAOS intentionally blocks automatic replay of old writes end-to-end inside both `SecureToolExecutor` and the target APP's `AapDispatcher` to prevent silent duplication. Re-issue a fresh request only after verifying current APP state.
- **Cloud credential persistence warning (`PERSISTENCE_UNCERTAIN`)**: If Android storage fails while saving or clearing your cloud API key, PAOS immediately pauses cloud requests and invalidates pre-existing cloud tasks so no unverified key is ever transmitted. Strict Local Mode and local rule tasks continue working normally; re-save or clear your API key in **Settings -> Cloud Model Configuration** to recover cleanly.
