#!/usr/bin/env bash
# The laptop rehearsal (never a result):  bash smoke_local.sh   run it as:  ~/repos/tae898/humem-ops/scripts/build-slot.sh bash smoke_local.sh
# JVM on cores 0-1 (it sees two processors, as on a lane), PostgreSQL container on cores 2-3 (--cpuset-cpus inside 0-3), tiny caps, output under PG13_OUT_ROOT (disk).
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
export PG15A_LOCAL=1 PG15A_CALLS="${PG15A_CALLS:-6}" PG15A_ROUNDS="${PG15A_ROUNDS:-1}" PG15A_MEM_PASSES=2 PG13_HEAP=2g
export HUMEM_HOST_CPUS=2,3 PG13_OUT_ROOT="${PG13_OUT_ROOT:-/home/tk/build-scratch/pg15-agent-smoke}"
export PG15A_LOCAL_JAR="${PG15A_LOCAL_JAR:-/home/tk/engine-builds-laptop/pg15/b16ee4ce0a51c6b7fc1a2b948f846af284b55556/arcadedb-engine-26.12.1-SNAPSHOT.jar}"
mkdir -p "$PG13_OUT_ROOT"
rc=0
OUT=pg15a-smoke taskset -c 0,1 bash "$KIT/run_ab.sh" >"$PG13_OUT_ROOT/smoke.stdout" 2>&1 || rc=$?
echo "run_ab rc=$rc"
tail -n 80 "$PG13_OUT_ROOT/smoke.stdout"
