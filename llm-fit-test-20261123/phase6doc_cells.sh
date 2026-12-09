#!/usr/bin/env bash
# Phase 6 amendment 7.3: the two cells of the arm sql_doc (Haiku, then Sonnet), after the six main cells. Refuses to start while phase6_cells_hs.sh (or any
# phase6.py run) is alive: only one driver may run at a time. Start: ANTHROPIC_API_KEY="<your key>" taskset -c 0-3 nice -n 10 bash phase6doc_cells.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
: "${ANTHROPIC_API_KEY:?the key is read from the environment of this command}"
me=$$
# Match by argv, not by text: argv[0] is bash or python (a shell that merely holds this text in its -c string does not count).
for d in /proc/[0-9]*; do
  pid=${d#/proc/}
  [ "$pid" = "$me" ] && continue
  mapfile -d '' -t av < "$d/cmdline" 2>/dev/null || continue
  [ "${#av[@]}" -ge 2 ] || continue
  a0=${av[0]##*/}
  hit=""
  case "$a0" in
    bash|sh) case "${av[1]##*/}" in phase6_cells_hs.sh|phase6_cells.sh|phase6doc_cells.sh|phase6doc.sh|phase6.sh) hit=1 ;; esac ;;
    python*) case "${av[1]##*/}" in phase6.py|phase6doc.py) [ "${av[2]:-}" = run ] && hit=1 ;; esac ;;
  esac
  if [ -n "$hit" ]; then echo "refuse: another phase 6 driver or cell is running (pid $pid: ${av[*]:0:4})" >&2; exit 3; fi
done
for model in claude-haiku-5-5 claude-sonnet-5-5; do
  bash "$HERE/phase6doc.sh" run "$model" --workers "${WORKERS:-3}"
  bash "$HERE/phase6doc.sh" cell-check "$model"
done
echo "phase 6 amendment 7.3: both sql_doc cells done"
