# PAOS On-Device LLM Runtime (`docs/ON_DEVICE_LLM.md`)

Phase 3.7 (`v0.4.7`) integrates real, offline on-device LLM inference directly into PAOS Phone Agent's existing `ModelProvider` / `AgentRuntime` / `SecureToolExecutor` pipeline — without creating a separate local chat app, bundling model weights inside the APK, or weakening any existing AAP security boundary.

---

## 1. Inference Backend Selection: Google LiteRT-LM vs. `llama.cpp`

| Evaluation Dimension | **Google LiteRT-LM (`0.8.0`) — Selected** | `llama.cpp` (Android JNI) |
|---|---|---|
| Build & Toolchain Isolation | Single Google Maven AAR (`com.google.ai.edge.litertlm:litertlm-android:0.8.0`), zero Android NDK / CMake installation required, prebuilt `arm64-v8a` & `x86_64` `.so` libraries cached inside `GRADLE_USER_HOME` (`.dev-env/gradle/`). | Requires installing Android NDK + CMake (~1+ GB), maintaining custom JNI/C++ bindings, and cross-compiling native kernels. |
| Kotlin / JDK Compatibility | `class_major=55` (Java 11) + Kotlin metadata `2.0/2.2`, compiles cleanly with project Temurin JDK 17, AGP `8.7.3`, Kotlin `2.1.21`, Room `2.7.1`. | Custom JNI wrapper works with any JDK/Kotlin. |
| Streaming & Cancellation | Native token-by-token streaming via `Session.generateContentStream(...)` (`ResponseCallback`) and immediate native cancellation via `Session.cancelProcess()`. | Supported via custom JNI callback loop. |
| Hardware Acceleration | Supports `Backend.CPU` (XNNPACK) and `Backend.GPU` (OpenCL/GLES, optional native libs declared `android:required="false"`). | CPU NEON + Vulkan/OpenCL (requires extra build config). |
| Extensibility | Wrapped behind `LocalInferenceEngine` (`android/phone-agent/.../localmodel/LocalInferenceEngineAdapter.kt`) so a future `llama.cpp` or MLC-LLM backend can plug in cleanly without changing `LocalModelManager`, `AgentRuntime`, or UI. | Same pluggable interface. |

### Engineering Note on `Session` vs. `Conversation` & Apple M4/M5 Emulator SME
1. **`Session.generateContentStream` vs. `Conversation` (`0.8.0`)**: In `litertlm-android:0.8.0`, the higher-level `Conversation` API serializes `content` as a JSON array (`[{"type":"text","text":"..."}]`), which mismatches Qwen2.5's embedded Jinja template (`message.content is string`). Using LiteRT-LM's `Session.generateContentStream(listOf(InputData.Text(...)), ResponseCallback)` passes clean text directly into the model's prompt template and delivers crisp bilingual Chinese/English generation and structured tool calls.
2. **Apple Silicon M4/M5 Android Emulator ARMv9 SME Trap**: On Apple M4/M5 Macs running the Android 15 ARM64 emulator, macOS Hypervisor.framework advertises `HWCAP2_SME` to the guest Linux kernel while trapping the ARMv9 `rdsvl` instruction (`SIGILL`) during XNNPACK CPU probing. `scripts/emulator.sh` passes `-qemu -append "arm64.nosme"` on `Darwin/arm64` hosts to cleanly disable guest SME advertisement without altering host OS settings or APK binaries. (Physical Android ARM64 phones are unaffected; upstream LiteRT-LM `0.20.0+` removed `rdsvl`, though `0.20.x` currently targets Java 25 bytecode `major=69`.)

---

## 2. First Supported On-Device Model

| Field | Value |
|---|---|
| **Model Name** | `Qwen2.5-1.5B-Instruct` |
| **Artifact File** | `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` |
| **Source Repository** | `https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct` (ungated) |
| **Direct Download URL** | `https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` |
| **Quantization & Context** | INT8 dynamic quantization (`q8`), `4096` KV-cache (`ekv4096`), multi-prefill |
| **File Size** | `1,597,922,856` bytes (`~1.49 GiB` / `1.52 GB`) |
| **License** | **Apache-2.0** (permissive open-source license; weights are NOT bundled in APK and NOT committed to Git) |
| **Recommended Hardware** | Android 10+ (minSdk 26), `arm64-v8a` SoC, **>= 6 GB RAM** recommended (`>= 4 GB` minimum for CPU inference), **>= 2.5 GB** free internal storage |
| **Supported Formats** | `.litertlm` (magic header `LITERTLM`), `.task` (MediaPipe task archive `PK\x03\x04`) |

