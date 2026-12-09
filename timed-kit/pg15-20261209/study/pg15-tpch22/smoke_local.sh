#!/usr/bin/env bash
# The laptop rehearsal (never a result): run it as  ~/repos/tae898/humem-ops/scripts/build-slot.sh bash smoke_local.sh   (slot 0-3)
# JVM on cores 0-1 (it sees two processors, as on a lane), PostgreSQL container on cores 2-3, scale 0.01 (data of duckdb dbgen), two rounds, output on disk.
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
export PG22_LOCAL=1 PG13_HEAP=2g HUMEM_HOST_CPUS=2,3
export PG13_OUT_ROOT="${PG13_OUT_ROOT:-/home/tk/build-scratch/pg15-tpch22-smoke}"
export PG13_TPCH_DIR="${PG13_TPCH_DIR:-/home/tk/build-scratch/pg15-tpch-data}"
export PG22_LOCAL_JAR="${PG22_LOCAL_JAR:-/home/tk/engine-builds-laptop/pg15/b16ee4ce0a51c6b7fc1a2b948f846af284b55556/arcadedb-engine-26.12.1-SNAPSHOT.jar}"
export PG13_TPCH_SF="${PG13_TPCH_SF:-0.01}"
mkdir -p "$PG13_OUT_ROOT"
rc=0
OUT="${OUT:-pg15t-smoke}" taskset -c 0,1 bash "$KIT/run_ab.sh" >"$PG13_OUT_ROOT/${OUT:-pg15t-smoke}.stdout" 2>&1 || rc=$?
echo "run_ab rc=$rc"
tail -n 80 "$PG13_OUT_ROOT/${OUT:-pg15t-smoke}.stdout"
