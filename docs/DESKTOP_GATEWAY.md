# PAOS Mac Desktop Gateway & CLI (`v0.4.0`)

## 1. Overview

The **Desktop Gateway** (`:desktop-gateway`) and **Mac CLI** (`:desktop-cli`) are pure Kotlin/JVM modules reusing the exact same `:android:protocol-core`, `:android:agent-core`, `:network-core`, and `:transport-https` code as Android.

- No global installation required.
- No LLM / model API integration in Mac CLI (Phase 3 MVP scope).
- No system-level background daemon (`launchd`); explicitly started and stopped by the user.
- No arbitrary shell execution, code execution, or arbitrary filesystem access.

## 2. Isolated Storage Layout (`$PAOS_ENV_ROOT/desktop`)

All Desktop Gateway state, keys, pairing metadata, synthetic demo files, and metadata-only logs live strictly inside `$PAOS_ENV_ROOT/desktop` (excluded from Git via `.gitignore`):

```text
$PAOS_ENV_ROOT/desktop/
├── identity/
│   ├── device-identity.json   (0600)
│   ├── device-keystore.p12    (0600, random 256-bit passphrase)
│   ├── keystore.pass          (0600)
│   └── device-cert.pem        (0644, public cert only)
├── pairing/
│   ├── trusted-devices.json   (0600, hot-reloaded on change)
│   └── device-permissions.json (0600, hot-reloaded on change)
├── demo-data/
│   ├── project-plan.md        (synthetic whitelisted demo doc)
│   ├── release-checklist.md   (synthetic whitelisted demo doc)
│   └── architecture-notes.md  (synthetic whitelisted demo doc)
├── logs/
│   └── desktop-gateway.log    (metadata only; never logs private args)
├── gateway-state.json         (0600, active PID & endpoint)
└── gateway.pid
```

## 3. Built-In Capability Provider (`paos.desktop`)

Desktop Gateway registers one restricted first-party capability provider: `paos.desktop` (`PAOS Desktop`, `v0.1.0`). All Phase 3 tools are strictly **`READ_ONLY`**:

| Tool | Side Effect | Data Classification | Required Permission | Security Boundaries |
| --- | --- | --- | --- | --- |
| `desktop.status` | `READ_ONLY` | `metadata` | `desktop.status.read` | Minimal status (`deviceId`, `deviceName`, `gatewayVersion`, `status`, `demoDocCount`, `uptimeSeconds`). Exposes zero env vars, credentials, or host system config. |
| `desktop.demo.list` | `READ_ONLY` | `private_content` | `desktop.demo.read` | Lists only the 3 whitelisted synthetic documents in `demo-data/`. |
| `desktop.demo.get` | `READ_ONLY` | `private_content` | `desktop.demo.read` | Accepts only whitelisted `docId` matching `^[a-z0-9][a-z0-9-]{0,47}$`. Enforces canonical `toRealPath()` containment inside `demo-data/` and rejects `..` traversal, unknown IDs, and symbolic links (`Files.isSymbolicLink`). |

## 4. Bind Policy

- Defaults strictly to `--bind 127.0.0.1 --port 8443`.
- Never binds `0.0.0.0` implicitly. For physical Wi-Fi LAN use with a real Android phone, pass your Mac's explicit LAN IP (e.g., `./scripts/desktop.sh start --bind 192.168.1.20 --port 8443`).
- Does not modify macOS firewall settings or enable UPnP.

## 5. Usage (`./scripts/desktop.sh` & Mac CLI)

```bash
# Build distribution (also built automatically on first desktop.sh call or ./scripts/build.sh)
./scripts/build.sh

# Gateway lifecycle
./scripts/desktop.sh start --bind 127.0.0.1 --port 8443
./scripts/desktop.sh status
./scripts/desktop.sh stop

# Show Mac identity & public Pairing Bundle JSON (never contains private key)
./scripts/desktop.sh cli identity show --endpoint https://192.168.1.20:8443

# Device pairing & revocation (requires explicit SHA-256 fingerprint confirmation)
./scripts/desktop.sh cli devices pair --bundle-file /path/to/phone_bundle.json --confirm-fingerprint <phone-sha256>
./scripts/desktop.sh cli devices list
./scripts/desktop.sh cli devices revoke --device <phone-device-id>

# Grant Phone access to Mac demo tools & cross-device data egress (Layers 2 & 3)
./scripts/desktop.sh cli devices grant --device <phone-device-id> --app paos.desktop --tool desktop.status --egress metadata
./scripts/desktop.sh cli devices grant --device <phone-device-id> --app paos.desktop --tool desktop.demo.list --egress private_content
./scripts/desktop.sh cli devices grant --device <phone-device-id> --app paos.desktop --tool desktop.demo.get --egress private_content

# Discover & invoke tools on paired Android Phone
./scripts/desktop.sh cli apps list --device <phone-device-id>
./scripts/desktop.sh cli tools list --device <phone-device-id> --app paos.notes
./scripts/desktop.sh cli tools list --device <phone-device-id> --app paos.todo
./scripts/desktop.sh cli call --device <phone-device-id> --app paos.notes --tool notes.list --args '{"limit":10}'
./scripts/desktop.sh cli call --device <phone-device-id> --app paos.todo --tool todo.create --args '{"title":"Demo Task","priority":"high"}' --op-id my-op-001 --write
```
