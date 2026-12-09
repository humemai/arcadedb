#!/usr/bin/env bash
# The laptop rehearsal (never a result): ~/repos/tae898/humem-ops/scripts/build-slot.sh bash smoke_local.sh   (slot 0-3). JVM on cores 0-1, PostgreSQL container on 2-3.
# Labels pg13-smoke (reference and timed chain at the caps of run_ab.sh: 100,000 line items, 2,000 persons, 2 rounds).
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
export PG15_LOCAL=1 PG13_HEAP=2g
# the four cores of the build slot we run in (0-3 or 12-15): the first two for the JVM and Python, the last two for the PostgreSQL container
mapfile -t CORES < <(taskset -pc $$ | sed 's/.*: //' | tr ',' '\n' | awk -F- 'NF==2{for(i=$1;i<=$2;i++)print i; next}{print}')
[ "${#CORES[@]}" = 4 ] || { echo "expected a 4-core build slot, got ${CORES[*]}" >&2; exit 2; }
export HUMEM_HOST_CPUS="${CORES[2]},${CORES[3]}"
export PG13_OUT_ROOT="${PG13_OUT_ROOT:-/home/tk/build-scratch/pg15-pairs-smoke}"
export PG15_LOCAL_JAR="${PG15_LOCAL_JAR:-/home/tk/engine-builds-laptop/pg15/b16ee4ce0a51c6b7fc1a2b948f846af284b55556/arcadedb-engine-26.12.1-SNAPSHOT.jar}"
mkdir -p "$PG13_OUT_ROOT"
rc=0
OUT=pg13-smoke taskset -c "${CORES[0]},${CORES[1]}" bash "$KIT/run_ab.sh" >"$PG13_OUT_ROOT/smoke.stdout" 2>&1 || rc=$?
echo "run_ab rc=$rc"
tail -n 60 "$PG13_OUT_ROOT/smoke.stdout"
