# PAOS Phase 3.7 (`v0.4.7`) — On-Device LLM & Hybrid Intelligence Acceptance Report

- **Date**: 2026-12-09
- **Base Commit**: `d22023f89d181e54907208d70e2a9efa79d58954` (Phase 3.6 `v0.4.6`)
- **Target Version**: Phone Agent `v0.4.7` (`versionCode = 12`); Notes (`v0.1.2`), Todo (`v0.1.1`), Calendar (`v0.1.1`) unchanged
- **Overall Acceptance Verdict**: **`CONDITIONAL PASS`** — All automated JVM tests (**144/144 PASS**), all Android Emulator E2E tests including **real on-device `Qwen2.5-1.5B-Instruct` inference, offline mode, streaming, cancellation, real Binder tool calling, hybrid routing, and Logcat privacy audit** (**66 distinct / 68 executed PASS** -> **210 distinct / 212 executed total PASS**) succeeded. Physical Android phone verification (real mobile SoC/GPU/thermal/battery behavior, Criterion O Wi-Fi LAN) and live Cloud API key verification remain **`BLOCKED`** pending physical device hardware and live API credentials, and the 3 Phase 3.1 remote-execution P1 security gates remain explicitly open prior to Phase 4.

---

## 1. On-Device Inference Technical Selection & Rationale

