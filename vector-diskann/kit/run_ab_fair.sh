#!/usr/bin/env bash
# run_ab.sh LABEL (or OUT=LABEL bash run_ab.sh): DiskANN3 beside JVector inside ArcadeDB at matched recall. A label runs once and gives
# LABEL/summary.md (verdict on its last line), LABEL/results.jsonl, and one log per process. README.md says what is compared.
#
# LABEL is [float-]SIZE-GROUP[-WHAT]-rN
#   float- the other set of arms: jvector-float and diskann-32, both on the float32 vectors themselves, at one target of their own. Its own
#          store (float-SIZE-rN), so the same GROUPs run, but for rescore (nothing to rescore) and leastbuild-jvint8/jvbinary. 20k, 100k, 1m.
#   SIZE   20k (smoke), 100k, 1m, 10m
#   GROUP  build      CREATE INDEX of the five arms, the recall ceiling of each quantized arm, the target of each pair, and the search effort of
#                     each arm for its target; keeps them in store/SIZE-rN
#          search     held-out recall and searches of the five arms, rescoring off. Needs build-rN
#          rescore    r1 only: the four quantized arms at the same efforts, rescoring off and then on. Needs build-r1
#          insert-cB  inserts of the five arms with B (1, 100, 10000) rows per commit, and the work left after them. Needs build-rN
#          leastbuild-ARM, leastsearch   the smallest heap (to 10%) at which the work goes at 80% of its speed. Needs build-rN
#          leastsearchcache   leastsearch with the page cache of every try at 3/4 of its heap (default: a quarter). Needs build-rN
#          compare    the comparison table of every label of this size in this kit folder
#          clean      deletes store/SIZE-rN
#   ARM    jvfloat, jvint8, jvbinary, disk (the DiskANN3 arms of the set)
# Arms run one after another, each in its own process; r2 runs them in reverse order, so each pair's first arm alternates.
#
# An arm that runs out of memory, runs over its time limit, saves no graph, or does not catch up after inserts has that as its result
# ("RESULT ..." in the summary): the other arms go on and the label stays valid. From the build, later labels skip the arm.
# At 10m the insert labels need a file of more than 10M rows: wikipedia_base_prefix10500K.bin or wikipedia_base.bin.
#
# Exit 0: the job ran to its end (a process that failed is in the verdict), 2: usage, changed inputs, or a host that cannot run it.
# May be set: STORE_DIR (where the built databases are kept, default store/ here), DRY=1 (print the settings of the label and stop), JAVA (a JDK 25 bin folder), DATA (the folder of the vector files), WORK (on a disk), SCOPE_SLICE, HEAP, MEM, LIMIT (seconds per process).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; OUT="${1:-${OUT:-}}"
J="${JAVA:-$HOME/build-scratch/study-106-20261123/jdk25/bin}"
DATA="${DATA:-$HOME/build-scratch/mmdb-data/vectors}/wiki-cohere-768"
DEGREE=32; BEAM=100; BUILD_THREADS=4
usage() { echo "label $OUT: $1. See the head of run_ab.sh" >&2; exit 2; }
[[ "$OUT" =~ ^(float-)?(20k|100k|1m|10m)-(build|search|rescore|insert|leastbuild|leastsearchcache|leastsearch|compare|clean)(-[a-z0-9]+)?-r([1-9])$ ]] || usage "not a label"
SET="${BASH_REMATCH[1]%-}"; SIZE="${BASH_REMATCH[2]}"; GROUP="${BASH_REMATCH[3]}"; WHAT="${BASH_REMATCH[4]#-}"; REP="${BASH_REMATCH[5]}"
PREFIX="${SET:+$SET-}"
# seconds: warm-up, one search measurement, the longest wait for the index to catch up
case "$SIZE" in
    20k) N=20000; heap=2g; mem=5G; limit=1800; Q=1000; WARM=2; SECS=2; SETTLE=300 ;;
    100k) N=100000; heap=4g; mem=10G; limit=21600; Q=2000; WARM=10; SECS=15; SETTLE=1800 ;;
    1m) N=1000000; heap=16g; mem=24G; limit=21600; Q=2000; WARM=30; SECS=30; SETTLE=14400 ;;
    # for a host of 62 GB: the 8 bit DiskANN3 graph takes about 10 GB outside the heap, and JVector gets as much heap as that leaves
    10m) N=10000000; heap=40g; mem=56G; limit=43200; Q=2000; WARM=60; SECS=30; SETTLE=28800 ;;
