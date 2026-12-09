# PAOS Encrypted Local Session Management & Voice Input (`v0.4.4`)

Phase 3.4 introduces encrypted local conversation persistence (`paos_sessions.db`), read-only historical session viewing, static Markdown rendering, and privacy-respecting lightweight voice input in **PAOS Phone Agent (`v0.4.4`)**.

---

## 1. Encrypted Local Session Storage (`paos_sessions.db`)

Conversation history is stored strictly locally on-device in a private Room SQLite database (`paos_sessions.db`, `android/phone-agent/src/main/kotlin/com/paos/phoneagent/session/storage/`). There is **no** cloud sync.

### 1.1 Room Schema

| Table | Purpose | Encrypted Columns (AES-256-GCM) | Unencrypted Metadata / Keys |
| --- | --- | --- | --- |
| `conversations` | Conversation index sorted by `updatedAtEpochMs DESC` | `encryptedTitle` | `conversationId` (PK), `createdAtEpochMs`, `updatedAtEpochMs`, `lastModelId`, `lastProviderName`, `messageCount` |
| `chat_messages` | Ordered display messages within a conversation | `encryptedContent` | `messageId` (PK), `conversationId` (FK CASCADE), `role` (`USER` / `ASSISTANT` / `SYSTEM`), `status` (`STREAMING` / `COMPLETED` / `CANCELLED` / `INTERRUPTED` / `FAILED`), `createdAtEpochMs`, `sequenceNumber` |
| `tool_execution_summaries` | Privacy-safe tool execution records linked to a conversation/message | *(None — contains metadata only, never private content or raw args)* | `summaryId` (PK), `conversationId` (FK CASCADE), `messageId`, `appId`, `appName`, `toolName`, `sideEffect`, `status`, `durationMs`, `outcomeUncertain`, `cloudEgressBlocked`, `businessRejected`, `timestampIso` |

### 1.2 Field-Level Encryption (`AndroidKeystoreChatCipher`)
- Uses a hardware-backed (when available) `AndroidKeyStore` symmetric key (`AES/GCM/NoPadding`, 256-bit key, alias `paos_chat_history_aes_gcm_v1`, random 12-byte IV, 128-bit authentication tag).
- Every ciphertext is formatted as `enc:v1:<base64url(iv || ciphertext || tag)>` and cryptographically bound with **Associated Authenticated Data (AAD)** derived from `conversationId`, `recordId`, and field purpose (`title` / `content`), preventing cross-row ciphertext swapping.
- **Verified on-device**: Direct SQLite inspection of `paos_sessions.db` in E2E tests confirms zero plaintext user prompts, zero plaintext assistant replies, zero plaintext titles, and zero API keys exist in the database file.

### 1.3 Display History vs. Active Model Context Isolation
- **Strict security separation**: Persisted `chat_messages` are **display history only** and are **never** automatically fed back into `AgentRuntime` model context or re-sent to a cloud LLM.
- Opening any historical conversation enters **read-only mode** (`banner_readonly_history`):
  - Displays all past messages, static Markdown formatting, and collapsible tool execution summaries.
  - Composer input and voice input are disabled in read-only history; tapping **Start New Chat / 开始新对话** opens a fresh active session with a clean `AgentRuntime` context.
  - Opening history never triggers any model API request or tool invocation.
- **Cold-restart recovery**: On application startup, any message left in `STREAMING` status (e.g., process killed mid-stream) is atomically transitioned to `INTERRUPTED` (`已中断`) so UI state stays honest and consistent.
- **Journal isolation**: Deleting a single conversation or calling **Clear All History / 清空全部历史** deletes only `paos_sessions.db` rows and **NEVER** clears `PendingWriteJournal`, `PermissionStore`, `CloudEgressStore`, `ModelConfigStore`, or paired device trust records.

---

## 2. Chat UI Upgrades & Safe Static Markdown

