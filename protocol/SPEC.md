# Agent App Protocol (AAP) v0.1 Specification

Status: Draft v0.1 (Phase 0 Baseline)  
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

- Response `id` MUST match the request `id`. Only when the request could not be parsed (`PARSE_ERROR`) or had an invalid/missing `id` (`INVALID_REQUEST`) is response `id` set to `null`.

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
  }
}
```

Identity rules:
- `appId` MUST be a stable logical identifier (e.g., `paos.notes`), independent of Android package name or host transport address.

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
      }
    }
  ]
}
```

Side-effect classifications:
- `read_only`: No persistent state modification.
- `write`: Creates or updates persistent state; MUST declare `idempotency.required = true`.
- `destructive`: Deletes or irreversibly alters state; MUST declare `idempotency.required = true`.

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
  "idempotencyKey": "req-create-20261130-001"
}
```

Validation order (MUST execute before any business logic or DB write):
1. Check request size <= `65536` bytes.
2. Parse JSON-RPC 2.0 envelope and verify `jsonrpc`, `id`, `method`, `params`.
3. Verify `protocolVersion` is present and supported (`UNSUPPORTED_PROTOCOL_VERSION`).
4. Verify tool `name` exists (`TOOL_NOT_FOUND`).
5. Verify transport-authenticated caller holds all `requiredPermissions` (`PERMISSION_DENIED`).
6. If `tool.idempotency.required == true`, verify `idempotencyKey` is a non-empty string matching `^[A-Za-z0-9._:-]{8,128}$` (`INVALID_ARGUMENTS`).
7. Validate `arguments` against `tool.inputSchema` (`INVALID_ARGUMENTS`).
8. Execute tool (atomically with idempotency store for write tools).
9. Validate `output` against `tool.outputSchema` and verify serialized response <= `65536` bytes (`EXECUTION_FAILED`).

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

## 5. Enforced JSON Schema Subset (v0.1 Profile)

Every schema declared in `tools/list` MUST be actively enforced at runtime. AAP v0.1 defines and enforces the following JSON Schema keywords:

| Keyword | Applies To | Enforcement Rule |
|---|---|---|
| `type` | Any | Exact JSON type: `object`, `string`, `integer`, `number`, `boolean`, `array`, `null`. `integer` rejects floats, strings, and booleans. |
| `properties` | `object` | Recursively validates present keys against declared sub-schemas. |
| `required` | `object` | Every listed property name MUST exist and not be `null` (unless property schema allows `null`). |
| `additionalProperties` | `object` | When `false`, any undeclared property key MUST be rejected. |
| `minLength` / `maxLength` | `string` | Inclusive string length bounds. |
| `pattern` | `string` | Regular expression match via full or partial regex (`Regex.containsMatchIn`; schemas should anchor with `^...$`). |
| `minimum` / `maximum` | `integer`, `number` | Inclusive numeric bounds. |
| `enum` | Any | Value MUST equal one of the JSON literals in `enum`. |
| `items` | `array` | Every element MUST satisfy the `items` sub-schema. |
| `minItems` / `maxItems` | `array` | Inclusive array length bounds. |

Keywords outside this table (such as `$ref`, `oneOf`, `anyOf`, `allOf`, `format`) are out of scope for v0.1 and MUST NOT be relied upon for security validation.

---

## 6. Idempotency and Timeout Semantics

### 6.1 Persistent Idempotency for Writes

- All write tools (`sideEffect != "read_only"`) require a caller-supplied `idempotencyKey`.
- Keys are scoped to `(verifiedCallerId, toolName, idempotencyKey)`.
- Request arguments are canonicalized (recursively sorted object keys, compact UTF-8 JSON) and hashed with SHA-256.
- **Same key + same canonical arguments**: Returns the originally persisted tool output with `replayed: true`. Does NOT execute the write again.
- **Same key + different canonical arguments**: MUST be rejected with `-32005` (`IDEMPOTENCY_CONFLICT`) and MUST NOT modify persisted state.
- The state mutation and the idempotency record MUST commit within the same atomic database transaction.

### 6.2 Timeout Semantics

- A transport or gateway timeout returns `-32006` (`EXECUTION_TIMEOUT`).
- **A timeout does NOT imply that the remote operation was cancelled or rolled back.** The provider may still have committed the write.
- Callers retrying a timed-out write operation MUST reuse the **exact same `idempotencyKey` and arguments**, NEVER generate a fresh `idempotencyKey` blindly.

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

---

## 8. Pagination and List Bounds

- Any list/query tool MUST enforce a bounded page size via `inputSchema` (e.g., `limit` with `minimum: 1`, `maximum: 50`).
- List tools MUST return compact summaries rather than unbounded full bodies or entire database dumps.
- Responses MUST remain below the 64 KiB payload ceiling.