esac
HEAP="${HEAP:-$heap}"; MEM="${MEM:-$mem}"; LIMIT="${LIMIT:-$limit}"
ARMS=(jvector-float diskann-8 jvector-int8 jvector-binary diskann-1)
# the quantized arms: they search with rescoring off, and each pair of them shares a target (.97, or lower when one cannot reach it)
QUANT=(jvector-int8 diskann-8 jvector-binary diskann-1)
DISK=(diskann-8 diskann-1)
# QUANT: the arms that search for a common target, and so need a ceiling
if [ "$SET" = float ]; then
    ARMS=(jvector-float diskann-32); QUANT=("${ARMS[@]}"); DISK=(diskann-32)
    [ "$GROUP" != rescore ] || usage "the float set has nothing to rescore"
    # the 32 bit graph of 10M rows does not fit beside the heap on the host the 10m settings are for
    [ "$SIZE" != 10m ] || usage "the float set runs up to 1m"
    [[ "$GROUP-$WHAT" != leastbuild-jvint8 && "$GROUP-$WHAT" != leastbuild-jvbinary ]] || usage "no such arm in the float set"
fi
BATCH=""; LEAST=()
case "$GROUP" in
    rescore) [ -z "$WHAT" ] && [ "$REP" = 1 ] || usage "rescore is one run: SIZE-rescore-r1" ;;
    insert) [[ "$WHAT" =~ ^c(1|100|10000)$ ]] || usage "insert needs -c1, -c100, or -c10000"; BATCH="${WHAT#c}" ;;
    leastbuild)
        case "$WHAT" in
            jvfloat) LEAST=(jvector-float) ;;
            jvint8) LEAST=(jvector-int8) ;;
            jvbinary) LEAST=(jvector-binary) ;;
            disk) LEAST=("${DISK[@]}") ;;
            *) usage "no such arm" ;;
        esac ;;
    leastsearch|leastsearchcache) [ -z "$WHAT" ] || usage "$GROUP takes nothing after it"; LEAST=("${ARMS[@]}") ;;
    *) [ -z "$WHAT" ] || usage "$GROUP takes nothing after it" ;;
esac
# absolute: the engine is run from inside the label's folder
STORE_ROOT="$(realpath -m -- "${STORE_DIR:-$HERE/store}")"; WORK_ROOT="$(realpath -m -- "${WORK:-$HERE/work}")"
STORE="$STORE_ROOT/$PREFIX$SIZE-r$REP"
# the vectors: rows from the start of the file; inserts take the rows after the first N
BASE="$DATA/wikipedia_base_prefix10M.bin"; [ "$SIZE" != 20k ] || BASE="$DATA/wikipedia_base_prefix1M.bin"
if [ "$SIZE-$GROUP" = 10m-insert ]; then
    BASE="$DATA/wikipedia_base_prefix10500K.bin"; [ -e "$BASE" ] || BASE="$DATA/wikipedia_base.bin"
fi
# GB of disk that must be free: every group works on a copy of one database in the work folder; a build also keeps the rows and 5 databases
# in the store, which the other groups only read. A database is about 4.5 GB per million rows (7 is allowed for below 10m)
if [ "$SIZE" = 10m ]; then need_work=60; total=300
else need_work=$(( N / 1000 * 7 * 2 / 1000 + 3 )); total=$(( N / 1000 * 7 * 8 / 1000 + 3 )); fi
need_store=0; [ "$GROUP" != build ] || need_store=$(( total - need_work ))
# 10m: the default native limit, half of what the heap leaves, is below the size of the graph
NATIVE_MB=""; [ "$SIZE" != 10m ] || NATIVE_MB=12288
# float set: the 32 bit graph is 3.2 GB per million rows, and the default limit (half of what the heap leaves of the process's cap) is too
# close to it, and below it in the tries with a small heap
if [ "$SET" = float ]; then NATIVE_MB=1024; [ "$SIZE" != 1m ] || NATIVE_MB=8192; fi
if [ -n "${DRY:-}" ]; then
    echo "label $OUT: n=$N heap=$HEAP cap=$MEM limit=$LIMIT q=$Q warm=$WARM seconds=$SECS settle=$SETTLE native_mb=${NATIVE_MB:-default}"
    echo "base=$BASE store=$STORE need_store_gb=$need_store need_work_gb=$need_work least=${LEAST[*]-} batch=${BATCH:--}"
    exit 0
