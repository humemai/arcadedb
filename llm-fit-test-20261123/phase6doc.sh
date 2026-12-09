#!/usr/bin/env bash
# Phase 6 amendment 7.3 driver for the extra arm sql_doc. Nothing calls a model except `run` (ANTHROPIC_API_KEY in the environment of that one command).
# Run under cores 0-3: `taskset -c 0-3 nice -n 10 bash phase6doc.sh ...`.   phase6doc.sh dry | estimate | run MODEL [--smoke|--dry-run|--tasks ..] | cell-check MODEL | table
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"
step=$1; shift || true
RUN=${PHASE6_RUN:-$HOME/build-scratch/pg-llm-arm/runs/phase6}
PYW=(uv run --no-project --python 3.13 --with jpype1==1.6.0 --with pyyaml --with anthropic==2.12.0 --with duckdb==1.5.6 python)
case "$step" in
  dry)        "${PYW[@]}" phase6doc.py dry --run "$RUN" --cpus 0-3 --workers 2 ;;
  estimate)   "${PYW[@]}" phase6doc.py estimate --run "$RUN" ;;
  run)        "${PYW[@]}" phase6doc.py run --run "$RUN" --model "$1" "${@:2}" ;;
  cell-check) "${PYW[@]}" phase6doc.py cell-check --run "$RUN" --model "$1" ;;
  table)      "${PYW[@]}" phase6doc.py table --run "$RUN" ;;
  *) echo "unknown step $step" >&2; exit 2 ;;
esac
