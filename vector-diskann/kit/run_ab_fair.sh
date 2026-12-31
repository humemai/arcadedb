#!/usr/bin/env bash
# run_ab.sh LABEL (or OUT=LABEL bash run_ab.sh): DiskANN3 beside JVector inside ArcadeDB at matched recall. A label runs once and gives
# LABEL/summary.md (verdict on its last line), LABEL/results.jsonl, and one log per process. README.md says what is compared.
#
# LABEL is SIZE-GROUP[-WHAT]-rN
#   SIZE   20k (smoke), 100k, 1m
#   GROUP  build      CREATE INDEX of the five arms, the recall ceiling of each quantized arm, the target of each pair, and the search effort of
#                     each arm for its target; keeps them in store/SIZE-rN
#          search     held-out recall and searches of the five arms, rescoring off. Needs build-rN
#          rescore    r1 only: the four quantized arms at the same efforts, rescoring off and then on. Needs build-r1
#          insert-cB  inserts of the five arms with B (1, 100, 10000) rows per commit, and the work left after them. Needs build-rN
#          leastbuild-ARM, leastsearch   the smallest heap (to 10%) at which the work goes at 80% of its speed. Needs build-rN
#          compare    the comparison table of every label of this size in this kit folder
#          clean      deletes store/SIZE-rN
#   ARM    jvfloat, jvint8, jvbinary, disk (the two DiskANN3 arms)
# Arms run one after another, each in its own process; r2 runs them in reverse order, so each pair's first arm alternates.
#
# Exit 0: the job ran to its end (a process that failed is in the verdict), 2: usage, changed inputs, or a host that cannot run it.
# May be set: JAVA (a JDK 25 bin folder), DATA (the folder of the vector files), WORK (on a disk), SCOPE_SLICE, HEAP, MEM, LIMIT (seconds per process).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; OUT="${1:-${OUT:-}}"
J="${JAVA:-$HOME/build-scratch/study-106-20261123/jdk25/bin}"
DATA="${DATA:-$HOME/build-scratch/mmdb-data/vectors}/wiki-cohere-768"
DEGREE=32; BEAM=100; BUILD_THREADS=4
usage() { echo "label $OUT: $1. See the head of run_ab.sh" >&2; exit 2; }
[[ "$OUT" =~ ^(20k|100k|1m)-(build|search|rescore|insert|leastbuild|leastsearch|compare|clean)(-[a-z0-9]+)?-r([1-9])$ ]] || usage "not a label"
SIZE="${BASH_REMATCH[1]}"; GROUP="${BASH_REMATCH[2]}"; WHAT="${BASH_REMATCH[3]#-}"; REP="${BASH_REMATCH[4]}"
# seconds: warm-up, one search measurement, the longest wait for the index to catch up
case "$SIZE" in
    20k) N=20000; heap=2g; mem=5G; limit=1800; Q=1000; WARM=2; SECS=2; SETTLE=300 ;;
    100k) N=100000; heap=4g; mem=10G; limit=21600; Q=2000; WARM=10; SECS=15; SETTLE=1800 ;;
    1m) N=1000000; heap=16g; mem=24G; limit=21600; Q=2000; WARM=30; SECS=30; SETTLE=14400 ;;
