#!/usr/bin/env bash
# Laptop run at scale factor 1 of the reference and the parity phases only (never timed, never a result): the parity table of the report.
# Run as  ~/repos/tae898/humem-ops/scripts/build-slot.sh bash sf1_parity_local.sh
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
export PG22_LOCAL=1 PG13_HEAP=4g HUMEM_HOST_CPUS=2,3 PG22_QUERY_TIMEOUT=600
export PG13_OUT_ROOT=/home/tk/build-scratch/pg15-tpch22-sf1 PG13_TPCH_DIR=/home/tk/build-scratch/pg15-tpch-data PG13_TPCH_SF=1
export PG22_LOCAL_JAR=/home/tk/engine-builds-laptop/pg15/b16ee4ce0a51c6b7fc1a2b948f846af284b55556/arcadedb-engine-26.12.1-SNAPSHOT.jar
mkdir -p "$PG13_OUT_ROOT"
LABELS=("$@"); [ "${#LABELS[@]}" -gt 0 ] || LABELS=(pg15t-ref pg15t-parity)
for L in "${LABELS[@]}"; do
    rc=0
    OUT=$L taskset -c 0,1 bash "$KIT/run_ab.sh" >"$PG13_OUT_ROOT/$L.stdout" 2>&1 || rc=$?
    echo "$L rc=$rc"
done
