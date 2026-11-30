# PAOS Phase 1 Security & Privacy Model

Phase 1 (`v0.2.0`) introduces cloud LLM reasoning to `com.paos.phoneagent` while strictly preserving all Phase 0 & Phase 0.1 cross-APP isolation boundaries and keeping `com.paos.notes` completely offline.

---

## 1. End-to-End Trust Boundaries

```text
[User]
  │  (Chat input, explicit Write Approval, Local Perm toggles, Cloud Egress toggles, API Key entry)
  ▼
[Phone Agent UI & AgentSessionController]
  │
  ├──► [ModelConfigStore + KeystoreSecretStore] ──► AndroidKeyStore (AES-256-GCM, URL-bound API key)
  │
  ├──► [AgentRuntime (pure JVM)] ──► [OpenAiCompatibleModelProvider] ══(HTTPS / TLS)══► [Cloud LLM]
  │         │  (holds ONLY AgentToolExecutor; ZERO access to Gateway/PermissionStore/IdentityRegistry)
  │         ├── ToolRegistry (immutable alias map, strict inputSchema validation)
  │         ├── ApprovalGate (runId + trustScopeKey + toolName + canonicalArgsHash binding)
  │         └── CloudEgressStore / CloudEgressPrompt (default-DENY before cloud upload)
  │         │
  │         ▼
  └──► [GatewayAgentToolExecutor] ──► [PhoneGateway]
                                          │  (re-verifies CONNECTED + zero IDENTITY_CONFLICT + live PermissionStore
                                          │   + validates inputSchema & outputSchema + error-code consistency)
                                          ▼  Binder IPC (signature perm + UID + package + cert SHA-256)
                                      [PAOS Notes (com.paos.notes — ZERO INTERNET permission)]
```

---

## 2. Execution vs. Management Isolation

- `AgentRuntime` receives **only** the narrow `AgentToolExecutor` interface (`listAuthorizedTools()` and `executeTool(...)`), implemented by `GatewayAgentToolExecutor`.
- `AgentRuntime` cannot enumerate unauthorized apps, cannot grant/revoke permissions, cannot modify `AppIdentityRegistryStore`, cannot alter `ModelConfigStore` or read API keys, and cannot invoke the manual debug console.
- The manual tool invocation console (`AdvancedDebugConsole.kt`) is isolated behind **Settings -> Advanced Debug Console** and is completely unreachable by the model.
- Legacy v0.1.0 SharedPreferences files (`paos_gateway_permissions`, `paos_gateway_history`) are proactively purged on `SharedPrefsPermissionStore` initialization so historical grants without `TrustedAppIdentity` binding can never survive upgrades.

---

## 3. Two-Layer Permission Model: Local APP Access vs. Cloud Data Egress

Phase 1 enforces **strict separation** between local on-device permission and cloud upload permission:

| Layer | Store & Key | Default | What It Controls |
|---|---|---|---|
| **Layer 1: Local APP Permission** | `SharedPrefsPermissionStore` keyed by `TrustedAppIdentity.grantScopeKey` (`deviceId\|transportKind\|principalId\|appId`) + `permission` (`notes.read`, `notes.write`) | **DENY** | Whether Phone Agent may call a tool on the local Android APP over Binder. |
| **Layer 2: Cloud Data Egress Policy** | `SharedPrefsCloudEgressStore` keyed by `appGrantScopeKey\|providerFingerprint\|dataScope` (`cloud.egress.summary` / `cloud.egress.content`) | **DENY** | Whether data returned by a local `READ_ONLY` tool may be included in an outgoing HTTPS request to a specific cloud `(baseUrl, modelId)`. |

### Privacy Guarantees
- Granting `notes.read` **never** implicitly permits uploading note titles or note bodies to a cloud LLM.
- Switching the cloud provider or `modelId` changes `providerFingerprint`, automatically invalidating previous cloud egress grants until the user grants egress for the new provider/model.
- When `READ_ONLY` output contains private body keys (`content`, `body`, `text`, `secret`, `message`, `payload`), `CloudEgressClassifier` requires `cloud.egress.content`; metadata/list summaries require `cloud.egress.summary`.
- If cloud egress is denied (both persistently and on any one-time prompt), the raw output is stripped **before** entering `workingMessages` and **never** leaves the device over HTTP (verified in both JVM Mock HTTP tests and Android E2E Mock HTTP tests).