esac
HEAP="${HEAP:-$heap}"; MEM="${MEM:-$mem}"; LIMIT="${LIMIT:-$limit}"
ARMS=(jvector-float diskann-8 jvector-int8 jvector-binary diskann-1)
# the quantized arms: they search with rescoring off, and each pair of them shares a target (.97, or lower when one cannot reach it)
QUANT=(jvector-int8 diskann-8 jvector-binary diskann-1)
BATCH=""; LEAST=()
case "$GROUP" in
    rescore) [ -z "$WHAT" ] && [ "$REP" = 1 ] || usage "rescore is one run: SIZE-rescore-r1" ;;
    insert) [[ "$WHAT" =~ ^c(1|100|10000)$ ]] || usage "insert needs -c1, -c100, or -c10000"; BATCH="${WHAT#c}" ;;
    leastbuild)
        case "$WHAT" in
            jvfloat) LEAST=(jvector-float) ;;
            jvint8) LEAST=(jvector-int8) ;;
            jvbinary) LEAST=(jvector-binary) ;;
            disk) LEAST=(diskann-8 diskann-1) ;;
            *) usage "no such arm" ;;
        esac ;;
    leastsearch) [ -z "$WHAT" ] || usage "$GROUP takes nothing after it"; LEAST=("${ARMS[@]}") ;;
    *) [ -z "$WHAT" ] || usage "$GROUP takes nothing after it" ;;
esac
STORE="$HERE/store/$SIZE-r$REP"
O="$HERE/$OUT"; [ ! -e "$O" ] || { echo "$O exists: a label runs once" >&2; exit 2; }
command -v jq > /dev/null || { echo "jq is missing" >&2; exit 2; }
(cd "$HERE" && sha256sum -c --quiet SHA256SUMS) || { echo "the kit's files changed" >&2; exit 2; }

if [ "$GROUP" = clean ]; then
    mkdir -p "$O" || exit 2
    { echo "# clean $OUT"; echo
      if [ -d "$STORE" ]; then du -sh "$STORE" && rm -rf -- "${HERE:?}/store/${SIZE:?}-r${REP:?}" && echo "deleted"; else echo "$STORE is not there"; fi
      echo; echo "VALID $OUT"; } > "$O/summary.md"
    tail -1 "$O/summary.md"; exit 0
fi
if [ "$GROUP" = compare ]; then
    mkdir -p "$O" || exit 2
    files=("$HERE/$SIZE"-*/results.jsonl)
    [ -e "${files[0]}" ] || { echo "no results of size $SIZE" >&2; exit 2; }
    { echo "# DiskANN3 beside JVector inside ArcadeDB: $SIZE, all labels"
      echo
      echo "JVector's PRODUCT mode was not measured, so no conclusion is drawn about it. JVector INT8 has no final ranking on floats in ArcadeDB."
      echo
      if jq -rn -f "$HERE/tables.jq" --arg mode compare "${files[@]}"; then echo; echo "VALID $OUT"; else echo; echo "INVALID $OUT (the table failed)"; fi
    } > "$O/summary.md"
    tail -1 "$O/summary.md"; exit 0
fi

# the inputs: the queries whole, and the rows from the start of the file to beyond the last one any label writes
BASE="$DATA/wikipedia_base_prefix10M.bin"; [ "$SIZE" != 20k ] || BASE="$DATA/wikipedia_base_prefix1M.bin"
QUERIES="$DATA/wikipedia_query.bin"
for f in "$J/java" "$BASE" "$QUERIES" "$HERE/lib/libarcadedb_diskann.so"; do [ -e "$f" ] || { echo "missing $f" >&2; exit 2; }; done
checked=0
while read -r want bytes name; do
    case "$name" in "${BASE##*/}"|"${QUERIES##*/}") ;; *) continue ;; esac
    have="$(head -c "$bytes" "$DATA/$name" | sha256sum | cut -d' ' -f1)"
    [ "$have" = "$want" ] || { echo "changed input $DATA/$name (first $bytes bytes)" >&2; exit 2; }
    checked=$((checked + 1))
done < "$HERE/inputs.txt"
[ "$checked" = 2 ] || { echo "inputs.txt does not name both inputs" >&2; exit 2; }

