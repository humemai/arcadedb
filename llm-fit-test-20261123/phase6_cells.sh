#!/usr/bin/env bash
# Phase 6 full run: Haiku, Sonnet, Opus; per model the arms pg, sql_script, cypher; each cell guarded by the ledger (cell stop at 1.25 x estimate, 20 USD phase cap) and checked after.
# The key is in the environment of THIS command only: ANTHROPIC_API_KEY="<your key>" setsid nohup taskset -c 0-3 nice -n 10 bash phase6_cells.sh > LOG 2>&1 &
# Stops at the first cell that ends early or is over its estimate (set -e): the log then says which, and the cell is reported incomplete.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
: "${ANTHROPIC_API_KEY:?the key is read from the environment of this command}"
for model in claude-haiku-5-5 claude-sonnet-5-5 claude-opus-5-5; do
  for arm in pg sql_script cypher; do
    bash "$HERE/phase6.sh" run "$model" "$arm" --workers "${WORKERS:-3}"
    bash "$HERE/phase6.sh" cell-check "$model" "$arm"
  done
done
echo "phase 6: all nine cells done"
