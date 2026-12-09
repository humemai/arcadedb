#!/usr/bin/env bash
# pg15 part 4 (agent-written statements and fixed shapes). The study folder the mini's Worker starts on a compare lane:  OUT=<label> bash ./run_ab.sh
# Labels: pg15a-smoke (a rehearsal at tiny caps, never a result), pg15a-ref (PostgreSQL reference), pg15a-main (the timed run).
# Exit: 0 read, 2 usage or placeholder or missing input, 4 a gate failed, 5 not confined to one compare lane's two cores, 6 an answer differed or a statement
# failed (a finding, the run is complete), 124 the time limit.  PG15A_LOCAL=1 is the laptop rehearsal: no lane check, no SHA pin check of the jar (never a result).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"
export PATH="$HOME/.local/bin:$PATH"
set -a
# shellcheck source=config.env
. "$HERE/config.env"
set +a
OUT="${OUT:-}"
case "$OUT" in
pg15a-smoke | pg15a-ref | pg15a-main) ;;
*)
    echo "OUT must be pg15a-smoke, pg15a-ref or pg15a-main (got '$OUT')" >&2
    exit 2
    ;;
esac
PHASE="${OUT#pg15a-}"
LOCAL="${PG15A_LOCAL:-0}"
if [ "$LOCAL" = 1 ]; then
    PG13_ENGINE_JAR="$PG15A_LOCAL_JAR"
    PG13_ENGINE_JAR_SHA256="$(sha256sum "$PG13_ENGINE_JAR" | cut -d' ' -f1)"
    PG13_HEAP="${PG15A_LOCAL_HEAP:-2g}"
    PG13_PG_IMAGE="${PG15A_LOCAL_PG_IMAGE:-$PG13_PG_IMAGE}"
    PG13_PG_PORT="${PG15A_LOCAL_PORT:-55482}"
    export PG13_ENGINE_JAR PG13_ENGINE_JAR_SHA256 PG13_HEAP PG13_PG_IMAGE PG13_PG_PORT
fi
OUT_ROOT="${PG13_OUT_ROOT:-$HERE}"
O="$OUT_ROOT/$OUT"
mkdir -p "$OUT_ROOT"
if [ "$LOCAL" != 1 ]; then
    if grep -v '^[[:space:]]*#' "$HERE/config.env" | grep -Eq '<[A-Za-z-]+>'; then
        echo "config.env still has a placeholder (PIN-ME)" >&2
        exit 2
    fi
    (cd "$HERE" && sha256sum --quiet -c SHA256SUMS) || { echo "the files differ from SHA256SUMS" >&2; exit 2; }
    allowed="$(sed -n 's/^Cpus_allowed_list:[[:space:]]*//p' /proc/self/status)"
    lane="${HUMEM_HOST_LANE:-}"
    cpus="${HUMEM_HOST_CPUS:-}"
    if [ -z "$cpus" ] || [ "$allowed" != "$cpus" ] || [ "$(nproc)" != 2 ] || [[ "$lane" != compare[123] ]]; then
        mkdir -p "$O"
        printf 'refused: Cpus_allowed_list=%s HUMEM_HOST_CPUS=%s HUMEM_HOST_LANE=%s nproc=%s\n' "$allowed" "$cpus" "$lane" "$(nproc)" | tee "$O/REFUSED.txt" >&2
        exit 5
    fi
    export PG15A_CALLS="${PG15A_CALLS:-200}" PG15A_ROUNDS="${PG15A_ROUNDS:-5}"
    if [ "$PHASE" = smoke ]; then export PG15A_CALLS=10 PG15A_ROUNDS=1; fi
fi
if [ -e "$O/raw" ]; then
    prev="$O/prev-$(date +%Y%m%d-%H%M%S)"
    mkdir -p "$prev"
    for item in raw ref arm env.txt log.txt analysis.txt parity.json db; do [ -e "$O/$item" ] && mv "$O/$item" "$prev/$item"; done
