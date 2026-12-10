# Agent App Protocol (AAP) v0.1 Specification (Revision v0.1.1)

Status: Phase 0.1 Hardened Baseline (`v0.1.1`, wire `protocolVersion: "0.1"`)  
Encoding: UTF-8 JSON  
Framing: JSON-RPC 2.0 (strict request/response subset)  
Platform Dependency: None (platform- and transport-agnostic)

## 1. Purpose and Scope

The Agent App Protocol (AAP) defines a structured, transport-independent contract allowing an AI Agent or Gateway to discover app metadata, inspect tool schemas/permissions, and invoke application capabilities without GUI scraping, accessibility services, or platform-specific RPC signatures.

AAP v0.1 takes inspiration from MCP's capability discovery and tool invocation concepts, while intentionally remaining a minimal, self-contained protocol. **AAP v0.1 does not claim full MCP compliance.**

### Explicit Non-Goals and Limitations in v0.1

- **No JSON-RPC Batch Requests**: JSON arrays as top-level messages MUST be rejected with `-32600` (`INVALID_REQUEST`).
- **No JSON-RPC Notifications**: Requests omitting `id` or setting `id: null` MUST be rejected with `-32600` (`INVALID_REQUEST`).
- **No Long-Running Async Jobs / Streaming / Subscriptions**: Every call is a single synchronous request/response with a caller-enforced timeout.
- **No Platform Types**: Payloads MUST NOT depend on Android `Context`, `Intent`, `Bundle`, `Parcelable`, or any OS-specific type.
- **No Self-Asserted Identity**: Caller identity and authorization MUST be enforced by the transport/gateway boundary, never trusted from request JSON fields.

---

## 2. Wire Format and Limits

### 2.1 Encoding and Size Limits

- All messages MUST be valid UTF-8 encoded JSON objects.
- **Maximum Request Size**: `65536` bytes (`64 KiB` UTF-8). Requests exceeding this limit MUST be rejected with error code `-32008` (`PAYLOAD_TOO_LARGE`).
- **Maximum Response Size**: `65536` bytes (`64 KiB` UTF-8). If an execution result serializes to more than `65536` bytes, the provider MUST fail the call with `-32007` (`EXECUTION_FAILED`) and detail `responseSizeLimitExceeded`.

### 2.2 Request Envelope

```json
{
  "jsonrpc": "2.0",
  "id": "req-001",
  "method": "tools/call",
  "params": { }
}
```

- `jsonrpc`: MUST be exact string `"2.0"`.
- `id`: REQUIRED. MUST be a non-empty JSON string or integer number (booleans, floats, objects, arrays, and `null` are invalid).
- `method`: REQUIRED string. Supported methods in v0.1: `app/describe`, `tools/list`, `tools/call`.
- `params`: Optional JSON object for `app/describe` and `tools/list`; REQUIRED JSON object for `tools/call`.

### 2.3 Response Envelope

Success and error fields are **strictly mutually exclusive**.

Success response:
```json
{
  "jsonrpc": "2.0",
  "id": "req-001",
  "result": { }
}
```

Error response:
```json
{
  "jsonrpc": "2.0",
  "id": "req-001",
  "error": {
    "code": -32602,
    "message": "Human-readable error description",
    "data": {
      "errorType": "INVALID_ARGUMENTS",
      "retryable": false,
      "details": {
        "field": "title",
        "reason": "required property missing"
      }
    }
  }
}
```

- Response `id` MUST match the request `id`. Only when the request could not be parsed (`PARSE_ERROR`), exceeded payload limits (`PAYLOAD_TOO_LARGE`), or had an invalid/missing `id` (`INVALID_REQUEST`) is response `id` set to `null`.
- Clients MUST strictly validate every response before trusting or returning it:
  - UTF-8 byte length <= `65536` bytes.
  - Top-level JSON object containing ONLY `jsonrpc`, `id`, and strictly one of `result` OR `error` (even `{"result": null, "error": {...}}` is invalid).
  - Exact `jsonrpc == "2.0"` and strict `id` equality against the outgoing request `id`.
  - Exact `protocolVersion` match in method results; `tools/list` `appId` MUST match `app/describe` `appId`; `tools/call` `toolName` MUST match the requested tool name.
  - Any response failing validation MUST be surfaced as a structured `EXECUTION_FAILED` error and MUST NOT crash the caller.

---

## 3. Protocol Versioning

