#!/usr/bin/env bash
# The laptop rehearsal of study/pg15-core (never a result), kept at the kit root so that the core folder stays the head6 folder:
#   ~/repos/tae898/humem-ops/scripts/build-slot.sh bash smoke_core_local.sh
# JVM on the first two cores of the build slot, the PostgreSQL container on the last two (PG14_LOCAL_PG_CPUS), tiny caps, output on disk.
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
mapfile -t CORES < <(taskset -pc $$ | sed 's/.*: //' | tr ',' '\n' | awk -F- 'NF==2{for(i=$1;i<=$2;i++)print i; next}{print}')
[ "${#CORES[@]}" = 4 ] || { echo "expected a 4-core build slot, got ${CORES[*]}" >&2; exit 2; }
export PG14_LOCAL=1
export PG14_LOCAL_JAR="${PG14_LOCAL_JAR:-/home/tk/engine-builds-laptop/pg15/b16ee4ce0a51c6b7fc1a2b948f846af284b55556/arcadedb-engine-26.12.1-SNAPSHOT.jar}"
export PG14_LOCAL_PG_IMAGE="${PG14_LOCAL_PG_IMAGE:-postgres@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328}"
export PG14_LOCAL_PG_CPUS="${CORES[2]},${CORES[3]}"
export PG13_OUT_ROOT="${PG13_OUT_ROOT:-/home/tk/build-scratch/pg15-core-smoke}"
export OUT="${OUT:-pg14-smoke}"
mkdir -p "$PG13_OUT_ROOT"
cd "$KIT/study/pg15-core"
rc=0
taskset -c "${CORES[0]},${CORES[1]}" bash ./run_ab.sh >"$PG13_OUT_ROOT/$OUT.stdout" 2>&1 || rc=$?
echo "run_ab rc=$rc"
tail -n 40 "$PG13_OUT_ROOT/$OUT.stdout"
