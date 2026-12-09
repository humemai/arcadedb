#!/usr/bin/env bash
# Phase 7 steps. Nothing calls a model except `smoke` and `run` (ANTHROPIC_API_KEY in the environment of that one command, never printed).
# Heavy steps under cores 0-3: `taskset -c 0-3 nice -n 10 bash phase7.sh ...` (or scripts/build-slot.sh).
#   phase7.sh build | freeze | gold | refcheck | dry | smoke MODEL | estimate | run MODEL ARM [--dry-run] | table
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"
step=$1; shift || true
RUN=${PHASE7_RUN:-$HOME/build-scratch/pg-llm-arm/runs/phase7}
PYW=(uv run --no-project --python 3.13 --with jpype1==1.6.0 --with pyyaml --with anthropic==2.12.0 --with "psycopg[binary]" python)
case "$step" in
  build)    "${PYW[@]}" phase7.py build --run "$RUN" ;;
  freeze)   "${PYW[@]}" phase7.py freeze ;;
  gold)     "${PYW[@]}" phase7.py gold --run "$RUN" ;;
  refcheck) "${PYW[@]}" phase7.py refcheck --run "$RUN" ;;
  dry)      "${PYW[@]}" phase7_run.py dry --run "$RUN" --workers 2 ;;
  smoke)    "${PYW[@]}" phase7_run.py smoke --run "$RUN" --model "$1" ;;
  estimate) "${PYW[@]}" phase7_run.py estimate --run "$RUN" ;;
  run)      "${PYW[@]}" phase7_run.py run --run "$RUN" --model "$1" --arm "$2" "${@:3}" ;;
  table)    "${PYW[@]}" phase7_run.py table --run "$RUN" ;;
  *) echo "unknown step $step" >&2; exit 2 ;;
esac
