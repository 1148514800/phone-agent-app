#!/usr/bin/env bash
# Reproducible Real Cloud LLM Benchmark Entry Point (Phase 3.9.1).
# Reads PAOS_BENCH_BASE_URL, PAOS_BENCH_MODEL_ID, PAOS_BENCH_API_KEY from environment ONLY.
# Never logs or stores API keys. Exits cleanly reporting BLOCKED when credentials are not configured.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/env.sh
source "$SCRIPT_DIR/env.sh"

cd "$PAOS_PROJECT_ROOT"

if [ -z "${PAOS_BENCH_BASE_URL:-}" ] || [ -z "${PAOS_BENCH_MODEL_ID:-}" ] || [ -z "${PAOS_BENCH_API_KEY:-}" ]; then
  echo "=== PAOS Real Cloud LLM Benchmark: BLOCKED ==="
  echo "Required environment variables are not set:"
  echo "  PAOS_BENCH_BASE_URL   (e.g. https://api.openai.com/v1)"
  echo "  PAOS_BENCH_MODEL_ID   (e.g. gpt-4o-mini or deepseek-chat)"
  echo "  PAOS_BENCH_API_KEY    (provided at runtime, never committed or logged)"
  echo "Benchmark was NOT executed and NO results were fabricated."
  exit 2
fi

echo "=== Running PAOS Real Cloud LLM Benchmark (model=$PAOS_BENCH_MODEL_ID, baseUrl=$PAOS_BENCH_BASE_URL) ==="
./gradlew :android:model-openai-compatible:test \
  --tests "com.paos.model.openai.RealCloudLlmBenchmarkTest" \
  --rerun-tasks \
  --console=plain
