# Personal Agent OS (PAOS) — Phase 0 Acceptance Report

Date: 2026-11-30  
Host: macOS 27.2.1 (`arm64`, 16 GiB RAM, HVF enabled)  
Test Target: Isolated Android 15 (API 35) ARM64 Emulator (`paos_api35_arm64_v8a`, `emulator-5560`)  
Overall Phase 0 Verdict: **PASS (12 / 12 Acceptance Criteria Verified — 0 FAIL, 0 BLOCKED)**  
Phase 0.1 (`v0.1.1`) Closure Update: All external audit P1/P2 findings and 10 supplementary UI/IPC/security acceptance checks have been resolved and verified in [PHASE0_1_REPORT.md](PHASE0_1_REPORT.md).

---

## 1. Built APK Artifacts

| Artifact | Application ID | Size | Signing Certificate SHA-256 | Path |
|---|---|---|---|---|
| **Phone Agent APK** | `com.paos.phoneagent` | 16 MiB | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` (`PAOS Dev FirstParty`) | `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` |
| **Notes APK** | `com.paos.notes` | 16 MiB | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` (`PAOS Dev FirstParty`) | `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` |
| **Untrusted Caller Test APK** | `com.paos.untrusted.caller` | 2.3 MiB | `4986adae199befe3167869c423f7980d689b9a528d022c8352efcb9b9a665647` (`PAOS Untrusted Caller`) | `android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk` |

---

## 2. Acceptance Criteria Verification Matrix (A–L)