### Local Storage, Immutable-File Transactional Import & Authoritative Crash Recovery (Phase 3.7.1 -> 3.7.2)
- **Development host**: Download models strictly into `$PAOS_ENV_ROOT/models/` (default `.dev-env/models/`, ignored by `.gitignore`). Never commit `.litertlm`, `.task`, or `.gguf` files to Git.
- **On Android device**: Users import a model via **Settings -> On-Device Local Model -> Import Model** (Android Storage Access Framework `ActivityResultContracts.OpenDocument`). `LocalModelManager` performs a **crash-safe immutable-file transaction** off the main thread into app-private `context.filesDir/local_models/`:
  - Zero broad external storage permissions (`READ_EXTERNAL_STORAGE` / `MANAGE_EXTERNAL_STORAGE` are NOT requested).
  - Pre-copy `StatFs` free-space check (`max(actual, expected) + 128 MB` headroom) so disk exhaustion never destroys an existing model.
  - Copies into a unique `staging_<nonce>.importing` temp file while keeping any existing model completely untouched on disk; supports coroutine cancellation cleanly.
  - Validates minimum size (`>= 1 MB`), exact expected size (when known), binary magic header (`LITERTLM` / `PK`), and full 64-character SHA-256 digest.
  - **Fingerprint vs. Integrity vs. Authenticity**: `LocalModelMetadata.verificationLevel` explicitly distinguishes `FINGERPRINT_AND_HEADER_ONLY` (local SHA-256 fingerprint + header/size checks only) from `EXPECTED_SHA256_MATCHED` (matched a caller-supplied trusted expected SHA-256 digest).
  - **Immutable Versioned Formal Path + Atomic Metadata Pointer (`v0.4.7.2`)**: Moves the verified staging file to a unique immutable filename (`<base>_<shaPrefix>_<nonce>.<ext>`) so same-name or same-size re-imports NEVER overwrite the active model file in place. After unloading the old engine, `LocalModelManager` synchronously commits the new metadata pointer (`SharedPreferences.commit()`), and **only after commit succeeds** deletes older unreferenced model files. On any error, cancellation, or commit failure, the uncommitted staging/immutable file is deleted and the prior model + metadata remain 100% intact.
  - **Authoritative Startup Recovery**: Committed metadata is the sole source of truth (never trusting file existence or minimum size alone). Startup deletes `*.importing` staging files and unreferenced orphan immutable files (rolling back uncommitted imports and finishing post-commit cleanup), recovers legacy `v0.4.7.1` `.backup` swaps by verifying exact size + header + full SHA-256 (resolving even same-size/different-SHA-256 crashes), and transitions to `LocalModelState.FAILED` with an explicit consistency error — refusing to load — whenever file consistency cannot be proven.

---

## 3. Unified `ModelProvider` & Lifecycle Management

`LiteRtLocalModelProvider` implements the existing `com.paos.agent.core.ModelProvider` interface alongside `OpenAiCompatibleModelProvider`:

- **`ModelCapabilities`**:
  - `kind = ModelProviderKind.LOCAL`
  - `toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON`
  - `supportsStreaming = true`
  - `supportsWriteTools = false` (Phase 3.7 caps on-device tool calling to `READ_ONLY` tools for safety; writes require Cloud LLM + existing `ApprovalGate` flow)
  - `maxContextTokens` / `maxOutputTokens` bounded by user settings (`512–4096` context, `64–2048` output)
- **`LocalModelManager` State Machine & Unified Loading (Phase 3.7.1)**:
  - `NOT_INSTALLED` -> `IMPORTING` (with `%` progress) -> `INSTALLED` -> `LOADING` -> `READY` <-> `GENERATING`
  - Failure states: `INCOMPATIBLE` (bad format/header/ABI), `FAILED` (OOM / load failure / runtime error) — never crashes the app and NEVER gets permanently stuck in `LOADING` or `GENERATING` (both manual `loadModel()` and auto-load inside `runInference()` share unified `ensureLoadedLocked()`, releasing partially initialized native resources on failure and allowing clean retries).
  - **Config-Drift Detection & Reload**: `LocalModelStatusSnapshot` tracks `loadedBackend` and `loadedMaxContextTokens` alongside saved `config`. Modifying backend or context length flags `requiresReload = true` in Settings (with an explicit **Reload Model** button) and automatically reloads before the next inference so displayed config always matches the active native engine.