fi
O="$HERE/$OUT"; [ ! -e "$O" ] || { echo "$O exists: a label runs once" >&2; exit 2; }
command -v jq > /dev/null || { echo "jq is missing" >&2; exit 2; }
(cd "$HERE" && sha256sum -c --quiet SHA256SUMS) || { echo "the kit's files changed" >&2; exit 2; }

if [ "$GROUP" = clean ]; then
    mkdir -p "$O" || exit 2
    { echo "# clean $OUT"; echo
      if [ -d "$STORE" ]; then du -sh "$STORE" && rm -rf -- "${STORE:?}" && echo "deleted"; else echo "$STORE is not there"; fi
      echo; echo "VALID $OUT"; } > "$O/summary.md"
    tail -1 "$O/summary.md"; exit 0
fi
if [ "$GROUP" = compare ]; then
    mkdir -p "$O" || exit 2
    files=("$HERE/$PREFIX$SIZE"-*/results.jsonl)
    [ -e "${files[0]}" ] || { echo "no results of size $SIZE" >&2; exit 2; }
    { echo "# DiskANN3 beside JVector inside ArcadeDB: $PREFIX$SIZE, all labels"
      echo
      echo "JVector's PRODUCT mode was not measured, so no conclusion is drawn about it. JVector INT8 has no final ranking on floats in ArcadeDB."
      echo
      if jq -rn -f "$HERE/tables.jq" --arg mode compare "${files[@]}"; then echo; echo "VALID $OUT"; else echo; echo "INVALID $OUT (the table failed)"; fi
    } > "$O/summary.md"
    tail -1 "$O/summary.md"; exit 0
fi

# the inputs: the queries whole, and the rows from the start of the file to beyond the last one this label reads (inputs.txt has one line for
# each length): 10m reads 10M rows and its inserts up to 10.5M, the smaller sizes at most 1.25M (20k: 1M)
case "$SIZE-$GROUP" in 20k-*) base_bytes=3072000008 ;; 10m-insert) base_bytes=32256000008 ;; 10m-*) base_bytes=30720000008 ;; *) base_bytes=3840000008 ;; esac
QUERIES="$DATA/wikipedia_query.bin"
for f in "$J/java" "$BASE" "$QUERIES" "$HERE/lib/libarcadedb_diskann.so"; do [ -e "$f" ] || { echo "missing $f" >&2; exit 2; }; done
checked=0
while read -r want bytes name; do
    case "$name $bytes" in "${BASE##*/} $base_bytes"|"${QUERIES##*/} "*) ;; *) continue ;; esac
    have="$(head -c "$bytes" "$DATA/$name" | sha256sum | cut -d' ' -f1)"
    [ "$have" = "$want" ] || { echo "changed input $DATA/$name (first $bytes bytes)" >&2; exit 2; }
    checked=$((checked + 1))
done < "$HERE/inputs.txt"
[ "$checked" = 2 ] || { echo "inputs.txt does not name both inputs" >&2; exit 2; }
# hashing leaves the rows in the file cache, where a process in a scope reads them without being charged: at 10m, out again
[ "$SIZE" != 10m ] || dd if="$BASE" iflag=nocache count=0 status=none || exit 2

systemd-run --user --scope -q true || { echo "no systemd --user scope on this host: the memory limit per process needs one" >&2; exit 2; }
W="$WORK_ROOT/$OUT"; [ ! -e "$W" ] || { echo "$W exists" >&2; exit 2; }
[ "$GROUP" = build ] || [ -s "$STORE/efforts.jsonl" ] || { echo "run $PREFIX$SIZE-build-r$REP first" >&2; exit 2; }
mkdir -p "$STORE" "$WORK_ROOT" || exit 2
# each disk for what is written to it, both together when they are one; what the store of this label already holds counts as free for a build
free_gb() { df -BG --output=avail "$1" | tail -1 | tr -dc 0-9; }
enough() { [ "$1" -gt "$2" ] || { echo "$2 GB of disk needed for $3, $1 free" >&2; exit 2; }; }
held=0; [ "$GROUP" != build ] || held=$(du -s -BG "$STORE" | cut -f1 | tr -dc 0-9)
if [ "$(stat -c %d "$STORE")" = "$(stat -c %d "$WORK_ROOT")" ]; then
    enough $(( $(free_gb "$STORE") + held )) $(( need_store + need_work )) "$STORE and $WORK_ROOT"
