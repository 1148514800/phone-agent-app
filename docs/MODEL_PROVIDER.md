# PAOS Model Provider Abstraction & OpenAI-Compatible Adapter

PAOS keeps LLM provider integrations completely decoupled from `AgentRuntime`, `PhoneGateway`, and Agent-native APPs (`Notes`).

---

## 1. Pluggable `ModelProvider` Contract (`android/agent-core`)

Defined in `android/agent-core/src/main/kotlin/com/paos/agent/core/ModelProvider.kt`:

```kotlin
interface ModelProvider {
    val providerName: String
    val modelId: String
    val providerFingerprint: String
    val endpointHost: String

    suspend fun complete(request: ModelRequest): ModelResult
    suspend fun testConnection(): ConnectionTestReport
}
```

### Key Properties
- **`providerFingerprint`**: Stable 24-hex-character SHA-256 prefix of `"${normalizedBaseUrl.lowercase()}|$modelId"`. Used by `CloudEgressStore` so cloud data egress permissions granted to Provider A / Model A never silently transfer to Provider B / Model B.
- **`ModelRequest` / `ModelResult`**: Vendor-neutral message list (`SYSTEM`, `USER`, `ASSISTANT`, `TOOL`), structured `ModelToolDefinition` list (JSON Schema parameters), output token cap, per-turn timeout, structured `ToolCallSpec(id, name, argumentsJson)`, optional `TokenUsage`, and typed `ModelError(type, message, httpStatus, retryable)`.
- **`ModelErrorType`**: `NETWORK_ERROR`, `TIMEOUT`, `AUTH_ERROR`, `RATE_LIMITED`, `INVALID_RESPONSE`, `TOOL_CALLING_UNSUPPORTED`, `PROVIDER_ERROR`, `CANCELLED`.

### Future Extension Seam
Because `AgentRuntime` depends solely on `ModelProvider`:
- **Streaming responses** can be added as an optional extension or callback method without altering `AgentToolExecutor`, `ApprovalGate`, or AAP APPs.
- **Local on-device LLM inference** (Phase 2+) can implement `ModelProvider` directly with a local `providerFingerprint` and bypass cloud network egress without touching any Agent-native APP.

---

## 2. OpenAI-Compatible Adapter (`android/model-openai-compatible`)

Implemented in `OpenAiCompatibleModelProvider` (`android/model-openai-compatible/src/main/kotlin/com/paos/model/openai/OpenAiCompatibleModelProvider.kt`) using standard JDK/Android `HttpURLConnection` / `HttpsURLConnection` (zero third-party HTTP library bloat).

### Endpoint Normalization & Protocol
- `baseUrl` is trimmed of trailing slashes. If it already ends with `/chat/completions`, it is used as-is; otherwise `/chat/completions` is appended (e.g., `https://api.openai.com/v1` -> `https://api.openai.com/v1/chat/completions`).
- Sends `POST` with `Content-Type: application/json; charset=utf-8`, `Accept: application/json`, and `Authorization: Bearer <apiKey>`.
- Serializes `tools` with `type: "function"` and `tool_choice: "auto"` whenever tools are supplied.
- Enforces a `512,000`-character HTTP response cap to prevent memory exhaustion on hostile/broken endpoints.
- Cooperative cancellation: coroutine cancellation triggers `conn.disconnect()` immediately via `suspendCancellableCoroutine`.

### Strict Native Tool Calling Policy
- Parses standard OpenAI `choices[0].message.tool_calls[]` (`id`, `function.name`, `function.arguments`).
- **No plain-text JSON fallback**: If a provider rejects `tools` (`HTTP 400`/`422` mentioning unsupported tools/functions) or returns plain text during the capability probe instead of a native `tool_calls` entry, `OpenAiCompatibleModelProvider` returns `ModelErrorType.TOOL_CALLING_UNSUPPORTED` rather than attempting brittle regex/JSON scraping on free text.

---

## 3. Three-Stage Connection & Capability Verification (`testConnection()`)

Triggered from the Phone Agent **Settings -> Test Connection** button and returns `ConnectionTestReport(networkReachable, authValid, toolCallingSupported, summary, error)`:

1. **Stage 1 — Network & TLS Reachability**: Validates endpoint scheme (`https://` mandatory in production), establishes TLS connection using platform default trust store and hostname verifier, and verifies HTTP reachability.
2. **Stage 2 — API Key Authentication**: Issues a minimal non-tool completion (`"Reply with OK."`, `max_tokens = 16`). Distinguishes `HTTP 401`/`403` (`AUTH_ERROR`: network reachable, auth invalid) from network/TLS/DNS failures (`networkReachable = false`).
3. **Stage 3 — Native Tool Calling Probe**: Issues a completion supplying a synthetic `paos_capability_probe(ping: string)` function schema and verifies the model returns a well-formed native `tool_calls` entry with non-blank `id`, exact name `paos_capability_probe`, and valid JSON object arguments.

Only when all three stages succeed (`allPassed == true`) is the endpoint verified for full Phase 1 tool-calling operation.

---

## 4. Transport & Credential Security

- **HTTPS Mandatory & No Untrusted Redirects**: `ModelProviderConfig.validateEndpointSecurity()` rejects `http://` outside loopback tests, plus userinfo/query/fragment segments. `OpenAiCompatibleModelProvider` sets `conn.instanceFollowRedirects = false` and rejects all `3xx` redirects (`ModelErrorType.NETWORK_ERROR`) so `Authorization` headers and private data are never forwarded to unverified hosts/paths.
- **Case-Preserving URL Normalization**: `EndpointUrlNormalizer.normalize(...)` lowercases only `scheme` and `host`, omits default ports (`:443` / `:80`), and preserves exact case in URL path segments across HTTP requests, `providerFingerprint`, `KeystoreSecretStore`, and `ModelConfigStore`.
- **Android Network Security Config**:
  - Release/main manifest sets `android:usesCleartextTraffic="false"` and `@xml/network_security_config` with `cleartextTrafficPermitted="false"`.
  - Debug builds add an explicit loopback-only (`127.0.0.1`, `localhost`) exception strictly for automated Mock HTTP instrumentation tests.
- **Unmodified TLS Verification**: `OpenAiCompatibleModelProvider` never installs custom trust-all `X509TrustManager` or permissive `HostnameVerifier` implementations.
- **Secret Handling**:
  - API keys are encrypted at rest with **AndroidKeyStore AES-256-GCM** (`KeystoreSecretStore`, key alias `paos_model_api_key_aes_gcm_v1`) and bound to the exact case-preserving canonical `baseUrl`.
  - `ModelConfigStore.saveConfig(...)` clears any stored API key and refuses to save if `baseUrl` or `providerName` changes without the user explicitly re-entering the API key, preventing accidental credential leakage to a newly entered third-party endpoint.
  - Error messages are scrubbed (`Bearer <redacted>` / `<redacted-key>`) and never written to Logcat with API key values.