systemd-run --user --scope -q true || { echo "no systemd --user scope on this host: the memory limit per process needs one" >&2; exit 2; }
W="${WORK:-$HERE/work}/$OUT"; [ ! -e "$W" ] || { echo "$W exists" >&2; exit 2; }
[ "$GROUP" = build ] || [ -s "$STORE/efforts.jsonl" ] || { echo "run $SIZE-build-r$REP first" >&2; exit 2; }
# a build keeps 5 databases of up to 7 KB a row (768 dimensions); the other groups copy one
need=$(( N / 1000 * 7 * 2 / 1000 + 3 )); [ "$GROUP" != build ] || need=$(( N / 1000 * 7 * 8 / 1000 + 3 ))
free=$(df -BG --output=avail "$HERE" | tail -1 | tr -dc 0-9)
[ "$free" -gt "$need" ] || { echo "$need GB of disk needed, $free free" >&2; exit 2; }
mkdir -p "$O" "$W/tmp" || exit 2
trap 'rm -rf -- "${W:?}"' EXIT
cd "$O" || exit 2  # the engine writes its log folder into the working directory

CP="$(find "$HERE/lib" -name '*.jar' | LC_ALL=C sort | tr '\n' ':')"
R="$O/results.jsonl"; ST="$O/statuses.tsv"; : > "$ST"
printf '{"arm":"all","phase":"meta","label":"%s","group":"%s","batch":%s,"rep":%s}\n' "$OUT" "$GROUP" "${BATCH:-null}" "$REP" > "$R"
throttled() { cat /sys/devices/system/cpu/cpu0/thermal_throttle/package_throttle_total_time_ms 2>/dev/null || echo 0; }
T0=$(throttled); S0=$SECONDS
order=("${ARMS[@]}")
[ $((REP % 2)) = 1 ] || { order=(); for (( i = ${#ARMS[@]} - 1; i >= 0; i-- )); do order+=("${ARMS[$i]}"); done; }
{ echo "host: $(uname -r), $(nproc --all) threads, $(free -g | awk '/^Mem/ {print $2 " GiB, " $7 " available"}'), cores allowed $(awk '/^Cpus_allowed_list/ {print $2}' /proc/self/status)  "
  echo "start: $(date -u +%FT%TZ), load $(cut -d' ' -f1-3 /proc/loadavg)  "
  echo "java: $("$J/java" -version 2>&1 | head -1)  "
  echo "order of the arms: ${order[*]}  "
  cat "$HERE/lib/BUILD"; } > "$O/host.txt"
options=(--add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Djava.io.tmpdir="$W/tmp" -Darcadedb.diskann.library="$HERE/lib/libarcadedb_diskann.so"
    -Darcadedb.vectorIndex.graphBuildParallelism=$BUILD_THREADS)
# the smoke would wait 15 s for the idle timer after each of its writes
[ "$SIZE" != 20k ] || options+=(-Darcadedb.vectorIndex.inactivityRebuildTimeoutMs=2000)

# kit NAME MODE [key=value ...]: one process, its status in statuses.tsv
kit() {
    local name=$1 mode=$2 start=$SECONDS code verdict; shift 2
    systemd-run --user --scope -q ${SCOPE_SLICE:+--slice="$SCOPE_SLICE"} -p MemoryMax="$MEM" -p MemorySwapMax=0 -- timeout -k 30 "$LIMIT" "$J/java" -Xms"$HEAP" -Xmx"$HEAP" \
        -XX:+AlwaysPreTouch -XX:ActiveProcessorCount=4 "${options[@]}" -cp "$CP" com.arcadedb.index.vector.diskann.kit.KitE "$mode" out="$R" base="$BASE" queries="$QUERIES" \
        threads=4 q=$Q warm=$WARM seconds=$SECS n=$N degree=$DEGREE beam=$BEAM bits_key=graphCodeBits similarity=COSINE row_bits=32 selfsample=2000 "$@" > "$O/$name.log" 2>&1
    code=$?
    case "$code" in
        0) verdict=ok ;;
        124) verdict="FAILED (over $LIMIT s)" ;;
        137) verdict="FAILED (killed, out of memory?)" ;;
        *) verdict="FAILED (exit $code)" ;;
    esac
    printf '%s\t%s\t%s\n' "$name" "$verdict" $((SECONDS - start)) | tee -a "$ST"
    return $code
}
note() { printf '%s\t%s\t0\n' "$1" "$2" | tee -a "$ST"; }
# the files on the disk and out of the file cache, so that every process reads, and is charged for, its own pages
cold() { sync -f "$1" && find "$1" -type f -exec sh -c 'for f; do dd if="$f" iflag=nocache count=0 status=none; done' sh {} +; }
fresh() { rm -rf -- "${W:?}/db" && cp -r "$1" "$W/db" && cold "$W/db"; }