else
    [ "$need_store" = 0 ] || enough $(( $(free_gb "$STORE") + held )) "$need_store" "$STORE"
    enough "$(free_gb "$WORK_ROOT")" "$need_work" "$WORK_ROOT"
fi
mkdir -p "$O" "$W/tmp" || exit 2
trap 'rm -rf -- "${W:?}"' EXIT
cd "$O" || exit 2  # the engine writes its log folder into the working directory

CP="$(find "$HERE/lib" -name '*.jar' | LC_ALL=C sort | tr '\n' ':')"
R="$O/results.jsonl"; ST="$O/statuses.tsv"; : > "$ST"
printf '{"arm":"all","phase":"meta","label":"%s","set":"%s","group":"%s","batch":%s,"rep":%s}\n' "$OUT" "$SET" "$GROUP" "${BATCH:-null}" "$REP" > "$R"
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
    -Darcadedb.vectorIndex.graphBuildParallelism=$BUILD_THREADS -XX:+ExitOnOutOfMemoryError)
[ -z "$NATIVE_MB" ] || options+=(-Darcadedb.vectorIndex.nativeMaxRAM=$NATIVE_MB)
CACHE_MB=""  # the page cache of a leastsearchcache try
# the smoke would wait 15 s for the idle timer after each of its writes
[ "$SIZE" != 20k ] || options+=(-Darcadedb.vectorIndex.inactivityRebuildTimeoutMs=2000)

# arm_limit ARM STEP WHAT: a limit the arm reached is its result; one reached in the build holds for every later label
arm_limit() {
    printf '{"arm":"%s","phase":"limit","step":"%s","what":"%s"}\n' "$1" "$2" "$3" >> "$R"
    [ "$GROUP" != build ] || { mkdir -p "$STORE/$1" && echo "$3" > "$STORE/$1/limit"; }
}
# whether the scope reached its own memory limit and the kernel killed for it; a kill by a person, or for the host's memory, is neither
oom_killed() { awk '$1 == "oom" && $2 > 0 { full = 1 } $1 == "oom_kill" && $2 > 0 { killed = 1 } END { exit !(full && killed) }' "$1" 2>/dev/null; }
# kit NAME MODE [key=value ...]: one process, its status in statuses.tsv and in VERDICT
kit() {
    local name=$1 mode=$2 start=$SECONDS code verdict what="" a; shift 2
    # a shell stays in the scope to keep its memory.events, which go with the scope; on TERM, which systemd sends the scope after an OOM kill,
    # it waits for its child all the same
    systemd-run --user --scope -q ${SCOPE_SLICE:+--slice="$SCOPE_SLICE"} -p MemoryMax="$MEM" -p MemorySwapMax=0 -- bash -c '
        events=$0; cg=; while IFS= read -r line; do case $line in 0::*) cg=${line#0::} ;; esac; done < /proc/self/cgroup
        trap : TERM; "$@"; code=$?
        while read -r key value; do echo "$key $value"; done < "/sys/fs/cgroup$cg/memory.events" > "$events"; exit $code' "$O/$name.events" timeout -k 30 "$LIMIT" "$J/java" -Xms"$HEAP" -Xmx"$HEAP" \
        -XX:+AlwaysPreTouch -XX:ActiveProcessorCount=4 "${options[@]}" ${CACHE_MB:+-Darcadedb.maxPageRAM=$CACHE_MB} -cp "$CP" com.arcadedb.index.vector.diskann.kit.KitE "$mode" out="$R" base="$BASE" queries="$QUERIES" \
        threads=4 q=$Q warm=$WARM seconds=$SECS n=$N degree=$DEGREE beam=$BEAM bits_key=graphCodeBits similarity=COSINE row_bits=32 selfsample=2000 "$@" > "$O/$name.log" 2>&1
    code=$?
    if [ "$code" = 0 ]; then verdict=ok
    else
        verdict="FAILED (exit $code)"
        if [ "$code" = 124 ] || { [ "$code" = 137 ] && [ $((SECONDS - start)) -ge "$LIMIT" ]; }; then what="over $LIMIT s"
        elif grep -q 'java\.lang\.OutOfMemoryError' "$O/$name.log" || { [ "$code" = 137 ] && oom_killed "$O/$name.events"; }; then what="out of memory"; fi
        # a step of one arm; rows and truth belong to all of them
        for a in "${ARMS[@]}"; do
            [ -n "$what" ] && [[ "$name" == *-"$a" ]] || continue
            verdict="RESULT ($what)"; arm_limit "$a" "$name" "$what"
        done
    fi
    VERDICT=$verdict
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
    [ "$GROUP" = build ] || { note rows "FAILED (run $PREFIX$SIZE-build-r$REP first)"; return 1; }
    rm -rf -- "${STORE:?}/rows"; mkdir -p "$ROWS" && kit rows rows db="$ROWS/db" rids="$ROWS/rids" && touch "$ROWS/done"
}
db_of() {
    DB="$STORE/$1/db"
    if [ -e "$STORE/$1/limit" ]; then
        # once in a label: the step that hit the limit has recorded it already
        grep -qF "\"arm\":\"$1\",\"phase\":\"limit\"" "$R" || { arm_limit "$1" "build-r$REP" "$(cat "$STORE/$1/limit")"; note "db-$1" "RESULT ($(cat "$STORE/$1/limit"), in the build)"; }
        return 1
    fi
    [ -e "$STORE/$1/done" ] || { note "db-$1" "FAILED (run $PREFIX$SIZE-build-r$REP first)"; return 1; }
}

