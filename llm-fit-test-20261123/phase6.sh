#!/usr/bin/env bash
# Phase 6 driver. Nothing calls a model except `run`, which needs ANTHROPIC_API_KEY in the environment of that one command (never printed, never written).
# Run it under cores 0-3: `taskset -c 0-3 nice -n 10 bash phase6.sh ...` (or through humem-ops scripts/build-slot.sh). Never cores 4-11.
#   phase6.sh base | goldcheck | dry | estimate | run MODEL ARM [--dry-run] [--tasks T1,T2] [--workers N] | cell-check MODEL ARM | table
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"
step=$1; shift || true
RUN=${PHASE6_RUN:-$HOME/build-scratch/pg-llm-arm/runs/phase6}
JARS=${PHASE6_JARS:-$HOME/build-scratch/pg-llm-arm/art-p6-b16ee4ce0a/jars}
export PGARM5_LEDGER="$HERE/ledger6.json"
PYW=(uv run --no-project --python 3.13 --with jpype1==1.6.0 --with pyyaml --with anthropic==2.12.0 --with duckdb==1.5.6 python)
mkdir -p "$RUN"
case "$step" in
  base)      "${PYW[@]}" phase5.py base --run "$RUN" --jars "$JARS" --cpus 0-3 ;;
  goldcheck) "${PYW[@]}" phase5.py goldcheck --run "$RUN" --cpus 0-3  ;;
  dry)       "${PYW[@]}" phase5.py dry --run "$RUN" --arms pg,sql,cypher --cpus 0-3 ; "${PYW[@]}" phase5s.py dry --run "$RUN" --cpus 0-3 ;;
  estimate)  "${PYW[@]}" phase6.py estimate --run "$RUN" ;;
  run)       "${PYW[@]}" phase6.py run --run "$RUN" --model "$1" --arm "$2" "${@:3}" ;;
  cell-check) "${PYW[@]}" phase6.py cell-check --run "$RUN" --model "$1" --arm "$2" ;;
  table)     "${PYW[@]}" phase6.py table --run "$RUN" ;;
  *) echo "unknown step $step" >&2; exit 2 ;;
esac
