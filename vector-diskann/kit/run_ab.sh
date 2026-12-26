#!/usr/bin/env bash
# run_ab.sh: `OUT=<label> bash run_ab.sh`, label smoke (2,000 rows), 100k, 1m, or 10m. A label runs once.
# ROWS, BASE (a vector file), HEAP (per arm), and LIMIT (seconds per arm) override the label's. The streams write rows of BASE beyond the
# first ROWS: without any (10m on the 10M file) they are not run, so give a longer BASE or a lower ROWS.
# The arms, one JVM each, in its own systemd scope, on its own copy of one database (768d wiki-cohere, cosine, one bucket):
#   jvector          the LSM_VECTOR index as it is
#   jvnative         the same with arcadedb.vectorIndex.nativeVectorization=true
#   diskann          the same index with graphImplementation=diskann, on its own database loaded the same way
#   stream-jvector   adds, updates, and deletes (equal shares, 200/s) with 20 searches/s until the index has rebuilt 5 more times
#   stream-jvnative  the same with native vectors
#   stream-diskann   the same stream on the diskann database. It has no rebuilds, so it stops after as many operations as
#                    stream-jvector did, and measures after the same ones
# Writes <label>/summary.md (verdict on the last line), <label>/results.jsonl and one log per arm.
# Exit 0 the job ran to its end (an arm that crashed or ran out of memory is a result), 2 usage or a host that cannot run it.
# JAVA (a JDK 25 bin folder), DATA (the folder of the vector files), WORK (on a disk, not in memory), and SCOPE_SLICE may be set.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; OUT="${1:-${OUT:-}}"
J="${JAVA:-$HOME/build-scratch/study-106-20261123/jdk25/bin}"
DATA="${DATA:-$HOME/build-scratch/mmdb-data/vectors/wiki-cohere-768}"
case "$OUT" in
    smoke) N=2000; heap=2g; base="$DATA/wikipedia_base_prefix1M.bin"; limit=1800 ;;
    100k) N=100000; heap=4g; base="$DATA/wikipedia_base_prefix10M.bin"; limit=14400 ;;
    1m) N=1000000; heap=16g; base="$DATA/wikipedia_base_prefix10M.bin"; limit=43200 ;;
    10m) N=10000000; heap=31g; base="$DATA/wikipedia_base_prefix10M.bin"; limit=259200 ;;
    *) echo "OUT=smoke|100k|1m|10m bash run_ab.sh" >&2; exit 2 ;;
esac
N="${ROWS:-$N}"; HEAP="${HEAP:-$heap}"; BASE="${BASE:-$base}"; LIMIT="${LIMIT:-$limit}"
QUERIES="$DATA/wikipedia_query.bin"
for f in "$J/java" "$BASE" "$QUERIES" "$HERE/lib/libarcadedb_diskann.so"; do [ -e "$f" ] || { echo "missing $f" >&2; exit 2; }; done
# 768 floats a row after 8 bytes of header
ROWS_IN_BASE=$(( ($(stat -L -c %s "$BASE") - 8) / 3072 ))
[ "$N" -le "$ROWS_IN_BASE" ] || { echo "$BASE has $ROWS_IN_BASE rows, fewer than $N" >&2; exit 2; }
systemd-run --user --scope -q true || { echo "no systemd --user scope on this host: the peaks per arm need one" >&2; exit 2; }
O="$HERE/$OUT"; [ ! -e "$O" ] || { echo "$O exists: a label runs once" >&2; exit 2; }
W="${WORK:-$HERE/work}/$OUT"; [ ! -e "$W" ] || { echo "$W exists" >&2; exit 2; }
mkdir -p "$O" "$W/tmp" || exit 2
trap 'rm -rf -- "$W"' EXIT
cd "$O" || exit 2  # the engine writes its log folder into the working directory

CP="$(find "$HERE/lib" -name '*.jar' | sort | tr '\n' ':')"
NATIVE_ON=-Darcadedb.vectorIndex.nativeVectorization=true
R="$O/results.jsonl"; : > "$R"
throttled() { cat /sys/devices/system/cpu/cpu0/thermal_throttle/package_throttle_total_time_ms 2>/dev/null || echo 0; }
T0=$(throttled); S0=$SECONDS
{ echo "host: $(uname -r), $(nproc) threads, $(free -g | awk '/^Mem/ {print $2 " GiB, " $7 " available"}')"
  echo "start: $(date -u +%FT%TZ), load $(cut -d' ' -f1-3 /proc/loadavg)"
  echo "java: $("$J/java" -version 2>&1 | head -1)"
  cat "$HERE/lib/BUILD"; } > "$O/host.txt"

arms=()
# arm NAME MODE [java option or -] [key=value ...]
arm() {
    local name=$1 mode=$2 option=$3; shift 3
    local -a extra=()
    [ "$option" = - ] || extra=("$option")
    local start=$SECONDS
    systemd-run --user --scope -q ${SCOPE_SLICE:+--slice="$SCOPE_SLICE"} -- timeout -k 30 "$LIMIT" "$J/java" -Xms$HEAP -Xmx$HEAP -XX:+AlwaysPreTouch -XX:ActiveProcessorCount=4 \
        --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Djava.io.tmpdir="$W/tmp" -Darcadedb.diskann.library="$HERE/lib/libarcadedb_diskann.so" "${extra[@]}" \
        -cp "$CP" com.arcadedb.index.vector.diskann.Bench "$mode" out="$R" label="$name" base="$BASE" queries="$QUERIES" \
        threads=4 "$@" > "$O/$name.log" 2>&1
    local code=$?
    arms+=("$name: exit $code, $((SECONDS - start)) s")
    echo "${arms[-1]}"
    return $code
}
# a fresh copy of the loaded database, out of the file cache, so that each arm reads and is charged its own pages
fresh() {
    rm -rf -- "$W/db" && cp -r "$W/$1" "$W/db" && sync -f "$W/db" &&
        find "$W/db" -type f -exec sh -c 'for f; do dd if="$f" iflag=nocache count=0 status=none; done' sh {} +
}
effort_of() { grep -a "\"arm\":\"$1\",\"phase\":\"search\"" "$R" | grep -o '"effort":[0-9]*' | tail -1 | cut -d: -f2; }