- **Selected Backend**: **Google LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android:0.8.0`)**
- **Decision Basis** (see [`docs/ON_DEVICE_LLM.md`](ON_DEVICE_LLM.md)):
  - Ships prebuilt `arm64-v8a` and `x86_64` JNI libraries directly from Google Maven — zero Android NDK / CMake installation or host pollution required, cached strictly inside `$GRADLE_USER_HOME` (`.dev-env/gradle/`).
  - Bytecode `class_major=55` (Java 11) and Kotlin metadata `2.0/2.2` integrate cleanly with project Temurin JDK 17, AGP `8.7.3`, Kotlin `2.1.21`, and Room `2.7.1`.
  - Wrapped behind a pluggable `LocalInferenceEngine` interface (`LiteRtLmInferenceEngine`), preserving clean future extensibility for `llama.cpp` or MLC-LLM without refactoring `LocalModelManager` or `AgentRuntime`.
  - Uses LiteRT-LM's low-level `Session.generateContentStream(listOf(InputData.Text(...)), ResponseCallback)` and `Session.cancelProcess()` to avoid `0.8.0`'s `Conversation` JSON-array Jinja mismatch with Qwen2.5 templates while providing real token-by-token streaming and immediate native cancellation.

---

## 2. First On-Device Model Details

| Field | Value |
|---|---|
| **Model** | `Qwen2.5-1.5B-Instruct` |
| **Artifact** | `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` |
| **Source** | `https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct` (ungated) |
| **Quantization / KV-Cache** | INT8 dynamic quantization (`q8`), `4096` KV-cache (`ekv4096`) |
| **File Size** | `1,597,922,856` bytes (`1.49 GiB`) |
| **License** | Apache-2.0 |
| **APK Packaging** | **NOT bundled in APK** (`phone-agent-debug.apk` is `58 MB`, runtime library only); imported via Android SAF into app-private `filesDir/local_models/` |
| **Git Hygiene** | Staged strictly inside `.dev-env/models/` (gitignored; zero model weights committed to Git) |

---

## 3. Architecture & Changes Summary

1. **Unified `ModelProvider` (`android/agent-core`)**:
   - Extended `ModelProvider` minimally with `ModelProviderKind` (`CLOUD` / `LOCAL`), `ToolCallingSupport` (`NATIVE` / `STRUCTURED_JSON` / `NONE`), `ModelCapabilities`, `ModelAvailabilityState`, `cancelActiveRequest()`, and `releaseResources()`.
   - Added `LocalStructuredToolCallParser` for schema-typed structured JSON tool calling (`{"tool_call":{"name":"...","arguments":{...}}}`) strictly validated through `ToolRegistry` + `JsonSchemaValidator` + `SecureToolExecutor` (never executes arbitrary natural-language text).
   - Updated `AgentRuntime` so `ModelProviderKind.LOCAL` skips external *cloud* egress prompts while strictly enforcing local APP permissions, schema checks, read-only caps (`!supportsWriteTools`), and `UNTRUSTED_APP_DATA` wrapping, and surfaces `hadSideEffects` + `producedVisibleOutput` for safe fallback decisions.
2. **Pure-JVM `HybridModelRouter` (`android/agent-core`)**:
   - Implemented 4 modes: **`CLOUD`** (default for existing users), **`LOCAL`** (strictly offline, NEVER falls back to Cloud), **`AUTO`**, and **`LOCAL_FIRST`** (optional user-authorized Cloud fallback).
   - Implemented `evaluateFallbackAfterLocalFailure(...)` blocking automatic Cloud fallback after any side effect, uncertain write, visible output, strict `LOCAL` mode, or unauthorized `LOCAL_FIRST` mode.
3. **On-Device Runtime & Lifecycle Manager (`android/phone-agent/.../localmodel/`)**:
   - `LocalModelModels.kt`, `LocalModelSettingsStore.kt`, `NetworkConnectivityChecker.kt`, `LocalInferenceEngineAdapter.kt`, `LocalModelManager.kt`, `LiteRtLocalModelProvider.kt`.
   - Enforces disk-space (`StatFs`), extension (`.litertlm`/`.task`), minimum-size, magic header (`LITERTLM`/`PK`), SHA-256 verification, single-queue serialization (`engineMutex`), `onTrimMemory(level)` unloading, and OOM/corrupt-file resilience.
4. **Controller, Proactive & UI Integration (`android/phone-agent`)**:
   - Integrated `HybridModelRouter`, local-only memory retrieval, and safe pre-side-effect fallback into `AgentSessionController`.
   - Updated `ProactiveTaskEngine` so strict `ModelRoutingMode.LOCAL` never silently invokes Cloud for background AI tasks (`TaskRunStatus.SKIPPED` / `STRICT_LOCAL_BACKGROUND_DEFERRED`), while deterministic `RULE` tasks remain 100% offline.
   - Added bilingual (`zh-CN` / `en`) **Model Running Mode** selector, **On-Device Local Model** management card (`Import / Load / Unload / Test / Delete` + Advanced Local Settings), Chat offline/hybrid banners, and per-message source badges (`本地规则 / Local Rule`, `本地 AI / Local AI`, `云端 AI / Cloud AI`).

---

## 4. Real On-Device Benchmark Results (Android 15 ARM64 Emulator)

> Measured during the real `./scripts/e2e-verify.sh` execution on `2026-12-09` (`PAOS_PHASE37_BENCHMARK` logcat output; **zero mocks**).

| Metric | Measured Value |
|---|---|
| **Host Machine** | macOS ARM64 (`Apple M5`, `16 GB` host RAM) |
| **Test Device** | PAOS Dedicated Android 15 (`API 35`, `arm64-v8a`) Emulator (`4096 MB` RAM, `4` vCPU, `arm64.nosme`) |
| **Model & Backend** | `Qwen2.5-1.5B-Instruct` (`1.49 GiB`, `q8_ekv4096`, `LiteRT-LM 0.8.0` CPU XNNPACK) |
| **Import Time (`1.49 GiB` + SHA-256)** | `2,811 ms` |
| **Model Cold Load Time** | `3,554 ms` |
| **Time to First Token (TTFT)** | `2,072 ms` |
| **Decode Speed** | `29.70 tokens/sec` (`18` streamed chunks in `606 ms` decode window; `2,678 ms` total latency) |
| **Process PSS Memory — Baseline** | `179 MB` |
| **Process PSS Memory — After Load** | `2,037 MB` |
| **Process PSS Memory — Peak Inference** | `3,015 MB` |
| **Process PSS Memory — After Unload** | `231 MB` (confirmed native buffer release: `-2,784 MB`) |
| **Multi-Turn & Stop Generation** | `cancelProcess()` halted streaming cleanly; subsequent turns succeeded without crash or leak |
| **Real Chinese Sample Output** | `我是你的个人智能助手，可以帮你解答问题、提醒事项、控制设备等。` |

---

## 5. Acceptance Verification Matrix (`PASS / FAIL / BLOCKED`)

| Category | Verification Item | Status | Evidence |
|---|---|---|---|
| **A. Real On-Device Inference** | Corrupt/HTML `.litertlm` safely rejected (`INCOMPATIBLE`, zero crash) | **PASS** | `Phase37OnDeviceLlmAndHybridE2eTest#test1` |
| **A. Real On-Device Inference** | Real `Qwen2.5-1.5B-Instruct` import, load, Chinese streaming, Stop Generation, multi-turn, unload & PSS release | **PASS** | `Phase37OnDeviceLlmAndHybridE2eTest#test1` + `PAOS_PHASE37_BENCHMARK` |
| **B. Completely Offline Local Mode** | Zero Cloud HTTP calls (`cloudHits == 0`) across chat, summarize, translate, deterministic memory list, offline rule proactive task, and deferred background AI task | **PASS** | `Phase37OnDeviceLlmAndHybridE2eTest#test2` (loopback HTTP trap server) |
| **C. Hybrid Routing & Fallback** | All 4 modes (`CLOUD`, `LOCAL`, `AUTO`, `LOCAL_FIRST`), unauthorized vs. authorized fallback, strict `LOCAL` never falls back, side-effect / uncertain-write / visible-output blocks fallback | **PASS** | `Phase37HybridRouterAndLocalRuntimeTest` (4 JVM tests) + `Phase37OnDeviceLlmAndHybridE2eTest#test4` |
| **D. Real On-Device Tool Calling** | Real `Qwen2.5-1.5B-Instruct` emits structured JSON tool calls executed via `AgentRuntime` -> `SecureToolExecutor` -> `PhoneGateway` -> real Binder IPC | **PASS** | `Phase37OnDeviceLlmAndHybridE2eTest#test3` (`notes.list:SUCCESS` & `calendar.list:SUCCESS` offline with grounded Chinese summaries; `todo.list` invalid model arg rejected cleanly by `JsonSchemaValidator` as `INVALID_ARGUMENTS`!) |
| **D. On-Device Security Guards** | Revoked `notes.read` blocked for on-device LLM; write attempts blocked by `supportsWriteTools = false` with zero DB write | **PASS** | `Phase37OnDeviceLlmAndHybridE2eTest#test3` + `Phase37HybridRouterAndLocalRuntimeTest` |
| **E. UI & Bilingual Localization** | Settings (`card_routing_mode`, `card_local_model`) & Chat (`banner_chat_local_mode`, `badge_model_source`) verified in `zh-CN` & `en` + zero missing keys / hardcoded strings | **PASS** | `LocalizationResourcesIntegrityTest` + `Phase37OnDeviceLlmAndHybridE2eTest#test4` + screenshots below |
| **F. Full Regression & Privacy** | All Phase 0–3.6 automated tests + static `aapt2` audits + Logcat zero-leak scan | **PASS** | `210` distinct / `212` executed tests PASS; Logcat scan PASS |
| **G. Physical Android Phone** | Real physical mobile ARM64 phone testing (thermal/GPU/battery, Wi-Fi LAN Criterion O, OEM Doze) | **BLOCKED** | No physical Android phone attached in environment |
| **H. Real Cloud Model Live Check** | Live external Cloud LLM + Hybrid `AUTO` switching against real third-party API | **BLOCKED** | No user-supplied live Cloud API key in automated CI/harness environment (verified via real loopback HTTP) |
| **I. Android <= 12 Locale Persistence** | Runtime verification on API 26–32 AVD/device | **BLOCKED** | Only Android 15 (API 35) AVD present (carried forward from Phase 3.2) |