# the pairs of each set: point, the two arms whose ceilings set the target, and every arm tuned to it
PAIRS='["int8", "jvector-int8", "diskann-8", ["jvector-float", "jvector-int8", "diskann-8"]],
           ["binary", "jvector-binary", "diskann-1", ["jvector-binary", "diskann-1"]]'
[ "$SET" != float ] || PAIRS='["float", "jvector-float", "diskann-32", ["jvector-float", "diskann-32"]]'
# each pair's target: .97, or, when one side's recall at any effort stays below it, the lower ceiling rounded down to two decimals
targets() {
    local lines
    # an arm that reached a limit has no ceiling: the other side's alone sets the pair's target
    lines="$(jq -s -c 'def ceiling($a): (map(select(.phase == "ceiling" and .arm == $a)) | last.recall)
            // (if any(.[]; .phase == "limit" and .arm == $a) then null else error("no ceiling of \($a)") end);
        . as $all
        | ('"$PAIRS"') as [$point, $a, $b, $arms]
        | ($all | ceiling($a)) as $x | ($all | ceiling($b)) as $y | ([$x, $y] | map(values) | min) as $low
        | {arm: "all", phase: "target", point: $point, recall: (if $low == null or $low >= 0.97 then 0.97 else (($low * 100 + 1e-9 | floor) / 100) end),
           arms: $arms, ceilings: {($a): $x, ($b): $y}}' "$R")" || return 1
    printf '%s\n' "$lines" >> "$R"
}
build_all() {
    local a truth="$ROWS/truth-$Q"
    for a in "${order[@]}"; do
        rm -rf -- "${STORE:?}/${a:?}"
        fresh "$ROWS/db" && kit "build-$a" build arm="$a" db="$W/db" || continue
        # a graph that does not fit in memory is not built or not saved, and searches then compare every row
        if jq -es --arg a "$a" 'any(.[]; .arm == $a and .phase == "build" and (.graph_saved | not))' "$R" > /dev/null; then
            arm_limit "$a" "build-$a" "no graph saved"; note "graph-$a" "RESULT (no graph saved)"
        else mkdir -p "$STORE/$a" && mv "$W/db" "$STORE/$a/db" && touch "$STORE/$a/done"; fi
    done
    [ -e "$truth.done" ] || { kit truth truth truth="$truth" && touch "$truth.done"; } || return 1
    for a in "${order[@]}"; do
        [[ " ${QUANT[*]} " != *" $a "* ]] || { db_of "$a" && fresh "$DB" && kit "ceiling-$a" ceiling arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; }
    done
    targets || { note targets "FAILED (a ceiling is missing)"; return 1; }
    for a in "${order[@]}"; do db_of "$a" && fresh "$DB" && kit "tune-$a" tune arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; done
    jq -c 'select(.phase == "target" or .phase == "effort")' "$R" > "$STORE/efforts.jsonl"
}