- **Top bar**: History drawer/dialog button (`btn_chat_history`), active conversation title, **New Chat** action, and active model indicator (`modelId` + connection state).
- **Smart auto-scroll**: Auto-scrolls to follow streaming text while pinned to the bottom, but immediately yields control when the user scrolls upward to read earlier messages; resets to follow when the user sends a new message.
- **Pure static Markdown (`SafeMarkdownText`)**:
  - Supports headings (`#`–`###`), bullet/numbered lists, fenced code blocks (`` ``` ``), basic pipe tables, and inline `**bold**` / `` `code` ``.
  - Implemented purely with Jetpack Compose `Text` / `AnnotatedString` / `Surface` primitives — **zero `WebView`, zero HTML parsing, zero script execution, zero remote image/resource fetching**, and safe handling of unclosed/incomplete code fences during live streaming.
  - Includes one-tap **Copy / 复制** action on assistant messages.
- **Collapsible execution steps (`CollapsibleToolStepsCard`)**:
  - Displays real-time processing status (`Processing • N tool(s) completed` — never fake percentages).
  - Expands/collapses to inspect each tool's source APP, tool name, unified status badge (including `BUSINESS_REJECTED` and `SUCCESS_EGRESS_DENIED`), and duration in milliseconds.

---

## 3. Lightweight Voice Input (`VoiceInputController`)

Phone Agent adds a lightweight microphone button in the Chat composer for hands-free prompt dictation:

- **Permission & lifecycle**: Requests `android.permission.RECORD_AUDIO` on demand only when the user taps the microphone button; gracefully explains denial or revocation without crashing or blocking text input.
- **On-device first, explicit consent for online recognition**:
  - Queries `SpeechRecognizer.isOnDeviceRecognitionAvailable(context)` on Android 12+ (`API 31+`) and prefers on-device speech recognition whenever available.
  - When only network-based `SpeechRecognizer` is available, Phone Agent displays an **explicit Online Speech Recognition Consent dialog** explaining that audio will be processed by the system speech service before starting recognition.
  - If no speech service is available on the device/emulator, shows a clear localized unavailable notice and keeps text input fully functional.
- **Composer-only population (NEVER auto-sends)**:
  - Interim and final transcripts populate the Chat text input box so the user can review and edit before manually tapping **Send**.
  - Voice input **never** automatically submits prompts or invokes write tools.
- **No audio retention / no background listening**:
  - Zero audio files are recorded or saved to disk.
  - Recognition immediately stops on user tap, cancel, screen exit, or `Activity` lifecycle stop — no wake word, no background microphone access, no TTS voice playback.
- **Bilingual recognition**: Automatically maps the active per-app locale (`zh-CN` vs. `en-US`) to the recognizer language tag.

---

## 4. Phase 3.5 & 3.6 Provenance, Revocation Redaction & Memory Boundaries

- **Formal Migrations (`v1 -> v2 -> v3`)**:
  - `MIGRATION_1_2` added cloud-egress provenance (`providerFingerprint`, `egressGrantKeysCsv`, `usedOneTimeEgress`, `provenanceVersion`, `redactedByRevocation`) and `deleted_conversations` tombstones.
  - `MIGRATION_2_3` added `memoryProvenanceCsv` to `chat_messages` so revoking, updating, disabling, or deleting a long-term memory cleanly redacts derived assistant outputs in `paos_sessions.db` without affecting unrelated chats or business APPs.
- **Zero Partial Streaming Residue**: When cloud-egress or memory authorization is revoked mid-stream, `AgentSessionController` clears `streamTextBuffer` and immediately calls `forceRedactMessage` (`""` + `REDACTED` + `redactedByRevocation = 1`) instead of persisting partial streamed text as `CANCELLED`.
- **Chat History != Long-Term Memory**: Persisted history in `paos_sessions.db` is NEVER automatically scanned or uploaded to extract memories. Users explicitly trigger **"Save as Memory" / "保存为记忆"** on a message or give an explicit `"Remember..." / "记住..."` instruction and confirm before saving into `paos_memory.db`.