- Current version string: `"0.1"`.
- `app/describe` and `tools/list` accept an optional `params.protocolVersion`. If supplied and not in the provider's `supportedProtocolVersions`, the provider MUST return `-32004` (`UNSUPPORTED_PROTOCOL_VERSION`).
- `tools/call` REQUIRES `params.protocolVersion`. Missing or non-string value returns `-32602` (`INVALID_ARGUMENTS`). Any unsupported version returns `-32004` (`UNSUPPORTED_PROTOCOL_VERSION`).
- Providers MUST NOT mutate state when rejecting an unsupported protocol version.

---

## 4. Methods

### 4.1 `app/describe`

Returns stable, platform-independent identity and capability metadata for the app.

Request `params` (optional):
```json
{
  "protocolVersion": "0.1"
}
```

Result:
```json
{
  "protocolVersion": "0.1",
  "appId": "paos.notes",
  "appName": "PAOS Notes",
  "appVersion": "0.1.0",
  "supportedProtocolVersions": ["0.1"],
  "capabilities": {
    "tools": true,
    "idempotentWrites": true,
    "maxPayloadBytes": 65536
  },
  "instanceGeneration": "gen-a91f3c..."
}
```

Identity rules:
- `appId` MUST be a stable logical identifier (e.g., `paos.notes`), independent of Android package name or host transport address.
- `instanceGeneration` (optional backward-compatible extension, `v0.4.8+`): An opaque, app-private data-lifecycle generation identifier persisted inside the APP's private storage. Normal process restarts and in-place APK upgrades preserve `instanceGeneration`; clearing APP data (`pm clear`) or uninstalling/reinstalling generates a fresh `instanceGeneration`. Persistence failure MUST fail closed (return `null`).

### 4.2 `tools/list`

Returns all tools exposed by the app, including enforced input/output JSON Schemas, required permissions, side-effect classification, and idempotency requirements.

Request `params` (optional):
```json
{
  "protocolVersion": "0.1"
}
```

Result:
```json
{
  "protocolVersion": "0.1",
  "appId": "paos.notes",
  "tools": [
    {
      "name": "notes.create",
      "description": "Create a new note in private storage.",
      "inputSchema": { ... },
      "outputSchema": { ... },
      "requiredPermissions": ["notes.write"],
      "sideEffect": "write",
      "idempotency": {
        "required": true,
        "scope": "caller_and_tool"
      },
      "outputDataClassification": "metadata"
    }
  ]
}
```

Side-effect classifications:
- `read_only`: No persistent state modification.
- `write`: Creates or updates persistent state; MUST declare `idempotency.required = true`.
- `destructive`: Deletes or irreversibly alters state; MUST declare `idempotency.required = true`.

Optional output data classification (`outputDataClassification`, backward-compatible extension):
- `public`: Non-private output safe to send to external models without extra cloud data egress approval.
- `metadata`: App summaries, titles, counts, IDs, or timestamps; requires summary-level cloud data egress authorization before uploading to a cloud model.
- `private_content`: User-authored or private app content (e.g., note bodies); requires private-content cloud data egress authorization before uploading.
- `sensitive`: Highly sensitive data (e.g., credentials, financial, health); **automatic/persistent cloud upload is prohibited by default** and requires explicit per-call consent (or blocked).
- **Backward compatibility**: Older AAP v0.1 APPs may omit `outputDataClassification`. Gateways and Agent Runtimes MUST treat any undeclared (`null`) `outputDataClassification` strictly as `private_content` (never falling back to field-name heuristics) and MUST enforce the classification uniformly on **both read and write** tool outputs.

### 4.3 `tools/call`

Invokes a named tool with structured arguments.

Request `params`:
```json
{
  "protocolVersion": "0.1",
  "name": "notes.create",
  "arguments": {
    "title": "Meeting Notes",
    "content": "Discuss Phase 0 milestones."
  },
  "idempotencyKey": "req-create-20261130-001",
  "expectedAppInstanceGeneration": "gen-a91f3c..."
}
```

> **`expectedAppInstanceGeneration` (optional request metadata, `v0.4.8.1+`)**: Placed at the top-level JSON-RPC `params` (never inside business `arguments` or tool JSON Schemas). When supplied, the target APP's `AapDispatcher` MUST verify live `instanceGeneration == expectedAppInstanceGeneration` BEFORE invoking any tool handler or producing business side effects. Any missing or mismatched live generation MUST be rejected with `-32010` (`APP_INSTANCE_CHANGED`, `retryable: false`). Older APPs that omit `instanceGeneration` remain compatible for read-only tools and initial approved writes, but Gateways/Executors MUST NEVER assume they support safe automatic write replay.