# what a try with a smaller heap is judged by: the time of the build, or searches a second with 4 threads. No speed for searches that read
# stored vectors with rescoring off: they did not measure the arm's walk
speed() {
    case "$1" in
        build) jq -r --arg a "$2" 'select(.arm == $a and .phase == "build" and .graph_saved) | .complete_seconds' "$3" | tail -1 ;;
        search|searchcache) jq -rs --arg a "$2" 'if $a != "jvector-float" and any(.[]; .arm == $a and .phase == "recall" and .stored_vectors_read > 0) then empty
            else map(select(.arm == $a and .phase == "search" and .threads == 4)) | max_by(.effort).searches_per_second // empty end' "$3" ;;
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
        now=""; code=setup; VERDICT=""
        jq -c 'select(.phase == "meta" or .phase == "target" or .phase == "effort")' "$r_was" > "$seen" || return 1
        if [ "$task" = build ]; then fresh "$ROWS/db" || return 1; else fresh "$DB" || return 1; fi
        [ -z "$outside" ] || MEM="$(($1 + outside + 512))M"
        HEAP="${1}m"; R="$seen"; ST="$O/least-tries.tsv"  # a try with too little memory is no failure of the run
        [ "$task" != searchcache ] || CACHE_MB=$(($1 * 3 / 4))  # under the 80% above which the engine halves it
        start=$SECONDS
        if [ "$task" = build ]; then kit "least-build-$1-$a" build arm="$a" db="$W/db"
        else kit "least-search-$1-$a" search arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; fi
        code=$?; now="$(speed "$task" "$a" "$seen")"; HEAP=$heap_was; MEM=$mem_was; R=$r_was; ST=$st_was; CACHE_MB=""; return $code
    }
    if ! attempt "$high" || [ -z "$now" ]; then
        # of this attempt only: a build that ended well may still have saved no graph, which its record says
        if [ "$task" = build ] && [ "$VERDICT" = ok ] && jq -es --arg a "$a" 'any(.[]; .arm == $a and .phase == "build" and (.graph_saved | not))' "$seen" > /dev/null; then
            VERDICT="RESULT (no graph saved)"
        fi
        case "$VERDICT" in
            RESULT*) arm_limit "$a" "least-$task-$a" "with the full heap: ${VERDICT#RESULT }"; note "least-$task-$a" "$VERDICT" ;;
            *) note "least-$task-$a" "FAILED (with the full heap)" ;;
        esac
        return 1
    fi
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
    local cache=null; [ "$task" != searchcache ] || cache=$((high * 3 / 4))  # null: the engine's default
    printf '{"arm":"%s","phase":"least","task":"%s","heap_mb":%s,"or_less":%s,"outside_mb":%s,"total_mb":%s,"speed_full":%s,"speed_at":%s,"page_cache_mb":%s}\n' "$a" "$task" "$high" \
        "$ceiling" "$outside" "$((high + outside + 512))" "$full" "$at" "$cache" >> "$R"
    note "least-$task-$a" ok
}

