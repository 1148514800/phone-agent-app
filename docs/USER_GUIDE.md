# PAOS User Guide (v0.4.8.1)

This guide explains how to install, upgrade, configure, and use **PAOS (Personal Agent OS)** on Android, including its four standalone apps:

- **PAOS Phone Agent** (`com.paos.phoneagent`, `v0.4.8.1`) — Unified assistant, APP capability gateway, task center, memory manager, and permission hub.
- **PAOS Notes** (`com.paos.notes`, `v0.1.3`) — Standalone offline notes app with AAP tools.
- **PAOS Todo** (`com.paos.todo`, `v0.1.2`) — Standalone offline task list app with AAP tools.
- **PAOS Calendar** (`com.paos.calendar`, `v0.1.2`) — Standalone offline calendar app with conflict-safe AAP tools.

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

### Upgrading from Earlier Versions (e.g., `v0.4.7.2` -> `v0.4.8.1`)
- `./scripts/install.sh` always uses `adb install -r` (in-place upgrade) and **never uninstalls or clears data**.
- Your notes, todos, calendar events, encrypted chat history, encrypted memories, scheduled tasks, model configuration, and valid local permissions are preserved.
- Existing users are **not** forced back through the first-launch onboarding wizard.
- Any legacy v1 remote device grants lacking full v2 identity binding are automatically invalidated (default-deny) and can be reviewed or cleaned up in **Settings -> Privacy & Security -> Unified Permission Center**.

---

## 2. First-Launch Setup (Onboarding)

When opening PAOS for the first time on a fresh install, a concise 5-step skippable setup guide helps you:
1. Choose your language (**Follow System**, **简体中文**, or **English**).
2. Review how PAOS isolates apps and enforces explicit permissions.
3. Discover installed PAOS APPs (`Notes`, `Todo`, `Calendar`, or any future signed AAP APP).
4. Optionally select an AI running mode (**Skip**, **Local**, **Cloud**, **Local-First**, or **Auto**).
5. Enter **Chat Home** immediately — you are never forced to download a local model or enter a cloud API key.

Completing setup **never** auto-grants APP, cloud egress, memory, or remote device permissions. You can replay the setup guide anytime in **Settings -> General -> Replay First-Launch Setup Guide**.

---

## 3. Five Main Tabs

1. **Chat (`聊天`)**:
   - **New-Session Home**: Displays PAOS status, current model mode, connected APPs, live AAP-sourced summaries for Today's Todos, Today's Schedule, and Recent Notes (strictly respecting existing read permissions; zero direct DB reads and zero unapproved cloud calls), and quick prompt chips.
   - **Conversation**: Text or voice input, streaming responses, collapsible tool execution details, explicit write-approval & cloud-egress dialogs, and safe-only retry on failed read requests.
2. **Apps (`应用`)**:
   - Dynamically lists all discovered signed AAP APPs (not hardcoded to 3), with status, version, read/write capability counts, authorization summary, **Open APP**, and **Details** (expandable raw JSON Schema, per-APP permissions, cloud egress, and recent call history).
3. **Tasks (`任务`)**:
   - Organized into **Scheduled** (WorkManager Rule & read-only AI tasks), **Running** (live foreground/background execution stage & legal cancel), and **History** (all execution outcomes preserved across edits).
4. **Memory (`记忆`)**:
   - Manage encrypted long-term personal preferences and facts, search/filter by category, enable/disable/edit/delete, and clearly inspect whether each memory is **Local Only** or **Cloud Authorized** (bound to memory revision and cloud provider).
5. **Settings (`设置`)**:
   - **AI Models**: Running mode (`CLOUD`, `LOCAL`, `AUTO`, `LOCAL_FIRST`), On-Device Local Model manager, Cloud OpenAI-Compatible config & connection test.
   - **Privacy & Security**: **Unified Permission Center** aggregating all 6 independent permission domains for inspection and real revocation without merging them.
   - **Device Management**: Local device identity, mTLS pairing, LAN server toggle (default OFF), and per-device v2 remote grants.
   - **General**: Language, Appearance (**Follow System / Light / Dark**), App version, Setup Guide, User Guide, Privacy & Security overview, and Advanced Diagnostics.

---

## 4. Configuring AI Models

### Option A: On-Device Local Model (Offline, Zero Cloud Upload)
1. Download the recommended quantized model (not bundled in the APK):
   - Model: `Qwen2.5-1.5B-Instruct` INT8 (`Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm`, ~1.49 GiB, Apache-2.0)
2. Open **Settings -> AI Models -> On-Device Local Model -> Import Model** and select the `.litertlm` file.
3. Tap **Load** and **Test Model**.
4. Choose **Local (Strict Offline)**, **Local-First**, or **Auto** mode.
   - *Note*: The on-device model currently supports verified read-only tool calls (Notes, Todo, Calendar) and general conversation. Write/destructive actions are safely blocked in Strict Local mode.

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

- **APP shows "Not Installed" or "Permission Required"**: Install all 4 APKs with `./scripts/install.sh` (Phone Agent first), then open **Apps -> Rescan** and enable the desired permissions.
- **Strict Local Mode blocks a write request**: Expected safety behavior — local 1.5B inference currently supports verified read-only tools only. Switch to a configured cloud/hybrid mode or perform the edit directly in the standalone APP (`Apps -> Open APP`).
- **Cloud connection test fails**: Check network connectivity, HTTPS Base URL, API key validity, and ensure Model Routing Mode is not set to Strict Local.
- **Remote call rejected with `APP_INSTANCE_CHANGED`**: The target APP's data was cleared/reinstalled; PAOS intentionally blocks automatic replay of old writes end-to-end inside both `SecureToolExecutor` and the target APP's `AapDispatcher` to prevent silent duplication. Re-issue a fresh request only after verifying current APP state.
- **Cloud credential persistence warning (`PERSISTENCE_UNCERTAIN`)**: If Android storage fails while saving or clearing your cloud API key, PAOS immediately pauses cloud requests and invalidates pre-existing cloud tasks so no unverified key is ever transmitted. Strict Local Mode and local rule tasks continue working normally; re-save or clear your API key in **Settings -> Cloud Model Configuration** to recover cleanly.