| ID | Criterion | Status | Executed Command(s) | Real Observed Evidence |
|---|---|---|---|---|
| **A** | Both APKs install and launch independently with separate `applicationId`, processes, and private data spaces | **PASS** | `./scripts/build.sh` and `./scripts/e2e-verify.sh` (`adb install`, `am start -W`, `ps -A`, `dumpsys package`) | Installed `phone-agent-debug.apk` then `notes-debug.apk`. Both launched `Status: ok` (`LaunchState: COLD`). Observed distinct Linux processes & UIDs: `com.paos.phoneagent` (`PID 2435`, `appId=10219`, `u0_a219`) and `com.paos.notes` (`PID 2658`, `appId=10220`, `u0_a220`). |
| **B** | Phone Agent discovers Notes APP and reads real capability manifest (`app/describe`, `tools/list`) | **PASS** | `am instrument -w -e class com.paos.phoneagent.PhoneAgentE2eBinderTest com.paos.phoneagent.test/...` | `AndroidPackageEndpointDiscovery` discovered `com.paos.notes/.agent.NotesAgentService`, verified certificate SHA-256, bound via explicit `ComponentName`, and retrieved `appId=paos.notes`, `appVersion=0.1.0`, `supportedProtocolVersions=[0.1]`, tools `notes.create`, `notes.list`, `notes.get` (`OK (2 tests)` in `0.555s`). |
| **C** | After user authorization, Phone Agent invokes `notes.create` and Notes APP visibly shows the created note | **PASS** | `PhoneAgentLifecycleE2eTest#createPersistentMarkerNoteOverBinder`, `am start com.paos.notes/.ui.MainActivity`, `uiautomator dump` | After granting `notes.write`, `notes.create` succeeded over real Binder IPC (`OK (1 test)` in `0.073s`). Launching Notes APP and inspecting `uiautomator dump /sdcard/notes_ui.xml` confirmed `[OK] Notes APP Compose UI displays 'PAOS_Restart_Marker_Note' created by Phone Agent!`. |
| **D** | Manually created note in Notes APP is queryable by Phone Agent via `notes.list` and `notes.get` | **PASS** | `NotesManualFlowTest#createManualNoteInPersistentDatabase` followed by `PhoneAgentLifecycleE2eTest#verifyExpectedNoteVisibleOverBinderAfterRestart` | Created `"Manual_User_Note"` via `NotesApplication.repository.createNoteManual(...)` (shared business logic & Room DB). Phone Agent discovered the note via `notes.list` (without leaking body in summary) and fetched full content via `notes.get` (`OK (1 test)` in `0.072s`). |
| **E** | Data persists after both APP processes are terminated and restarted | **PASS** | `adb shell am force-stop com.paos.notes && adb shell am force-stop com.paos.phoneagent` followed by `verifyExpectedNoteVisibleOverBinderAfterRestart` | Verified `ps -A | grep com.paos` returned zero running processes after `force-stop`. Re-running `PhoneAgentLifecycleE2eTest` successfully retrieved both `"PAOS_Restart_Marker_Note"` and `"Manual_User_Note"` from Room SQLite (`paos_notes.db`) over fresh Binder rebind. |
| **F** | Invalid args, unknown tool, unauthorized call, post-revocation call, and unsupported protocol version are rejected with zero DB mutation | **PASS** | `PhoneAgentE2eBinderTest#endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder` + `PhoneGatewayTest` | Verified over real Binder IPC: default-deny `PERMISSION_DENIED`, `limit=500` -> `INVALID_ARGUMENTS`, `notes.delete_all` -> `TOOL_NOT_FOUND`, `protocolVersion=9.9` -> `UNSUPPORTED_PROTOCOL_VERSION`, post-`revokeAll` -> `PERMISSION_DENIED`. Verified `NotesRoomTransactionTest` (`OK (1 test)` in `0.115s`) and `PhoneGatewayTest` confirmed zero state mutation on rejected writes. |
| **G** | Differently signed caller cannot invoke `NotesAgentService` | **PASS** | `UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToNotesService` + `PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery` | Installed `untrusted-caller-debug.apk` signed with separate keystore (`4986adae...`). Direct `bindService` to `com.paos.notes/.agent.NotesAgentService` threw `SecurityException` (`OK (1 test)` in `0.005s`). Additionally, Phone Agent discovery rejected `com.paos.untrusted.caller`'s decoy `AAP_SERVICE` into `rejectedEndpoints` (`OK (1 test)` in `0.144s`). |
| **H** | Duplicate idempotent write replays original output without duplicates; conflicting arguments rejected | **PASS** | `NotesRoomTransactionTest` + `PhoneAgentE2eBinderTest` (real Room `@Transaction` + real Binder IPC) | Repeated `notes.create` with identical `idempotencyKey` and reordered JSON keys returned `replayed=true` with identical `noteId` and `totalCount == countBefore + 1`. Reusing the same `idempotencyKey` with a modified title returned `-32005` (`IDEMPOTENCY_CONFLICT`) with zero extra rows. |
| **I** | Missing/uninstalled/killed Notes APP or dead Binder does not crash Gateway and returns clear errors; recovers on reinstall | **PASS** | `adb uninstall com.paos.notes` -> `missingNotesAppReturnsAppUnavailableWithoutCrash` -> `adb install notes-debug.apk` -> `PhoneAgentE2eBinderTest` | With `com.paos.notes` uninstalled, `rescanApps()` returned 0 apps and `callTool` returned `APP_UNAVAILABLE` without crashing (`OK (1 test)` in `0.056s`). After `am force-stop com.paos.notes` and after reinstall, Gateway cleanly re-bound and re-discovered `paos.notes` (`OK (1 test)` in `0.529s`). |
| **J** | Protocol core and conformance vectors run independently of Android (pure JVM) | **PASS** | `./scripts/test.sh --jvm-only` (`./gradlew :android:protocol-core:test`) | Pure Kotlin/JVM module `:android:protocol-core` has zero Android dependencies; all 19 vectors in `tests/conformance/aap-v0.1-vectors.json`, 64 KiB payload ceiling, timeout/unavailable handling, and strict JSON integer validation passed (`BUILD SUCCESSFUL`). |
| **K** | `InMemoryAapTransport` and real `BinderAapTransport` pass the exact same conformance vectors | **PASS** | `:android:protocol-core:test` (In-Memory) + `PhoneAgentE2eBinderTest#conformanceVectorsMatchOverRealBinderTransport` (Binder) | Both transports executed all 19 test vectors (`CV-01` through `CV-19`) from the exact shared `tests/conformance/aap-v0.1-vectors.json` file with 0 failures (`OK (2 tests)` in `0.555s`). |
| **L** | Neither APK requires Root, Accessibility Service, or `QUERY_ALL_PACKAGES` | **PASS** | `aapt2 dump permissions phone-agent-debug.apk` & `aapt2 dump permissions notes-debug.apk` | `com.paos.phoneagent` declares only `com.paos.permission.BIND_AGENT_APP` (`signature`) + AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`. `com.paos.notes` declares zero dangerous or special permissions. Neither requests `QUERY_ALL_PACKAGES`, `BIND_ACCESSIBILITY_SERVICE`, `INTERNET`, or Root. |

### Additional Security & Privacy Evidence

- **Logcat Privacy Check** (`./scripts/e2e-verify.sh`): Checked full `adb logcat -d` dump after running all cross-process E2E tests — `[OK] Zero private note content bodies found in Logcat.`
- **Call History Redaction** (`PhoneGatewayTest`): Verified `notes.create` `content` argument is stored as `content=<redacted:N chars>` in local Gateway history.
- **Environment Isolation** (`./scripts/doctor.sh`): Verified all JDK, Android SDK, Gradle, AVD, and signing keystores live strictly inside `.dev-env/` (`9.9 GiB`), `~/.gradle` does not exist, and no keystores or secrets are tracked in Git.

---

## 3. Executed Verification Commands Summary

```bash
# 1. Isolated macOS environment setup & diagnostics
./scripts/bootstrap.sh --accept-licenses
./scripts/doctor.sh

