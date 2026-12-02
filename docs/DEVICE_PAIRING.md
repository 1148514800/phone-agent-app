# PAOS Secure Device Pairing & Trust Model (`v0.4.1`)

## 1. Cryptographic Trust Model

PAOS Phase 3 uses **standard Mutual TLS (mTLS over TLSv1.3 / TLSv1.2)** with **explicit out-of-band X.509 SHA-256 certificate pinning**:

- **Key Generation**:
  - **Android Phone** (`AndroidDeviceIdentityStore`): Generates an EC P-256 (`secp256r1`) keypair inside **`AndroidKeyStore`** (`PURPOSE_SIGN`, `DIGEST_NONE`/`DIGEST_SHA256`/`SHA384`/`SHA512`). The private key never leaves Android Keystore and cannot be exported.
  - **Mac Desktop** (`DeviceCertificateGenerator.loadOrCreateFileIdentity`): Generates an EC P-256 keypair stored in a PKCS#12 keystore under `$PAOS_ENV_ROOT/desktop/identity/` protected by a random 256-bit per-installation passphrase (zero default credentials) and POSIX `0700`/`0600` file permissions.
- **Self-Signed X.509 v3 Certificates**: Built with standard JCA APIs (`SHA256withECDSA`, `BasicConstraints CA=false`, `KeyUsage digitalSignature`, `EKU serverAuth + clientAuth`).
- **Strict Verification (`MutualTlsConfig`)**:
  - Zero trust-all TLS mode; zero global `HostnameVerifier` or global `SSLContext` overrides.
  - Server `X509TrustManager` verifies the client certificate's SHA-256 fingerprint AND exact DER bytes against live `DeviceTrustStore` on every handshake.
  - Client `X509TrustManager` and per-connection `HostnameVerifier` verify the server certificate's exact SHA-256 fingerprint AND DER bytes against the paired peer record (supporting LAN IP addresses without disabling verification).
- **Threat Boundaries**:
  - **Unpaired device / wrong cert / MITM cert**: Rejected during TLS handshake before any JSON-RPC bytes are processed.
  - **Forged `deviceId`**: Rejected with `DEVICE_IDENTITY_MISMATCH` (`-32011`).
  - **Certificate Rotation**: `DeviceTrustStore.pairPeer` refuses to silently overwrite an existing `deviceId` with a different `certSha256`; the old pairing must be explicitly revoked first (wiping all old permissions).
  - **Revocation & Cross-Process Atomic Storage (`v0.4.1`)**: `DeviceTrustStore.revoke(deviceId)` + `DevicePermissionStore.revokeAllForDevice(deviceId)` immediately invalidate future requests (`Connection: close` prevents stale keep-alive reuse) AND cancel pending undispatched remote write approvals inside `SecureToolExecutor`. Mac trust/permission files use cross-process `AtomicLockedFile` (`FileChannel.lock()` + `0600` temp file + `fsync` + `ATOMIC_MOVE`), and ephemeral online/offline status (`DeviceConnectionTelemetry`) is kept strictly in memory so status updates can never resurrect a revoked device. Per-device grants bind full 64-hex peer cert SHA-256, target app `grantScopeKey`, and live `toolDefinitionHash`, failing closed on corrupt files or persistence failures.
  - **Mac Private Key Storage Boundary**: On Mac, PKCS#12 + random passphrase files are protected by OS user-account isolation (`0600` permissions under `$PAOS_ENV_ROOT/desktop/identity/`). Anyone with full access to the user's macOS login account or root can read local user files; production hardening in future phases can migrate Mac private keys to macOS Keychain / Secure Enclave.

## 2. Three-Layer Authorization Model

1. **Layer 1 — Device Pairing**: Establishes mutual cryptographic identity (`DeviceTrustStore`). Grants **zero** app or data permissions by default.
2. **Layer 2 — Per-Device App & Tool Permissions**: Configured per paired peer (`DevicePermissionStore`). Local Phone Agent grants (`PermissionStore`) NEVER transfer to a paired Mac.
3. **Layer 3 — Cross-Device & Cloud Data Egress**:
   - Export of `metadata` or `private_content` to a paired device requires explicit cross-device egress authorization (separate per app and classification; `metadata` never auto-upgrades to `private_content`).
   - `sensitive` data is NEVER persistently auto-exported.
   - Data fetched by Phone Agent from Mac STILL passes through Phone Agent's independent `CloudEgressStore` before any cloud LLM upload.
   - **Non-Recallable Disclosure**: Revoking authorization blocks future transfers and clears affected local model context, but cannot recall data already transmitted to another device or cloud provider.

## 3. Step-by-Step Pairing Guide (Physical Android Phone + Mac on Same Wi-Fi LAN)

> **Important Distinction**: Automated CI/E2E verification runs between the dedicated PAOS Android Emulator and the real macOS Desktop Gateway via emulator host-loopback (`10.0.2.2`) and `adb forward` over real mTLS HTTPS. Follow the steps below for physical-device Wi-Fi LAN verification (Criterion O).

1. **Find your Mac's LAN IP** (e.g., `ipconfig getifaddr en0` -> `192.168.1.20`).
2. **Start Mac Desktop Gateway bound explicitly to that LAN IP**:
   ```bash
   ./scripts/desktop.sh start --bind 192.168.1.20 --port 8443
   ./scripts/desktop.sh cli identity show --endpoint https://192.168.1.20:8443
   ```
3. **Pair Mac on Android Phone**:
   - Open **PAOS Agent** -> **Devices** tab.
   - Tap **Pair Device**, paste the Mac Pairing Bundle JSON, tap **Verify Bundle**, compare the displayed **SHA-256 Fingerprint** visually against the Mac terminal, and tap **Confirm & Pair**.
4. **Enable Phone Gateway LAN Service & Share Phone Pairing Info**:
   - In the Phone **Devices** tab, confirm the displayed Phone Wi-Fi IP & port (e.g., `192.168.1.35:8443`) and toggle **Phone Gateway LAN Service (mTLS)** ON (it is OFF by default).
   - Tap **Pairing Info** -> **Copy JSON** and transfer the public JSON to your Mac (contains public certificate only; private key stays in Android Keystore).
5. **Pair Phone on Mac CLI & Grant Mac Tools**:
   ```bash
   ./scripts/desktop.sh cli devices pair --bundle-file /tmp/phone_bundle.json --confirm-fingerprint <phone-sha256>
   ./scripts/desktop.sh cli devices grant --device <phone-id> --app paos.desktop --tool desktop.status --egress metadata
   ./scripts/desktop.sh cli devices grant --device <phone-id> --app paos.desktop --tool desktop.demo.list --egress private_content
   ./scripts/desktop.sh cli devices grant --device <phone-device-id> --app paos.desktop --tool desktop.demo.get --egress private_content
   ```
6. **Grant Incoming Phone Permissions for Mac** (in Phone **Devices** tab):
   - Under the paired Mac card, toggle desired tools (e.g., `notes.list`, `notes.get`, `todo.list`, `todo.create`) and cross-device egress (`Metadata` / `Private Content`).
   - Run `./scripts/desktop.sh cli apps list --device <phone-id>` and `./scripts/desktop.sh cli call ... --write` (approve on Phone modal!).
7. **Turn Off When Done**: Toggle **Phone Gateway LAN Service** OFF in the Phone **Devices** tab and run `./scripts/desktop.sh stop` on Mac.
