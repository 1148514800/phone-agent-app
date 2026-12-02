#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=scripts/env.sh
source "$ROOT_DIR/scripts/env.sh"

CLI_BIN="$ROOT_DIR/desktop-cli/build/install/desktop-cli/bin/desktop-cli"
DESKTOP_DIR="$PAOS_ENV_ROOT/desktop"
mkdir -p "$DESKTOP_DIR/logs"

ensure_cli_dist() {
    if [[ ! -x "$CLI_BIN" ]]; then
        echo "[desktop.sh] Building desktop-cli distribution..."
        (cd "$ROOT_DIR" && ./gradlew :desktop-cli:installDist --quiet)
    fi
}

cmd="${1:-help}"
shift || true

case "$cmd" in
    start)
        ensure_cli_dist
        if "$CLI_BIN" gateway status >/dev/null 2>&1; then
            "$CLI_BIN" gateway status
            exit 0
        fi
        nohup "$CLI_BIN" gateway start "$@" >>"$DESKTOP_DIR/logs/desktop-gateway.log" 2>&1 &
        bg_pid=$!
        for _ in $(seq 1 30); do
            if "$CLI_BIN" gateway status >/dev/null 2>&1; then
                "$CLI_BIN" gateway status
                exit 0
            fi
            if ! kill -0 "$bg_pid" 2>/dev/null; then
                echo "[desktop.sh] Desktop Gateway exited prematurely. Check $DESKTOP_DIR/logs/desktop-gateway.log" >&2
                exit 1
            fi
            sleep 0.2
        done
        echo "[desktop.sh] Timed out waiting for Desktop Gateway to start." >&2
        exit 1
        ;;
    stop)
        ensure_cli_dist
        "$CLI_BIN" gateway stop
        ;;
    status)
        ensure_cli_dist
        "$CLI_BIN" gateway status
        ;;
    cli)
        ensure_cli_dist
        "$CLI_BIN" "$@"
        ;;
    *)
        echo "Usage: ./scripts/desktop.sh <start|stop|status|cli> [args...]"
        echo "  start [--bind 127.0.0.1] [--port 8443]   Start Mac Desktop Gateway (mTLS HTTPS)"
        echo "  stop                                      Stop Mac Desktop Gateway"
        echo "  status                                    Show Mac Desktop Gateway status"
        echo "  cli <paos-cli-args...>                    Run PAOS Mac CLI command"
        exit 0
        ;;
esac
