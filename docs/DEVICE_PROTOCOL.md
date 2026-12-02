# PAOS Cross-Device Network Protocol (`v0.1`)

## 1. Design Principles & Layer Separation

PAOS Phase 3 extends the AAP v0.1 capability ecosystem across Mac and Android devices over **Mutual TLS (mTLS) HTTPS** without inventing a second business protocol.

| Layer | Responsibility | Implementation |
| --- | --- | --- |
| **Transport & Device Layer** (`:network-core`, `:transport-https`) | Mutual TLS certificate-pinned authentication, device identity binding (`deviceId` <-> SHA-256 cert pin), target app routing, request correlation, 64 KiB payload limits, concurrency & rate limiting, network timeouts, and `OUTCOME_UNKNOWN` propagation | `MutualTlsConfig`, `HttpsDeviceServer`, `HttpsDeviceClient`, `DeviceProtocol` |
| **Unified Security Execution Layer** (`:android:agent-core`) | Cross-caller write serialization, persistent `PendingWriteJournal`, live tool definition checks, JSON Schema input validation, cryptographically bound on-device write approval with timeout/cancellation, and server-namespaced idempotency keys | `SecureToolExecutor` |
| **AAP App Layer** (`:android:protocol-core`, `:android:agent-sdk`) | Tool `inputSchema` / `outputSchema`, business permissions, side-effect classification, persistent app-level idempotency (`Notes`, `Todo`), and business execution | `AapDispatcher`, `NotesToolsFactory`, `TodoToolsFactory`, `DesktopDemoProvider` |

## 2. Transport Binding & Limits

- **Scheme**: Strictly `https://` (`TLSv1.3` or `TLSv1.2`). Plaintext `http://` is rejected by both `PairingBundle.verifyIntegrity()` and `HttpsDeviceClient`.
- **HTTP Endpoint**: `POST /paos/v0.1/rpc` (`Content-Type: application/json; charset=utf-8`).
- **Connection Policy**: `Connection: close` and `instanceFollowRedirects = false`. Disabling keep-alive ensures revoking a peer immediately cuts off further calls; disabling redirects prevents forwarding client certificates or private data to unverified hosts.
- **Payload Cap**: Maximum **65,536 bytes (64 KiB)** for both requests and responses. Oversized requests are rejected with HTTP `413` and JSON-RPC error `PAYLOAD_TOO_LARGE` (`-32017`).
- **Concurrency & Rate Limits**: Default max **8** concurrent TLS connections and **60** requests/minute per authenticated peer device.
- **Timeouts**:
  - Connect timeout: `5,000 ms`
  - Discovery (`device/describe`, `device/apps/list`, `device/tools/list`): `2,000 ms` per peer, `2,500 ms` concurrent total discovery budget (so offline/hanging peers never stall local tools)
  - On-phone user write approval timeout: `60,000 ms` (expired approvals return `USER_APPROVAL_EXPIRED` and NEVER execute late)
  - Cross-device one-time data egress prompt timeout: `30,000 ms`
  - Tool execution timeout: default `10,000 ms` (bounded `500..30,000 ms`)
  - Client read timeout for writes: `70,000 ms` (covers approval + tool execution)

## 3. Device Identity & Unified Tool Addressing

Every device has a persistent, IP-independent identity:

```json
{
  "deviceId": "mac-658b486130b3",
  "deviceName": "PAOS Mac Desktop",
  "deviceType": "MAC_DESKTOP",
  "protocolVersion": "0.1",
  "certSha256": "<64-hex-lowercase-sha256>",
  "endpoints": ["https://192.168.1.20:8443"]
}
```

- **Device Authentication**: The server ALWAYS derives caller identity from the verified mTLS client X.509 certificate (`SSLSession.peerCertificates[0]`) looked up live in `DeviceTrustStore`.
- **Forged Identity Rejection**: If a request includes `params.claimedDeviceId` and it differs from the mTLS-authenticated peer's `deviceId`, the server rejects with `DEVICE_IDENTITY_MISMATCH` (`-32011`).
- **Unified Tool Addressing**: `deviceId + appId + toolName`, wrapped in `AgentAppTrustRef(deviceId, transportKind, principalId, appId, appName, deviceName)` where `grantScopeKey = "$deviceId|$transportKind|$principalId|$appId"`.
- Same-named apps/tools on Android and Mac receive distinct `grantScopeKey`s and collision-free `ToolRegistry` model aliases; they never overwrite routes or inherit permissions/cloud egress grants.

## 4. JSON-RPC 2.0 Device Methods

Batch arrays and notifications (missing `id`) are rejected. `params.protocolVersion` must equal `"0.1"` (otherwise `UNSUPPORTED_PROTOCOL_VERSION`, `-32004`).

### 4.1 `device/describe`
Returns verified device identity metadata (`deviceId`, `deviceName`, `deviceType`, `certSha256`, `capabilities`, `serverStatus`).

### 4.2 `device/apps/list`
Returns connected apps on the remote device (`apps: [{appId, appName, appVersion, status, toolCount, grantedToolNames}]`). Contains metadata only — zero private user records.

### 4.3 `device/tools/list`
Params: `{ "protocolVersion": "0.1", "appId": "paos.todo" }`  
Returns AAP `ToolDescriptor` schemas, side effects, `outputDataClassification`, and `grantedToolNames` authorized for the calling peer.

