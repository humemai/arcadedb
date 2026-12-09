#!/usr/bin/env bash
# Phase 6 full run without Opus (owner, 2026-12-09: Opus too expensive; amendment 7.1): Haiku, then Sonnet; per model pg, sql_script, cypher; each cell guarded by the ledger and checked after.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
: "${ANTHROPIC_API_KEY:?the key is read from the environment of this command}"
for model in claude-haiku-5-5 claude-sonnet-5-5; do
  for arm in pg sql_script cypher; do
    bash "$HERE/phase6.sh" run "$model" "$arm" --workers "${WORKERS:-3}"
    bash "$HERE/phase6.sh" cell-check "$model" "$arm"
  done
done
echo "phase 6: all six cells done (Opus dropped, amendment 7.1)"