# the rows without an index: kept by the build of this repetition
rows_of() {
    ROWS="$STORE/rows"; [ ! -e "$ROWS/done" ] || return 0
    [ "$GROUP" = build ] || { note rows "FAILED (run $SIZE-build-r$REP first)"; return 1; }
    rm -rf -- "${STORE:?}/rows"; mkdir -p "$ROWS" && kit rows rows db="$ROWS/db" rids="$ROWS/rids" && touch "$ROWS/done"
}
db_of() { DB="$STORE/$1/db"; [ -e "$STORE/$1/done" ] || { note "db-$1" "FAILED (run $SIZE-build-r$REP first)"; return 1; }; }

# each pair's target: .97, or, when one side's recall at any effort stays below it, the lower ceiling rounded down to two decimals
targets() {
    local lines
    lines="$(jq -s -c 'def ceiling($a): map(select(.phase == "ceiling" and .arm == $a)) | last.recall // error("no ceiling of \($a)");
        . as $all
        | (["int8", "jvector-int8", "diskann-8", ["jvector-float", "jvector-int8", "diskann-8"]],
           ["binary", "jvector-binary", "diskann-1", ["jvector-binary", "diskann-1"]]) as [$point, $a, $b, $arms]
        | ($all | ceiling($a)) as $x | ($all | ceiling($b)) as $y | ([$x, $y] | min) as $low
        | {arm: "all", phase: "target", point: $point, recall: (if $low >= 0.97 then 0.97 else (($low * 100 + 1e-9 | floor) / 100) end),
           arms: $arms, ceilings: {($a): $x, ($b): $y}}' "$R")" || return 1
    printf '%s\n' "$lines" >> "$R"
}
build_all() {
    local a truth="$ROWS/truth-$Q"
    for a in "${order[@]}"; do
        fresh "$ROWS/db" && kit "build-$a" build arm="$a" db="$W/db" && rm -rf -- "${STORE:?}/${a:?}" && mkdir -p "$STORE/$a" && mv "$W/db" "$STORE/$a/db" && touch "$STORE/$a/done"
    done
    [ -e "$truth.done" ] || { kit truth truth truth="$truth" && touch "$truth.done"; } || return 1
    for a in "${order[@]}"; do
        [ "$a" = jvector-float ] || { db_of "$a" && fresh "$DB" && kit "ceiling-$a" ceiling arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; }
    done
    targets || { note targets "FAILED (a ceiling is missing)"; return 1; }
    for a in "${order[@]}"; do db_of "$a" && fresh "$DB" && kit "tune-$a" tune arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; done
    jq -c 'select(.phase == "target" or .phase == "effort")' "$R" > "$STORE/efforts.jsonl"
}