# 2. Pure-JVM conformance tests & Android module unit tests
./scripts/test.sh --jvm-only

# 3. APK assembly & signature/permission verification
./scripts/build.sh

# 4. Full automated emulator E2E verification (Criteria A–I, K, privacy)
./scripts/e2e-verify.sh
```

Full execution logs are preserved locally in `.dev-env/logs/` (gitignored):
- Bootstrap logs: `.dev-env/logs/bootstrap-*.log`
- E2E verification log: `.dev-env/logs/e2e-verify-20261130-191706.log`

---

## 4. Known Limitations & Out-of-Scope Items (Intentional for Phase 0)

1. **No LLM / Chat Runtime**: Phase 0 intentionally uses a manual capability & tool debug console in Phone Agent; no cloud or local LLM is integrated yet.
2. **No Remote Desktop / Network Transport**: Only local `InMemoryAapTransport` and `BinderAapTransport` are implemented; neither APK requests `INTERNET`.
3. **Notes Feature Scope**: No note editing, deletion, rich text, tags, attachments, or cloud sync (per Phase 0 spec).
4. **No Automated Same-Signed Sibling APK Test**: While `AgentAapService` explicitly enforces `packagesForUid == [com.paos.phoneagent]` in code (preventing arbitrary same-signed sibling apps from bypassing Gateway), Phase 0 instrumented tests verified the *differently signed* caller (`com.paos.untrusted.caller`) on-device; adding a dedicated same-signed sibling negative test APK is recommended for Phase 1.
5. **macOS Gradle VFS Watcher**: `org.gradle.vfs.watch=false` is configured in `gradle.properties` to avoid Gradle 8.9 FSEvents daemon stalls on macOS 27.2.1.
6. **ADB Host Keypair**: `adb` creates `~/.android/adbkey{,.pub}` (2.4 KiB) to avoid breaking existing user USB device authorizations.

---

## 5. Recommendations for Entering Phase 1

1. **Keep `Notes` Unchanged While Adding LLM Harness**: Wire the Phase 1 LLM orchestrator strictly to `PhoneGateway` (`apps`, `callTool`, `permissionStore`), adding an interactive human-approval sheet for `SideEffect.WRITE` / `SideEffect.DESTRUCTIVE` tools.
2. **Add a Second First-Party APP (`paos.tasks` or `paos.calendar`)**: Implement it using only `:android:agent-sdk` to prove zero-change Gateway extensibility in practice.
3. **Add Same-Signed Sibling Security Test**: Build a tiny same-signed non-Gateway test APK to continuously regression-test the `packagesForUid == [com.paos.phoneagent]` guard in `AgentAapService`.
4. **Add Idempotency TTL / Compaction**: Add an optional retention window (e.g. 30 days) for `idempotency_records` in Room once write volume grows.
5. **Preserve Conformance-First Discipline**: Before introducing `HttpsAapTransport` or an MCP Adapter in Phase 2, require every new transport to pass `tests/conformance/aap-v0.1-vectors.json` unchanged.
