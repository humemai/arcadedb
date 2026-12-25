#!/usr/bin/env bash
# run_ab.sh: `OUT=<label> bash run_ab.sh`, label smoke (2,000 rows), 100k, or 1m. A label runs once.
# The arms, one JVM each, in its own systemd scope, on its own copy of one database (768d wiki-cohere, cosine, one bucket):
#   jvector          the LSM_VECTOR index as it is
#   jvnative         the same with arcadedb.vectorIndex.nativeVectorization=true
#   diskann          a DiskANN3 graph built from the same database, exact rerank from the stored vectors
#   stream-jvector   adds, updates, and deletes (equal shares, 200/s) with 20 searches/s until the index has rebuilt 5 more times
#   stream-jvnative  the same with native vectors
# Writes <label>/summary.md (verdict on the last line), <label>/results.jsonl and one log per arm.
# Exit 0 the job ran to its end (an arm that crashed or ran out of memory is a result), 2 usage or a host that cannot run it.
# JAVA (a JDK 25 bin folder), DATA (the folder of the vector files), WORK (on a disk, not in memory), and SCOPE_SLICE may be set.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; OUT="${1:-${OUT:-}}"
J="${JAVA:-$HOME/build-scratch/study-106-20261123/jdk25/bin}"
DATA="${DATA:-$HOME/build-scratch/mmdb-data/vectors/wiki-cohere-768}"
case "$OUT" in
    smoke) N=2000; HEAP=2g; BASE="$DATA/wikipedia_base_prefix1M.bin"; LIMIT=1800 ;;
    100k) N=100000; HEAP=4g; BASE="$DATA/wikipedia_base_prefix10M.bin"; LIMIT=14400 ;;
    1m) N=1000000; HEAP=16g; BASE="$DATA/wikipedia_base_prefix10M.bin"; LIMIT=43200 ;;
    *) echo "OUT=smoke|100k|1m bash run_ab.sh" >&2; exit 2 ;;
esac
QUERIES="$DATA/wikipedia_query.bin"
for f in "$J/java" "$BASE" "$QUERIES" "$HERE/lib/libarcadedb_diskann.so"; do [ -e "$f" ] || { echo "missing $f" >&2; exit 2; }; done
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
        --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Djava.io.tmpdir="$W/tmp" "${extra[@]}" \
        -cp "$CP" com.arcadedb.index.vector.diskann.Bench "$mode" out="$R" label="$name" base="$BASE" queries="$QUERIES" \
        truth="$W/truth" threads=4 lib="$HERE/lib/libarcadedb_diskann.so" "$@" > "$O/$name.log" 2>&1
    local code=$?
    arms+=("$name: exit $code, $((SECONDS - start)) s")
    echo "${arms[-1]}"
    return $code
}
# a fresh copy of the loaded database, out of the file cache, so that each arm reads and is charged its own pages
fresh() {
    rm -rf -- "$W/db" && cp -r "$W/loaded" "$W/db" && sync -f "$W/db" &&
        find "$W/db" -type f -exec sh -c 'for f; do dd if="$f" iflag=nocache count=0 status=none; done' sh {} +
}
effort_of() { grep -a "\"arm\":\"$1\",\"phase\":\"search\"" "$R" | grep -o '"effort":[0-9]*' | tail -1 | cut -d: -f2; }

loaded=no
if arm load load - db="$W/loaded" n=$N; then
    loaded=yes
    fresh && arm jvector jvector - db="$W/db"
    fresh && arm jvnative jvector "$NATIVE_ON" db="$W/db"
    fresh && arm diskann diskann - db="$W/db"
    for kind in jvector jvnative; do
        effort="$(effort_of "$kind")"
        if [ -z "$effort" ]; then arms+=("stream-$kind: not run, the $kind search arm gave no effort"); continue; fi
        option=-; [ "$kind" = jvector ] || option="$NATIVE_ON"
        fresh && arm "stream-$kind" stream "$option" db="$W/db" effort="$effort"
    done
fi

T1=$(throttled); ELAPSED=$((SECONDS - S0)); [ "$ELAPSED" -gt 0 ] || ELAPSED=1
# outside causes only: the processor slowed itself for heat during more than 5% of the run (that spoils latencies and times, not memory or recall)
PCT=$(awk -v d=$((T1 - T0)) -v s=$ELAPSED 'BEGIN { printf "%.1f", d / (s * 10) }')
{ echo "# DiskANN3 beside JVector inside ArcadeDB: $OUT, $N rows"
  echo
  echo "**The DiskANN3 arm is not yet inside the index's write path.** The ArcadeDB index under it, with its vector locations, delta buffer, and caches, is opened but does no graph work, and the DiskANN3 graph takes no writes here: its memory figures are a lower limit, and this is not a full comparison. It has no stream arm."
  echo
  echo "The DiskANN3 graph starts its searches at a copy of one row, the closest to the mean of 1,000 sampled rows. With the mean itself about 4% of real rows could not be reached; with the zero vector recall fell for queries unlike the data."
  echo
  echo "Memory: \`peak_outside_heap_bytes\` is peak anonymous memory less the fixed, pre-touched heap ($HEAP). \`cgroup_peak_bytes\` is the arm's own scope, with the file pages that arm read first. \`live_heap_after_gc_bytes\` is the heap in use after a collection. Latencies are in microseconds."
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
