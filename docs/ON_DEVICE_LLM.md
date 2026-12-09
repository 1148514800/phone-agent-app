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

### Local Storage & Isolated Development Staging
- **Development host**: Download models strictly into `$PAOS_ENV_ROOT/models/` (default `.dev-env/models/`, ignored by `.gitignore`). Never commit `.litertlm`, `.task`, or `.gguf` files to Git.
- **On Android device**: Users import a model via **Settings -> On-Device Local Model -> Import Model** (Android Storage Access Framework `ActivityResultContracts.OpenDocument`). `LocalModelManager` copies the model off the main thread into app-private `context.filesDir/local_models/` with:
  - Zero broad external storage permissions (`READ_EXTERNAL_STORAGE` / `MANAGE_EXTERNAL_STORAGE` are NOT requested).
  - Pre-copy `StatFs` free-space verification (`fileSize + 128 MB` headroom).
  - Extension, minimum-size (`>= 1 MB`), binary magic header (`LITERTLM` / `PK`), and streaming SHA-256 verification.
  - Atomic staging (`*.importing` -> rename) and cleanup of replaced files.

---

## 3. Unified `ModelProvider` & Lifecycle Management

`LiteRtLocalModelProvider` implements the existing `com.paos.agent.core.ModelProvider` interface alongside `OpenAiCompatibleModelProvider`:

- **`ModelCapabilities`**:
  - `kind = ModelProviderKind.LOCAL`
  - `toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON`
  - `supportsStreaming = true`
  - `supportsWriteTools = false` (Phase 3.7 caps on-device tool calling to `READ_ONLY` tools for safety; writes require Cloud LLM + existing `ApprovalGate` flow)
  - `maxContextTokens` / `maxOutputTokens` bounded by user settings (`512–4096` context, `64–2048` output)
- **`LocalModelManager` State Machine**:
  - `NOT_INSTALLED` -> `IMPORTING` (with `%` progress) -> `INSTALLED` -> `LOADING` -> `READY` <-> `GENERATING`
  - Failure states: `INCOMPATIBLE` (bad format/header/ABI), `FAILED` (OOM / load failure / runtime error) — never crashes the app.
- **Concurrency & Resource Safety**:
  - Single-model, single-queue serialization via `engineMutex` (never loads duplicate models or fights for RAM).
  - `PhoneAgentApplication.onTrimMemory(level)` automatically unloads an idle `READY` model under critical Android memory pressure (`TRIM_MEMORY_RUNNING_CRITICAL` / `TRIM_MEMORY_COMPLETE`).
  - `cancelActiveRequest()` immediately invokes `Session.cancelProcess()` on the active native inference session.

---

## 4. Structured On-Device Tool Calling (`LocalStructuredToolCallParser`)

Because compact 0.5B–2B models on LiteRT-LM `0.8.0` do not emit native OpenAI `tool_calls` wire frames, `LiteRtLocalModelProvider` uses a strict, schema-typed JSON protocol (`LocalStructuredToolCallParser`):

1. On initial turns when authorized tools exist, `buildToolPromptAppendix(tools)` appends a compact list of ONLY the current run's authorized `READ_ONLY` tools with exact parameter types and enums from each tool's `inputSchema`.
2. During streaming, `LiteRtLocalModelProvider` buffers only the first few characters to detect `{` or ```` ``` ```` so raw tool JSON is never leaked into the chat bubble; plain-text answers stream immediately.
3. On completion, `LocalStructuredToolCallParser.parse(output, tools)` strictly validates:
   - Single JSON object `{"tool_call":{"name":"<exact_tool_name>","arguments":{...}}}`
   - Non-null JSON object `arguments` (never auto-fills `{}` for missing arguments)
   - `name` must match an authorized tool alias registered in `ToolRegistry`
   - Arbitrary natural language is NEVER executed as a tool command
4. Every validated `ToolCallSpec` then passes through the **exact same `AgentRuntime` -> `JsonSchemaValidator` -> `SecureToolExecutor` -> `PhoneGateway` -> Binder IPC** security pipeline as cloud models.
5. On the post-tool summarization turn, the bulky tool schema appendix is omitted and tool output is length-bounded so compact models stay safely inside their KV-cache budget and summarize real APP data concisely in the user's language.
