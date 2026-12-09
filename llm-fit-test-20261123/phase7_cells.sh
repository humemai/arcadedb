#!/usr/bin/env bash
# Phase 7 full run driver: Haiku then Sonnet, per model the four arms one after the other (pg, sql, sql_doc, cypher).
# Refuses to start while another phase 7 driver holds the lock. Needs ANTHROPIC_API_KEY in the environment of this command only.
#   ANTHROPIC_API_KEY="<your key>" taskset -c 0-3 nice -n 10 bash phase7_cells.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
: "${ANTHROPIC_API_KEY:?the key is read from the environment of this command}"
# One driver at a time: a lock file, not a process scan (a scan matched the calling shell, whose command line names this script).
mkdir -p "$HOME/build-scratch/pg-llm-arm/runs/phase7"
exec 9> "$HOME/build-scratch/pg-llm-arm/runs/phase7/driver.lock"
if ! flock -n 9; then
  echo "refuse: another phase 7 driver holds the lock" >&2
  exit 3
fi
for model in claude-haiku-5-5 claude-sonnet-5-5; do
  for arm in pg sql sql_doc cypher; do
    bash "$HERE/phase7.sh" run "$model" "$arm" --workers "${WORKERS:-3}"
  done
done
bash "$HERE/phase7.sh" table
echo "phase 7: all eight cells done"