loaded=no
if arm load load - db="$W/loaded" n=$N truth="$W/truth"; then
    loaded=yes
    fresh loaded && arm jvector search - db="$W/db" truth="$W/truth"
    fresh loaded && arm jvnative search "$NATIVE_ON" db="$W/db" truth="$W/truth"
    if arm load-diskann load - db="$W/loaded-diskann" n=$N graph=diskann; then
        fresh loaded-diskann && arm diskann search - db="$W/db" graph=diskann truth="$W/truth"
    fi
    kinds="jvector jvnative"
    if [ "$ROWS_IN_BASE" -le "$N" ]; then kinds=""; arms+=("streams: not run, $BASE has no rows beyond the $N loaded ones to write"); fi
    for kind in $kinds; do
        effort="$(effort_of "$kind")"
        if [ -z "$effort" ]; then arms+=("stream-$kind: not run, the $kind search arm gave no effort"); continue; fi
        option=-; [ "$kind" = jvector ] || option="$NATIVE_ON"
        fresh loaded && arm "stream-$kind" stream "$option" db="$W/db" effort="$effort"
    done
    effort="$(effort_of diskann)"
    # the operations of stream-jvector, only if it ran to its end
    ops="$(grep -a '"arm":"stream-jvector","phase":"end"' "$R" | grep -o '"ops":[0-9]*' | cut -d: -f2)"
    at="$(grep -a '"arm":"stream-jvector"' "$R" | grep -a '"phase":"checkpoint"' | grep -o '"ops":[0-9]*' | cut -d: -f2 | paste -sd,)"
    if [ -z "$kinds" ]; then :
    elif [ -n "$effort" ] && [ -n "$ops" ] && [ -n "$at" ]; then
        fresh loaded-diskann && arm stream-diskann stream - db="$W/db" effort="$effort" graph=diskann ops="$ops" at="$at"
    else
        arms+=("stream-diskann: not run, it needs the diskann effort and a stream-jvector that ran to its end")
    fi
fi

T1=$(throttled); ELAPSED=$((SECONDS - S0)); [ "$ELAPSED" -gt 0 ] || ELAPSED=1
# outside causes only: the processor slowed itself for heat during more than 5% of the run (that spoils latencies and times, not memory or recall)
PCT=$(awk -v d=$((T1 - T0)) -v s=$ELAPSED 'BEGIN { printf "%.1f", d / (s * 10) }')
{ echo "# DiskANN3 beside JVector inside ArcadeDB: $OUT, $N rows"
  echo
  echo "**A prototype.** What each arm includes and leaves out:"
  echo
  echo "| | jvector, jvnative (and their streams) | diskann, stream-diskann |"
  echo "|---|---|---|"
  echo "| Writes reach the index inside the commit | yes, delta buffer | yes, graph insert and delete |"
  echo "| Graph saved to disk | yes | no: built from the pages on first use after every open |"
  echo "| Vector cache for searches | yes | no: every candidate is ranked on a vector read from its record |"
  echo "| Writers during the first graph build | as ArcadeDB does it | wait for it, or time out |"
  echo "| Quantization, grouped search, replication | ArcadeDB's | not supported |"
  echo "| Memory outside the heap counted by ArcadeDB's budgets | - | no |"
  echo "| Restart after a kill, replicas | ArcadeDB's | not measured |"
  echo
  echo "The stream of stream-diskann has as many operations as stream-jvector's and is measured after the same ones. \`live_rows_never_returned\` counts rows (of \`live_rows_searched_for\`) that a top-10 search for their own vector does not return, so exact duplicates and a narrow beam count too. \`unreachable\` counts graph rows no path reaches; for JVector it leaves out the delta buffer."
  echo
  echo "The DiskANN3 graph starts its searches at a copy of one row, the closest to the mean of 1,000 sampled rows."
  echo
  echo "Memory: \`peak_outside_heap_bytes\` is peak anonymous memory less the fixed, pre-touched heap ($HEAP). \`cgroup_peak_bytes\` is the arm's own scope, with the file pages that arm read first. \`live_heap_after_gc_bytes\` is the heap in use after a collection. \`phase_seconds\` is the time since the arm's line before (or since its measuring began), \`check_seconds\` what a checkpoint's recall and self-searches took. Latencies are in microseconds; a stream's include the wait behind its schedule."
  echo
  cat "$O/host.txt"
  echo "thermal throttling: ${PCT}% of $ELAPSED s"
  echo
  printf -- '- %s\n' "${arms[@]}"
  echo
  echo '```'
  grep -av '"phase":"tune"' "$R"
  echo '```'
  echo
  if [ "$loaded" = no ]; then echo "NOTHING MEASURED $OUT (the load failed, see load.log)"; elif awk -v p="$PCT" 'BEGIN { exit !(p > 5) }'; then echo "VALID $OUT for memory and recall; times and latencies NOT VALID (thermal throttling ${PCT}%)"; else echo "VALID $OUT"; fi
} > "$O/summary.md"
tail -1 "$O/summary.md"