# what a try with a smaller heap is judged by: the time of the build, or searches a second with 4 threads
speed() {
    case "$1" in
        build) jq -r --arg a "$2" 'select(.arm == $a and .phase == "build" and .graph_saved) | .complete_seconds' "$3" | tail -1 ;;
        search) jq -rs --arg a "$2" 'map(select(.arm == $a and .phase == "search" and .threads == 4)) | max_by(.effort).searches_per_second // empty' "$3" ;;
    esac
}
# least TASK ARM: halves the range between a heap that is enough and one that is not, on a scale of ratios, until they are 10% apart. A try's
# whole process is limited too: heap + the arm's peak outside the heap with the full heap + 512 MiB, file cache included
least() {
    local task=$1 a=$2 high low mid heap_was=$HEAP limit_was=$LIMIT r_was=$R st_was=$ST full code now start took seen="$W/least.jsonl" outside="" mem_was=$MEM truth="$ROWS/truth-$Q" ceiling=false
    case "$HEAP" in *g) high=$(( ${HEAP%g} * 1024 )) ;; *m) high=${HEAP%m} ;; *) note "least-$task-$a" "FAILED (heap $HEAP)"; return 1 ;; esac
    low=64
    [ "$task" = build ] || db_of "$a" || return 1
    attempt() {
        now=""; code=setup
        jq -c 'select(.phase == "meta" or .phase == "target" or .phase == "effort")' "$r_was" > "$seen" || return 1
        if [ "$task" = build ]; then fresh "$ROWS/db" || return 1; else fresh "$DB" || return 1; fi
        [ -z "$outside" ] || MEM="$(($1 + outside + 512))M"
        HEAP="${1}m"; R="$seen"; ST="$O/least-tries.tsv"  # a try with too little memory is no failure of the run
        start=$SECONDS
        if [ "$task" = build ]; then kit "least-build-$1-$a" build arm="$a" db="$W/db"
        else kit "least-search-$1-$a" search arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; fi
        code=$?; now="$(speed "$task" "$a" "$seen")"; HEAP=$heap_was; MEM=$mem_was; R=$r_was; ST=$st_was; return $code
    }
    if ! attempt "$high" || [ -z "$now" ]; then note "least-$task-$a" "FAILED (with the full heap)"; return 1; fi
    took=$((SECONDS - start)); full=$now; local at=$now
    outside="$(jq -rs --arg a "$a" --arg p "$([ "$task" = build ] && echo build || echo memory)" \
        'map(select(.arm == $a and .phase == $p)) | last.peak_outside_heap_bytes // empty | . / 1048576 | ceil' "$seen")"
    [ -n "$outside" ] || { note "least-$task-$a" "FAILED (no peak outside the heap)"; return 1; }
    LIMIT=$((3 * took + 30)); [ $LIMIT -lt $limit_was ] || LIMIT=$limit_was
    while awk -v h=$high -v l=$low 'BEGIN { exit !(h > l * 1.1) }'; do
        mid=$(awk -v h=$high -v l=$low 'BEGIN { printf "%d", sqrt(h * l) }')
        if attempt "$mid" && [ -n "$now" ] && awk -v t="$task" -v f="$full" -v n="$now" 'BEGIN { exit !(t == "build" ? n <= f / 0.8 : n >= f * 0.8) }'; then
            high=$mid; at=$now
        elif [ "$code" = setup ]; then LIMIT=$limit_was; note "least-$task-$a" "FAILED (no database for a try)"; return 1
        else low=$mid; fi
    done
    LIMIT=$limit_was
    [ "$low" != 64 ] || ceiling=true  # no try was too small
    printf '{"arm":"%s","phase":"least","task":"%s","heap_mb":%s,"or_less":%s,"outside_mb":%s,"total_mb":%s,"speed_full":%s,"speed_at":%s}\n' "$a" "$task" "$high" "$ceiling" \
        "$outside" "$((high + outside + 512))" "$full" "$at" >> "$R"
    note "least-$task-$a" ok
}