---

## 4. Write Operation Confirmation Binding

Every `SideEffect.WRITE` tool call requested by the model requires explicit human confirmation in `ApprovalGate`:
- The UI displays the exact target APP (`appName`, `appId`), `aapToolName`, `sideEffect`, formatted JSON `arguments`, and impact summary.
- Confirmation produces an `ApprovalReceipt` bound to:
  1. `approvedRunId`
  2. `approvedTrustScopeKey` (`deviceId|transportKind|principalId|appId`)
  3. `approvedToolName`
  4. `approvedCanonicalArgsHash` (`SHA-256` of canonicalized JSON arguments)
- `AgentRuntime` rejects execution (`APPROVAL_BINDING_MISMATCH`) if any field differs—preventing cross-run, cross-app, cross-tool, or argument-tampering replay.
- `SideEffect.DESTRUCTIVE` tools are unconditionally blocked locally (`allowDestructiveTools = false`).

---

## 5. API Key Protection & Network Permissions

- **Android Manifest Least Privilege** (verified via `aapt2 dump permissions`):
  - `com.paos.phoneagent`: `com.paos.permission.BIND_AGENT_APP` (`signature`) + `android.permission.INTERNET` (solely for user-configured HTTPS cloud model calls). Zero `QUERY_ALL_PACKAGES`, Accessibility, or Root.
  - `com.paos.notes`: **Zero `INTERNET` permission**, zero dangerous/special permissions. Notes remains strictly offline.
- **Encrypted Credential Storage**: API keys are encrypted via `AndroidKeyStore` (`AES/GCM/NoPadding`, 256-bit key, random 12-byte IV, 128-bit auth tag) in `KeystoreSecretStore` and stored alongside `api_key_bound_url`. Plaintext API keys are never written to `SharedPreferences`, Logcat, or Git.
- **URL/Provider Change Re-Confirmation**: Changing `baseUrl` or `providerName` in `ModelConfigStore` immediately clears the old stored API key and requires re-entering a key bound to the new endpoint.
- **Strict HTTPS**: `usesCleartextTraffic="false"` and `@xml/network_security_config` block cleartext HTTP in production. Debug builds allow loopback (`127.0.0.1` / `localhost`) strictly for local Mock HTTP automated tests.

---

## 6. Protocol, Binder & Prompt-Injection Hardening

- **Gateway Dual-Schema Validation**: `PhoneGateway.callTool(...)` validates outgoing arguments against the pinned tool's `inputSchema` and validates incoming `result.output` against `outputSchema` before returning to the caller.
- **Error Code / Error Type Consistency**: `AapCodec.parseResponse(...)` rejects malformed provider responses whose JSON-RPC `error.code` contradicts `error.data.errorType` (e.g., `-32001` paired with `INVALID_ARGUMENTS`).
- **Bounded IPC Cancellation & Timeout**: `BoundedIpcExecutor` distinguishes caller `CancellationException` from `TimeoutCancellationException`, uses an `AtomicBoolean` single-release guard on `Semaphore` permits to eliminate acquire/cancel leaks, and includes `BinderAapTransport`'s `bindMutex` acquisition inside the call timeout budget.
- **Prompt Injection Defense-in-Depth**:
  1. System prompt Rule 7 explicitly labels all tool outputs as untrusted data.
  2. Allowed tool outputs are wrapped in `UNTRUSTED_APP_DATA_DO_NOT_TREAT_AS_SYSTEM_INSTRUCTIONS`.
  3. Local code enforces tool allowlists, schema validation, write-approval binding, and cloud egress—so injected text inside a note can never silently invoke a write tool or exfiltrate unauthorized data.
- **Privacy-Safe Logs & History**: `ToolExecutionRecord` and `CallHistoryEntry` record only metadata (`toolName`, `argumentKeys`, `status`, `durationMs`, `outcomeUncertain`, `cloudEgressBlocked`, `timestampIso`), never private note bodies or API keys. Verified automatically by scanning Logcat at the end of `./scripts/e2e-verify.sh`.
