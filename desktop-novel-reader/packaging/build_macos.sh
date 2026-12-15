#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$PROJECT_DIR"

uv sync --python 3.12
uv run pyinstaller --noconfirm --clean packaging/novel_reader.spec

echo "Build complete: $PROJECT_DIR/dist/NovelReader.app"
