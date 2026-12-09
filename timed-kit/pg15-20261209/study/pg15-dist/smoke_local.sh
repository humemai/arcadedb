#!/usr/bin/env bash
# The laptop rehearsal of pg15-dist at the smallest scale (PG14_LOCAL=1: never a result):  bash smoke_local.sh pg15d-smoke|pg15d-ref|pg15d-main|pg15d-extra
# Run it as:  ~/repos/tae898/humem-ops/scripts/build-slot.sh bash smoke_local.sh pg15d-smoke   (the slot pins cores 0-3 or 12-15; inside it the JVM and Python take two
# of them, the PostgreSQL container the other two with --cpuset-cpus; never cores 4-11). The jar is the laptop build of the commit (PG14_LOCAL_JAR).
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
LABEL="${1:-pg15d-smoke}"
allowed="$(sed -n 's/^Cpus_allowed_list:[[:space:]]*//p' /proc/self/status)"
case "$allowed" in
0-3) JVM=0,1; PGC=2,3 ;;
12-15) JVM=12,13; PGC=14,15 ;;
*) echo "not in a build slot (Cpus_allowed_list=$allowed): run through build-slot.sh" >&2; exit 2 ;;
esac
export PG14_LOCAL=1
export PG14_LOCAL_JAR="${PG14_LOCAL_JAR:-$HOME/engine-builds-laptop/pg15/b16ee4ce0a51c6b7fc1a2b948f846af284b55556/arcadedb-engine-26.12.1-SNAPSHOT.jar}"
export PG14_LOCAL_PG_CPUS="$PGC"
export PG15D_TINY=1
export PG13_OUT_ROOT="${PG13_OUT_ROOT:-/home/tk/build-scratch/pg15d-smoke}"
export OUT="$LABEL"
mkdir -p "$PG13_OUT_ROOT"
cd "$KIT"
rc=0
nice -n 10 taskset -c "$JVM" bash ./run_ab.sh >"$PG13_OUT_ROOT/$LABEL.stdout" 2>&1 || rc=$?
echo "run_ab rc=$rc"
tail -n 80 "$PG13_OUT_ROOT/$LABEL.stdout"
exit 0