run() {
    local a truth
    rows_of || return 1
    truth="$ROWS/truth-$Q"
    [ "$GROUP" = build ] || cat "$STORE/efforts.jsonl" >> "$R"
    case "$GROUP" in
        build) build_all || return 1 ;;
        search) for a in "${order[@]}"; do db_of "$a" && fresh "$DB" && kit "search-$a" search arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth"; done ;;
        rescore) for a in "${QUANT[@]}"; do db_of "$a" && fresh "$DB" && kit "rescore-$a" search arm="$a" db="$W/db" rids="$ROWS/rids" truth="$truth" rescore=true; done ;;
        insert)
            for a in "${order[@]}"; do
                db_of "$a" && fresh "$DB" && kit "insert-$a" write arm="$a" db="$W/db" rids="$ROWS/rids" op=insert batch="$BATCH" settle=$SETTLE || continue
                if jq -es --arg a "$a" 'any(.[]; .arm == $a and .phase == "write" and (.settled | not))' "$R" > /dev/null; then
                    arm_limit "$a" "insert-$a" "did not catch up in $SETTLE s"; note "settle-$a" "RESULT (did not catch up in $SETTLE s)"
                fi
            done ;;
        leastbuild|leastsearch|leastsearchcache)
            [ "$SIZE" = 20k ] || { WARM=5; SECS=5; }
            for a in "${LEAST[@]}"; do least "${GROUP#least}" "$a"; done ;;
    esac
    return 0  # what an arm did not get through is in statuses.tsv
}
run || note run "FAILED (stopped early)"

T1=$(throttled); ELAPSED=$((SECONDS - S0)); [ "$ELAPSED" -gt 0 ] || ELAPSED=1
# outside causes only: the processor slowed itself for heat during more than 5% of the run
PCT=$(awk -v d=$((T1 - T0)) -v s=$ELAPSED 'BEGIN { printf "%.1f", d / (s * 10) }')
HOT=$(awk -v p="$PCT" 'BEGIN { print (p > 5 ? "true" : "false") }')
why="$(awk -F'\t' '$2 != "ok" && $2 !~ /^RESULT/ { print $1 ": " $2; exit }' "$ST")"
# what must have come out
if [ -z "$why" ]; then
    why="$(jq -rs --arg g "$GROUP" --arg least "${LEAST[*]-}" --arg arms "${ARMS[*]}" --arg quant "${QUANT[*]}" '
        # every arm of the list has a line of this phase, or a limit it reached
        def lacks(p; $list): (($list | split(" ")) - map(select(.phase == p or .phase == "limit") | .arm)) | length > 0;
        def read(on): any(.[]; .phase == "recall" and .arm != "jvector-float" and .rescore == on and (.stored_vectors_read > 0) != on);
        if $g == "build" then (if lacks("build"; $arms) then "not every arm built"
            elif lacks("ceiling"; $quant) then "not every ceiling" elif lacks("effort"; $arms) then "not every arm was tuned" else "" end)
        elif $g == "search" then (if lacks("recall"; $arms) then "not every arm scored searches" elif read(false) then "a search with rescoring off read stored vectors" else "" end)
        elif $g == "rescore" then (if lacks("recall"; $quant) then "not every arm scored searches" elif read(false) then "a search with rescoring off read stored vectors"
            elif read(true) then "a search with rescoring on read no stored vector" else "" end)
        elif $g == "insert" then (if lacks("write"; $arms) then "not every arm inserted" elif any(.[]; .phase == "write" and .rows_expected != .rows_counted) then "rows are missing"
            else "" end)
        else (if lacks("least"; $least) then "not every smallest heap" else "" end) end' "$R")" || why="the results cannot be read"
fi
ok=true; [ -z "$why" ] || ok=false
printf '{"arm":"all","phase":"verdict","ok":%s,"throttled":%s,"throttled_percent":%s,"seconds":%s}\n' "$ok" "$HOT" "$PCT" "$ELAPSED" >> "$R"
{ echo "# DiskANN3 beside JVector inside ArcadeDB: $OUT"
  echo
  cat "$O/host.txt"
  echo "thermal throttling: ${PCT}% of $ELAPSED s; heap $HEAP, $MEM for each process, native graph limit ${NATIVE_MB:-default}${NATIVE_MB:+ MB}"
  echo
  awk -F'\t' '{ print "- " $1 ": " $2 ", " $3 " s" }' "$ST"
  jq -rn -f "$HERE/tables.jq" --arg mode label "$R" || { ok=false; why="${why:-the table failed}"; }
  echo
  if [ "$ok" = false ]; then echo "INVALID $OUT (${why:-the table failed})"
  elif [ "$HOT" = true ]; then echo "VALID $OUT for memory, sizes, and recall; times NOT VALID (thermal throttling ${PCT}%)"
  else echo "VALID $OUT"; fi
} > "$O/summary.md"
tail -1 "$O/summary.md"