### 4.4 `device/tools/call`
Params:
```json
{
  "protocolVersion": "0.1",
  "appId": "paos.todo",
  "toolName": "todo.create",
  "arguments": { "title": "Review mTLS pairing", "priority": "high" },
  "operationId": "cli-op-9a1b2c3d4e5f",
  "timeoutMs": 10000
}
```
Result:
```json
{
  "protocolVersion": "0.1",
  "deviceId": "android-1472815532e9",
  "appId": "paos.todo",
  "toolName": "todo.create",
  "status": "SUCCESS",
  "executionSucceeded": true,
  "output": { "todoId": "...", "status": "pending", "priority": "high", "createdAt": "..." },
  "replayed": false,
  "outputDataClassification": "metadata",
  "egressStatus": "ALLOWED",
  "egressMessage": null,
  "outcomeUncertain": false
}
```
> **Execution vs. Egress Separation (`v0.4.1`)**: When a write operation commits (`executionSucceeded: true`, `status: "SUCCESS"` or `"REPLAYED"`) but cross-device return-data egress is denied, the server returns `egressStatus: "DENIED"`, `output: null`, and a human-readable `egressMessage` instead of failing the write — preventing duplicate writes while withholding unauthorized output.

## 5. Error Codes

| Error Type | JSON-RPC Code | Meaning |
| --- | --- | --- |
| `DEVICE_NOT_PAIRED` | `-32010` | Client certificate is unknown or revoked |
| `DEVICE_IDENTITY_MISMATCH` | `-32011` | `claimedDeviceId` or response `deviceId` does not match pinned peer |
| `DEVICE_PERMISSION_DENIED` | `-32012` | Layer 2 per-device app/tool grant missing |
| `CROSS_DEVICE_EGRESS_DENIED` | `-32013` | Layer 3 cross-device data egress grant missing or denied for read tools (`SENSITIVE` is never auto-exported) |
| `USER_APPROVAL_REJECTED` | `-32014` | User explicitly rejected write action on device |
| `USER_APPROVAL_EXPIRED` | `-32015` | User approval timed out before dispatch (zero side effects) |
| `WRITE_PAUSED_PENDING_RESOLUTION` | `-32016` | Target device has an unresolved `OUTCOME_UNKNOWN` write |
| `PAYLOAD_TOO_LARGE` | `-32017` | Request or response exceeded 64 KiB |
| `RATE_LIMIT_EXCEEDED` | `-32018` | Per-peer request rate limit exceeded |
| `SERVER_STOPPED` | `-32019` | Target device network service stopped |
| `OUTCOME_UNKNOWN` | `-32020` | Post-send failure/timeout/malformed response on a write |
| `CLIENT_DISCONNECTED` | `-32021` | Client disconnected before dispatch (zero side effects) |
| `TOOL_DEFINITION_CHANGED` | `-32022` | Live tool definition changed since approval/recording |
| `MANUAL_VERIFICATION_REQUIRED` | `-32023` | Automatic replay blocked because target business idempotency record is missing or unconfirmable |
| `PROTOCOL_RESPONSE_INVALID` | `-32024` | Client rejected response failing ID, error-code, identity, invariant, or `outputSchema` validation |
| `UNSUPPORTED_PROTOCOL_VERSION` | `-32004` | Protocol version mismatch |
| `IDEMPOTENCY_CONFLICT` | `-32005` | Same `operationId` reused with different arguments |
| `APP_UNAVAILABLE` | `-32006` | Target app disconnected or unavailable |
| `TOOL_NOT_FOUND` | `-32001` | Tool does not exist on target app |
| `INVALID_ARGUMENTS` | `-32602` | Schema validation, missing/invalid `operationId`, or argument error |

## 6. Cross-Device Write Idempotency & Uncertainty Rules (`v0.4.1`)

1. Every remote write MUST supply a valid, stable `operationId` matching `^[A-Za-z0-9._:/-]{1,128}$` (never reusing raw JSON-RPC `id`). CLI determines read vs. write strictly from trusted `ToolDescriptor.sideEffect`.
2. `SecureToolExecutor` derives a **collision-free 192-bit SHA-256 server-namespaced idempotency key**: `r2-<sha256("v1|dev=<deviceId>|fp=<certSha256>|scope=<grantScopeKey>|tool=<toolName>|op=<fullOperationId>")[0..47]>`. Long `operationId`s sharing a long prefix never collide.
3. **Privacy-Safe `RemoteOperationLedger`**: Approved/executed remote writes persist only SHA-256 argument hashes and identity/tool-definition bindings (never plaintext private arguments).
4. **Pre-send / Undispatched vs. Post-dispatch Distinction**:
   - Connection refused / TLS handshake rejection -> `preSendFailure = true` (definitely not executed).
   - Device unpair, tool revocation, client TCP disconnect, approval timeout, or server stop BEFORE dispatch -> cancelled immediately with zero side effects and clean `PendingWriteJournal`.
   - Socket reset, read timeout, or invalid/malformed response (ID mismatch, identity mismatch, `outputSchema` violation) AFTER sending a write -> `outcomeUncertain = true` (`OUTCOME_UNKNOWN`).
5. **Safe Same-Key Retry**:
   - Retrying with the **exact same** `operationId` and **identical** arguments re-verifies live device pairing, full cert SHA-256, Layer 2 permissions, live `toolDefinitionHash`, and target app business idempotency record presence (`PRESENT`).
   - If the peer is unpaired, tool definition drifted (`TOOL_DEFINITION_CHANGED`), or the target app's business idempotency record is missing/unconfirmable after restart (`MANUAL_VERIFICATION_REQUIRED`), automatic replay is refused with zero duplicate writes.
   - Reusing the same `operationId` with **different** arguments is rejected with `IDEMPOTENCY_CONFLICT` (`-32005`).