Validation order (MUST execute before any business logic or DB write):
1. Check request size <= `65536` bytes.
2. Parse JSON-RPC 2.0 envelope and verify `jsonrpc`, `id`, `method`, `params`.
3. Verify `protocolVersion` is present and supported (`UNSUPPORTED_PROTOCOL_VERSION`).
4. Verify tool `name` exists (`TOOL_NOT_FOUND`).
5. Verify transport-authenticated caller holds all `requiredPermissions` (`PERMISSION_DENIED`).
6. If `expectedAppInstanceGeneration` is provided, verify live APP `instanceGeneration` is non-null and matches exactly (`APP_INSTANCE_CHANGED`).
7. If `tool.idempotency.required == true`, verify `idempotencyKey` is a non-empty string matching `^[A-Za-z0-9._:-]{8,128}$` (`INVALID_ARGUMENTS`).
8. Validate `arguments` against `tool.inputSchema` (`INVALID_ARGUMENTS`).
9. Execute tool (atomically with idempotency store for write tools).
10. Validate `output` against `tool.outputSchema` and verify serialized response <= `65536` bytes (`EXECUTION_FAILED`).

Result:
```json
{
  "protocolVersion": "0.1",
  "toolName": "notes.create",
  "output": {
    "noteId": "550e8400-e29b-41d4-a716-446655440000",
    "title": "Meeting Notes",
    "createdAt": "2026-11-30T10:30:00Z"
  },
  "replayed": false
}
```

---

## 5. Enforced JSON Schema Subset (v0.1.1 Profile)

Every schema declared in `tools/list` MUST be actively enforced at runtime AND validated against the supported keyword allowlist. **Unsupported schema constraint keywords MUST be rejected** at registration and discovery time rather than silently ignored.

| Keyword | Applies To | Enforcement Rule |
|---|---|---|
| `type` | Any | Exact JSON type: `object`, `string`, `integer`, `number`, `boolean`, `array`, `null`. |
| `properties` | `object` | Recursively validates present keys against declared sub-schemas. |
| `required` | `object` | Every listed property name MUST exist. |
| `additionalProperties` | `object` | MUST be boolean (`true` or `false`). When `false`, any undeclared property key MUST be rejected. |
| `minLength` / `maxLength` | `string` | Non-negative integer bounds (`minLength <= maxLength`). |
| `pattern` | `string` | Valid regular expression match (`Regex.containsMatchIn`; schemas should anchor with `^...$`). |
| `minimum` / `maximum` | `integer`, `number` | Finite exact decimal bounds (`minimum <= maximum`). |
| `enum` | Any | Non-empty array; value MUST equal one of the JSON literals in `enum`. |
| `items` | `array` | Schema object; every element MUST satisfy the `items` sub-schema. |
| `minItems` / `maxItems` | `array` | Non-negative integer bounds (`minItems <= maxItems`). |
| `title` / `description` | Any | Optional informational annotations only. |

### Unified Numeric & Default-Value Rules (v0.1.1)

- **Strict `integer`**: MUST be an unquoted JSON number matching `^-?(0|[1-9][0-9]*)$` within signed 64-bit integer range (32-bit where tool handler requires `Int`). Decimals (`10.0`, `10.5`), scientific notation (`1e1`), strings (`"10"`), and booleans MUST be rejected uniformly by both schema validation and tool parsers.
- **Finite `number`**: Accepts integer, decimal, and scientific notation representable as a finite IEEE-754 double; rejects `NaN`/infinity and strings.
- **No Silent Default Substitution**: Tool handlers MUST NOT silently fall back to a default value when an optional argument key is present in `arguments` with an invalid representation. Defaults apply strictly when the key is absent.
- **Unsupported Constraints Rejected**: Keywords outside the table above (such as `$ref`, `oneOf`, `anyOf`, `allOf`, `not`, `format`, `const`, `multipleOf`, `uniqueItems`, or object-valued `additionalProperties`) are explicitly rejected.

---

## 6. Idempotency, Timeout, and Permission Revocation Semantics

### 6.1 Persistent Idempotency for Writes

- All write tools (`sideEffect != "read_only"`) require a caller-supplied `idempotencyKey`.
- Keys are scoped to `(verifiedCallerId, toolName, idempotencyKey)`.
- Request arguments are canonicalized (recursively sorted object keys, compact UTF-8 JSON) and hashed with SHA-256.
- **Same key + same canonical arguments**: Returns the originally persisted tool output with `replayed: true`. Does NOT execute the write again.
- **Same key + different canonical arguments**: MUST be rejected with `-32005` (`IDEMPOTENCY_CONFLICT`) and MUST NOT modify persisted state.
- The state mutation and the idempotency record MUST commit within the same atomic database transaction.