- **Concurrency & Resource Safety**:
  - Single-model, single-queue serialization via `engineMutex` (never loads duplicate models or fights for RAM).
  - Generation-scoped cancellation (`cancelActiveGeneration(expectedGenerationId)`) guarantees a stale timeout/cancel from an earlier request never aborts a newer queued inference.
  - `PhoneAgentApplication.onTrimMemory(level)` automatically unloads an idle `READY` model under critical Android memory pressure (`TRIM_MEMORY_RUNNING_CRITICAL` / `TRIM_MEMORY_COMPLETE`).

---

## 4. Priority Context Budget Manager & Honest Performance Metrics (Phase 3.7.1)

- **`LocalContextBudgetManager`** (`android/agent-core/.../LocalContextBudgetManager.kt`) allocates the on-device KV-cache budget strictly in priority order: (1) essential system rules & safety boundaries, (2) current user instruction (never silently truncated; returns `ModelErrorType.CONTEXT_LIMIT_EXCEEDED` if it cannot fit alongside reserved output tokens), (3) atomic active tool-call + tool-result pairs preserving `[UNTRUSTED_APP_DATA]` tags, (4) authorized `[PERSONAL_MEMORY_REFERENCE]` block, (5) recent turns, (6) older turns (dropped first).
- **Honest Inference Metrics (`LocalGenerationResult` / `LocalModelPerformanceMetrics`)**:
  - Because `litertlm-android:0.8.0`'s `Session` API does not expose native tokenizer counts (`BenchmarkInfo` exists only on `Conversation`), PAOS explicitly distinguishes:
    - `streamedChunks` & `decodeChunksPerSec` (**exact** streaming callback count & `chunks/s`, displayed as `chunks/s` in UI),
    - `estimatedPromptTokens` & `estimatedOutputTokens` (conservative CJK+ASCII heuristic estimates via `ConservativeTokenEstimator`),
    - `actualPromptTokens`, `actualOutputTokens`, `actualDecodeTokensPerSec` (`null` on LiteRT-LM `0.8.0` `Session`; populated ONLY if a backend exposes exact native token counts).
  - Load latency, TTFT, total latency, and process PSS memory continue to be measured directly. Emulator benchmarks are explicitly noted as host-virtualized and NOT equivalent to physical mobile SoC performance.

---

## 5. Structured On-Device Tool Calling (`LocalStructuredToolCallParser`)

Because compact 0.5B–2B models on LiteRT-LM `0.8.0` do not emit native OpenAI `tool_calls` wire frames, `LiteRtLocalModelProvider` uses a strict, schema-typed JSON protocol (`LocalStructuredToolCallParser`):

1. `selectCandidateTools(userMessage, authorizedTools)` narrows the prompt appendix strictly within the already-authorized `READ_ONLY` tools (never expanding permissions) to keep prompts concise for 1.5B models.
2. `buildToolPromptAppendix(tools, currentDateTimeHint)` formats exact parameter types, enums, `YYYY-MM-DD` regex patterns, ISO-8601 offset formats, and schema-derived valid examples.
3. During streaming, `LiteRtLocalModelProvider` buffers only the initial prefix to detect `{` or ```` ``` ```` so raw tool JSON is never flashed into the chat bubble.
4. On completion, `LocalStructuredToolCallParser.parse(output, tools)` strictly validates a single `{"tool_call":{"name":"...","arguments":{...}}}` object (rejecting missing/non-object `arguments` and unregistered tool names; never executing arbitrary text).
5. Every validated `ToolCallSpec` passes through the **exact same `AgentRuntime` -> `JsonSchemaValidator` -> `SecureToolExecutor` -> `PhoneGateway` -> Binder IPC** security pipeline.
6. **Bounded Validation Correction (Max 1–2 Retries)**: When `JsonSchemaValidator` returns `INVALID_ARGUMENTS` (or malformed tool JSON occurs prior to visible output), `LocalContextBudgetManager` retains the tool schema appendix for up to 2 bounded correction turns (never bypassing `JsonSchemaValidator`, never inventing risky arguments, never looping infinitely). Once a tool succeeds or hits the retry cap, `isPostToolSummaryTurn` omits the tool schema appendix and summarizes real APP data concisely in the user's language.

---

## Phase 3.8 (`v0.4.8`) Residual Hardening

- **Legacy Backup Retention on Restoration Failure**: During startup crash recovery, if a verified legacy `.backup` file fails `renameTo` restoration, `LocalModelManager` keeps it in `preservedFiles` so orphan cleanup never deletes the sole recoverable model artifact.
- **In-Memory vs. Persisted Status Reconciliation**: On import or metadata commit failure, `_status` is reconciled directly against persisted `settingsStore.loadMetadata()` and verified disk state so UI status and storage never diverge.