fi
mkdir -p "$O"
UVRUN=(uv run --no-project --python "$PG13_PYTHON" --with "arcadedb-jvm==$PG13_WHEEL_VERSION" --with pyarrow --with numpy --with pandas --with 'psycopg[binary]')
"${UVRUN[@]}" python -c 'import arcadedb, psycopg'
export UV_OFFLINE=1
{
    printf 'started %s\nhost %s\nlabel %s\nlocal %s\nnproc %s\n' "$(date -Is)" "$(hostname)" "$OUT" "$LOCAL" "$(nproc)"
    grep -E '^Cpus_allowed_list' /proc/self/status
    printf 'HUMEM_HOST_LANE=%s HUMEM_HOST_CPUS=%s\n' "${HUMEM_HOST_LANE:-}" "${HUMEM_HOST_CPUS:-}"
    printf 'engine_commit %s\nengine_jar_sha256 %s\npg_image %s\nstatements_sha256 %s\n' "$PG13_ENGINE_COMMIT" "$PG13_ENGINE_JAR_SHA256" "$PG13_PG_IMAGE" "$(sha256sum statements.json | cut -d' ' -f1)"
} >"$O/env.txt"
# the arm: the installed wheel package with the engine jar swapped for the fork's build (copy with cp -a, old jar removed first), every phase
if [ "$LOCAL" != 1 ]; then
    [ "$(sha256sum "$PG13_ENGINE_JAR" | cut -d' ' -f1)" = "$PG13_ENGINE_JAR_SHA256" ] || { echo "the engine jar is not the pinned one" >&2; exit 2; }
fi
pkg="$(cd / && env -u PYTHONPATH "${UVRUN[@]}" python -c 'import arcadedb, os; print(os.path.dirname(os.path.realpath(arcadedb.__file__)))')"
rm -rf "$O/arm"
mkdir -p "$O/arm"
cp -a "$pkg" "$O/arm/arcadedb"
find "$O/arm/arcadedb" -type d -name __pycache__ -prune -exec rm -rf {} +
jars="$O/arm/arcadedb/jars"
for old in "$jars"/arcadedb-engine-*.jar "$jars"/arcadedb-ha-raft-*-shaded.jar; do [ -e "$old" ] && rm -f "$old"; done
new="$jars/$(basename "$PG13_ENGINE_JAR")"
cp "$PG13_ENGINE_JAR" "$new"
[ "$(ls "$jars"/arcadedb-engine-*.jar | wc -l)" = 1 ]
export PG13_ENGINE_JAR_IN_ARM="$new" PYTHONPATH="$O/arm"
REF_OUT="$O"
if [ "$PHASE" = main ]; then
    REF_OUT="$OUT_ROOT/pg15a-ref"
    [ -f "$REF_OUT/ref/done.json" ] || { echo "pg15a-main needs the finished pg15a-ref" >&2; exit 2; }
    export PG13_REF_DIR="$REF_OUT/ref"
fi
stop_pg() { if [ "${PG_STARTED:-0}" = 1 ]; then bash "$HERE/pg_ref_server.sh" stop "$OUT" >>"$O/log.txt" 2>&1 || true; fi; }
trap stop_pg EXIT
if [ "$PHASE" != main ]; then
    bash "$HERE/pg_ref_server.sh" start "$OUT" >>"$O/log.txt" 2>&1
    PG_STARTED=1
fi
rc=0
timeout "$PG13_MAX_SECONDS" "${UVRUN[@]}" python "$HERE/study_agent.py" "$PHASE" "$O" >>"$O/log.txt" 2>&1 || rc=$?
printf 'finished %s study_rc %s\n' "$(date -Is)" "$rc" >>"$O/env.txt"
stop_pg
PG_STARTED=0
if [ "$PHASE" != ref ]; then
    env -u PYTHONPATH "${UVRUN[@]}" python "$HERE/read_agent.py" "$O" "$REF_OUT" >"$O/analysis.txt" 2>"$O/analysis.err" || true
    cat "$O/analysis.txt"
fi
if [ "${PG13_KEEP_DB:-0}" != 1 ] && [ -d "$O/db" ]; then case "$O" in "$OUT_ROOT"/pg15a-*) rm -rf -- "$O/db" ;; esac; fi
exit "$rc"