### 6.2 Timeout Semantics

- A transport or gateway timeout returns `-32006` (`EXECUTION_TIMEOUT`, `retryable: true`).
- **A timeout does NOT imply that the remote operation was cancelled or rolled back.** The provider may still commit the write after the client returns `EXECUTION_TIMEOUT`.
- Callers retrying a timed-out write operation MUST reuse the **exact same `idempotencyKey` and arguments**, NEVER generate a fresh `idempotencyKey` blindly.

### 6.3 Permission Revocation Semantics

- Permission grants are read atomically by the Gateway when a `tools/call` is initiated.
- Revoking a permission immediately rejects all **newly initiated** calls with `-32003` (`PERMISSION_DENIED`).
- Calls already **in flight** across IPC at the instant of revocation are not forcibly cancelled mid-transaction (consistent with non-cancellation timeout semantics).

---

## 7. Error Codes

| Code | `error.data.errorType` | Retryable | Meaning |
|---|---|---|---|
| `-32700` | `PARSE_ERROR` | `false` | Malformed UTF-8 or invalid JSON syntax. |
| `-32600` | `INVALID_REQUEST` | `false` | Invalid JSON-RPC 2.0 envelope (e.g. batch, missing `id`, wrong `jsonrpc`). |
| `-32601` | `METHOD_NOT_FOUND` | `false` | Unknown JSON-RPC method (not `app/describe`, `tools/list`, `tools/call`). |
| `-32602` | `INVALID_ARGUMENTS` | `false` | Missing/invalid params, invalid `idempotencyKey`, or inputSchema validation failure. |
| `-32001` | `TOOL_NOT_FOUND` | `false` | Requested tool name is not registered by the target app. |
| `-32002` | `APP_UNAVAILABLE` | `true` | Target app is not installed, crashed, unbound, or failed identity verification. |
| `-32003` | `PERMISSION_DENIED` | `false` | Caller is untrusted or lacks a required user-granted permission. |
| `-32004` | `UNSUPPORTED_PROTOCOL_VERSION` | `false` | Requested `protocolVersion` is not supported by the provider. |
| `-32005` | `IDEMPOTENCY_CONFLICT` | `false` | `idempotencyKey` was already used with different arguments. |
| `-32006` | `EXECUTION_TIMEOUT` | `true` | Transport or provider exceeded the execution timeout (retry writes ONLY with same idempotencyKey). |
| `-32007` | `EXECUTION_FAILED` | `false` | Unhandled provider failure, outputSchema violation, or response size limit exceeded. |
| `-32008` | `PAYLOAD_TOO_LARGE` | `false` | Request exceeded the 64 KiB (`65536` bytes) UTF-8 limit. |
| `-32009` | `BUSINESS_REJECTED` | `false` | Business constraint rejected the operation with zero state mutation (e.g., schedule conflict or revision mismatch). |
| `-32010` | `APP_INSTANCE_CHANGED` | `false` | Target APP data-lifecycle `instanceGeneration` is unavailable or does not match `expectedAppInstanceGeneration`; zero side effects performed. |

---

## 8. Pagination and List Bounds

- Any list/query tool MUST enforce a bounded page size via `inputSchema` (e.g., `limit` with `minimum: 1`, `maximum: 50`).
- List tools MUST return compact summaries rather than unbounded full bodies or entire database dumps.
- Responses MUST remain below the 64 KiB payload ceiling.

---

## 9. Unified `outputDataClassification` & Cross-Device Transport (`v0.4.0`)

- **Data Classification Rule**: Any tool whose output includes user-authored free text (`title`, `description`, `content`, etc.) MUST declare `outputDataClassification: "private_content"` (or omit the field, which defaults strictly to `private_content`). Only minimal operational receipts containing zero user free text (IDs, enums, timestamps, counts) may declare `"metadata"`. `"sensitive"` tools are prohibited from automatic persistent cloud or cross-device export.
- **Cross-Device Transport**: AAP v0.1 capabilities are transported across devices via the device-layer mTLS HTTPS JSON-RPC 2.0 protocol specified in [`docs/DEVICE_PROTOCOL.md`](../docs/DEVICE_PROTOCOL.md), preserving all AAP tool schemas, side-effect semantics, permissions, and persistent idempotency guarantees without requiring apps to add network code.