---

## 6. Executed Commands & Exact Automated Test Breakdown

### Commands Executed
```bash
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### Exact Test Counts (`210` Distinct / `212` Total Executions — 100% PASS)
- **JVM Unit Tests (`144` PASS, `0` failures)**:
  - `android/agent-core`: `38` (`+4` Phase 3.7: `Phase37HybridRouterAndLocalRuntimeTest`)
  - `android/phone-agent`: `23` (`+3` Phase 3.7: `Phase37LocalModelAndRoutingUnitTest`)
  - `android/model-openai-compatible`: `18`
  - `transport-https`: `16`
  - `android/apps/calendar`: `9`
  - `android/memory-core`: `7`
  - `android/protocol-core`: `7`
  - `network-core`: `7`
  - `android/phone-gateway`: `6`
  - `android/transport-binder`: `5`
  - `android/apps/todo`: `2`
  - `desktop-cli`: `2`
  - `android/agent-sdk`: `1`
  - `android/app-locale`: `1`
  - `android/apps/notes`: `1`
  - `desktop-gateway`: `1`
- **Android Emulator Instrumentation E2E Tests (`66` distinct / `68` executed — `100%` PASS)**:
  - All Phase 0–3.6 E2E suites (`62` distinct / `64` executed) + **`Phase37OnDeviceLlmAndHybridE2eTest` (`4` PASS)**!

---

## 7. Built Artifacts (Verified)

| Artifact | Path | Size |
|---|---|---|
| **PAOS Phone Agent (`v0.4.7`)** | `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` | `58 MB` (zero model weights bundled) |
| **PAOS Notes (`v0.1.2`, offline)** | `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` | `17 MB` |
| **PAOS Todo (`v0.1.1`, offline)** | `android/apps/todo/build/outputs/apk/debug/todo-debug.apk` | `17 MB` |
| **PAOS Calendar (`v0.1.1`, offline)** | `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk` | `17 MB` |
| **Desktop CLI / Gateway** | `desktop-cli/build/install/desktop-cli/bin/desktop-cli` | Installed distribution |

---

## 8. Bilingual UI Screenshots (Captured on Android 15 Emulator)

- Simplified Chinese Settings (Model Running Mode + On-Device Local Model `Qwen2.5-1.5B-Instruct`): [`docs/screenshots/phase3_7/settings-local-zh.png`](screenshots/phase3_7/settings-local-zh.png)
- English Settings (Model Running Mode + On-Device Local Model `Qwen2.5-1.5B-Instruct`): [`docs/screenshots/phase3_7/settings-local-en.png`](screenshots/phase3_7/settings-local-en.png)

---

## 9. Known Limitations & Carry-Forward Gates

1. **Compact 1.5B Tool-Argument Accuracy**: As transparently observed in `test3`, `Qwen2.5-1.5B-Instruct` reliably invoked `notes.list` and `calendar.list` with valid schema-compliant arguments, while occasionally supplying a date string to an optional `todo.list` parameter that `JsonSchemaValidator` properly rejected (`INVALID_ARGUMENTS`). This confirms strict schema validation protects business apps against small-model formatting drift; richer multi-step tool calling and writes appropriately route to Cloud in `AUTO` mode.
2. **Emulator-Only ARMv9 SME Flag (`arm64.nosme`)**: On Apple Silicon M4/M5 Macs, Android 15 emulator HVF exposes `HWCAP2_SME` while trapping `rdsvl`, requiring `-qemu -append "arm64.nosme"` in `scripts/emulator.sh`. Physical Android phones are unaffected.
3. **Physical Phone & Live Cloud Verification (`BLOCKED`)**: Real mobile GPU/NPU acceleration, thermal/battery profiling, Criterion O physical Wi-Fi LAN, and live Cloud API calls remain `BLOCKED` until physical hardware and live credentials are tested.
4. **Carried-Forward Phase 3.1 Remote Security P1 Gates (Still OPEN for Phase 4)**:
   1. Legacy grants may bypass full identity binding (旧版授权可能绕过完整身份绑定).
   2. Unsafe replay after clearing target APP data within the same Gateway session (Gateway 同一会话中清除目标 APP 数据后的不安全重放).
   3. Certain remote failure responses may be erroneously mapped to success (部分远程失败响应可能被错误映射为成功).