run() {
    local a truth
    rows_of || return 1
    truth="$ROWS/truth-$Q"
    [ "$GROUP" = build ] || cat "$STORE/efforts.jsonl" >> "$R"
    case "$GROUP" in
        build) build_all ;;
        search) for a in "${order[@]}"; do db_of "$a" && fresh "$DB" && kit "search-$a" search arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; done ;;
        rescore) for a in "${QUANT[@]}"; do db_of "$a" && fresh "$DB" && kit "rescore-$a" search arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth" rescore=true; done ;;
        insert) for a in "${order[@]}"; do db_of "$a" && fresh "$DB" && kit "insert-$a" write arm="$a" db="$W/db" rids="$ROWS/rids" op=insert batch="$BATCH" settle=$SETTLE; done ;;
        leastbuild|leastsearch)
            [ "$SIZE" = 20k ] || { WARM=5; SECS=5; }
            for a in "${LEAST[@]}"; do least "${GROUP#least}" "$a"; done ;;
    esac
}
run || note run "FAILED (stopped early)"

T1=$(throttled); ELAPSED=$((SECONDS - S0)); [ "$ELAPSED" -gt 0 ] || ELAPSED=1
# outside causes only: the processor slowed itself for heat during more than 5% of the run
PCT=$(awk -v d=$((T1 - T0)) -v s=$ELAPSED 'BEGIN { printf "%.1f", d / (s * 10) }')
HOT=$(awk -v p="$PCT" 'BEGIN { print (p > 5 ? "true" : "false") }')
why="$(awk -F'\t' '$2 != "ok" { print $1 ": " $2; exit }' "$ST")"
# what must have come out
if [ -z "$why" ]; then
    why="$(jq -rs --arg g "$GROUP" --argjson least ${#LEAST[@]} '
        def n(p): map(select(.phase == p)) | length;
        def arms(p): map(select(.phase == p) | .arm) | unique | length;
        def read(on): any(.[]; .phase == "recall" and .arm != "jvector-float" and .rescore == on and (.stored_vectors_read > 0) != on);
        if $g == "build" then (if arms("build") != 5 then "not 5 builds" elif any(.[]; .phase == "build" and (.graph_saved | not)) then "a graph was not saved"
            elif arms("ceiling") != 4 then "not every ceiling" elif arms("effort") != 5 then "not every arm was tuned" else "" end)
        elif $g == "search" then (if arms("recall") != 5 then "not every arm scored searches" elif read(false) then "a search with rescoring off read stored vectors" else "" end)
        elif $g == "rescore" then (if arms("recall") != 4 then "not every arm scored searches" elif read(false) then "a search with rescoring off read stored vectors"
            elif read(true) then "a search with rescoring on read no stored vector" else "" end)
        elif $g == "insert" then (if arms("write") != 5 then "not every arm inserted" elif any(.[]; .phase == "write" and .rows_expected != .rows_counted) then "rows are missing"
            elif any(.[]; .phase == "write" and (.settled | not)) then "an index did not catch up" else "" end)
        else (if n("least") != $least then "not every smallest heap" else "" end) end' "$R")" || why="the results cannot be read"
fi
ok=true; [ -z "$why" ] || ok=false
printf '{"arm":"all","phase":"verdict","ok":%s,"throttled":%s,"throttled_percent":%s,"seconds":%s}\n' "$ok" "$HOT" "$PCT" "$ELAPSED" >> "$R"
{ echo "# DiskANN3 beside JVector inside ArcadeDB: $OUT"
  echo
  cat "$O/host.txt"
  echo "thermal throttling: ${PCT}% of $ELAPSED s; heap $HEAP, $MEM for each process"
  echo
  awk -F'\t' '{ print "- " $1 ": " $2 ", " $3 " s" }' "$ST"
  jq -rn -f "$HERE/tables.jq" --arg mode label "$R" || { ok=false; why="${why:-the table failed}"; }
  echo
  if [ "$ok" = false ]; then echo "INVALID $OUT (${why:-the table failed})"
  elif [ "$HOT" = true ]; then echo "VALID $OUT for memory, sizes, and recall; times NOT VALID (thermal throttling ${PCT}%)"
  else echo "VALID $OUT"; fi
} > "$O/summary.md"
tail -1 "$O/summary.md"
