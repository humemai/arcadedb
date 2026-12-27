#!/usr/bin/env bash
# run_ab.sh LABEL: kit g, DiskANN3 beside JVector inside ArcadeDB. A label runs once and gives LABEL/summary.md (verdict on its last line),
# LABEL/results.jsonl, and one log per process.
#
# LABEL is SIZE-GROUP[-OPTION...]-rN, for example 100k-build-r1; `smoke` alone runs every group on 2,000 rows.
#   SIZE    smoke (2,000 rows), 100k, 1m, 10m (its groups that write load 8,000,000 rows: the file of vectors has 10,000,000)
#   GROUP   build    CREATE INDEX to a complete and saved graph: time, CPU, memory, sizes. Keeps its databases in store/ for the other groups
#           buildw   the same for the groups that write: without the inline arms, and with 8,000,000 rows at 10m
#           search   the recall curve, then searches at two common recalls with 1, 2, and 4 threads, and the memory after them
#           insert, update, delete   that kind of write with 1, 100, and 10,000 rows per commit, alone and beside a writer and a searcher;
#                    write is all three
#           churn    recall and lost rows after many changes
#           open     time to the first right answer after a close and after a kill, and the same database opened and never searched
#           filter   searches that 1, 10, and 50 percent of the rows pass
#           least    the smallest Java heap with which a build, and searches, still go at 80% of their speed with the full heap, and the memory
#                    outside the heap then: what an index needs, as the peaks of the other groups count garbage that waits for a collection
#           all      all of them but least, not at 10m
#           clean    deletes what build and buildw of this size and repetition keep in store/
#   OPTION  caselaw, sift   another set of vectors than Cohere Wikipedia (768 dimensions, cosine): Caselaw (1,536, cosine; up to 1m), SIFT (128,
#                           Euclidean; the first rows of BIGANN, so at 1m not the set called SIFT1M)
#           half       the rows hold 16-bit vectors (FLOAT16)
#           float, 8bit, 4bit, 2bit, 1bit   only the arms whose walk is scored on that (several may be given)
#           noinline   without the arms that keep the vectors in the JVector graph file
#           bNNN       a build beam of NNN for every arm (100 without it)
#           native     JVector with its native library (arcadedb.vectorIndex.nativeVectorization)
#           tN         a build with N threads (4 without it)
#   rN      the repetition: the order of the arms turns with it
# Builds of one size, beam, number of threads, and repetition share store/: run them one after the other, and the groups that use them after them.
# A group that finds no database of its size, beam, threads, and repetition in store/ makes its own and deletes it.
#
# Exit 0: the job ran to its end (an arm that failed is in the verdict), 2: usage, or a host that cannot run it.
# May be set: JAVA (a JDK 25 bin folder), DATA (the folder of the vector files), WORK (on a disk), SCOPE_SLICE, HEAP, MEM, LIMIT (seconds per
# process), BITS_KEY (the METADATA key that sets the bits of a DiskANN3 code).
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; OUT="${1:-${OUT:-}}"
J="${JAVA:-$HOME/build-scratch/study-106-20261123/jdk25/bin}"
DATA="${DATA:-$HOME/build-scratch/mmdb-data/vectors}"; SET=cohere; ROW_BITS=32
BITS_KEY="${BITS_KEY:-graphCodeBits}"
DEGREE=32; BEAM=100; BUILD_THREADS=4; REP=1; NATIVE=false; INLINE=true; WIDTHS=""; GROUP=""
usage() { echo "label $OUT: $1. See the head of run_ab.sh" >&2; exit 2; }
[[ "$OUT" =~ ^[a-z0-9]+(-[a-z0-9]+)*$ ]] || usage "not a label"
IFS=- read -ra parts <<< "$OUT"
SIZE="${parts[0]}"
for part in "${parts[@]:1}"; do
    case "$part" in
        r[1-9]) REP="${part#r}" ;;
        float) WIDTHS+=" float" ;;
        [1248]bit) WIDTHS+=" ${part%bit}" ;;
        caselaw|sift) SET="$part" ;;
        half) ROW_BITS=16 ;;
        noinline) INLINE=false ;;
        native) NATIVE=true ;;
        t[1248]) BUILD_THREADS="${part#t}" ;;
        b[1-9]*) BEAM="${part#b}"; [[ "$BEAM" =~ ^[0-9]+$ ]] || usage "$part is no beam" ;;
        build|buildw|search|write|insert|update|delete|churn|open|filter|least|all|clean) [ -z "$GROUP" ] || usage "two groups"; GROUP="$part" ;;
        *) usage "$part is unknown" ;;
    esac
done
[ "$OUT" != smoke ] || GROUP=all
# seconds: warm-up, one search measurement, the wait for a rebuild, the same after each size of commit
case "$SIZE" in
    smoke) N=2000; heap=2g; mem=5G; limit=1800; Q=1000; WARM=1; SECS=1; SETTLE=120; SELF=2000; OPENS="close-0 close-500 kill-500 kill-1000 kill-2000" ;;
    100k) N=100000; heap=4g; mem=10G; limit=21600; Q=2000; WARM=10; SECS=15; SETTLE=1800; SELF=20000 ;;
    1m) N=1000000; heap=16g; mem=30G; limit=86400; Q=2000; WARM=30; SECS=30; SETTLE=14400; SELF=5000 ;;
    10m) N=10000000; heap=31g; mem=50G; limit=259200; Q=1000; WARM=120; SECS=60; SETTLE=0; SELF=2000 ;;
    *) usage "$SIZE is no size" ;;
esac
OPENS="${OPENS:-close-0 close-10000 kill-1000 kill-10000 kill-100000}"
RATIO=1.0; POINTS=5
case "$GROUP" in
    build|search|filter|clean) ;;
    buildw|write|insert|update|delete|churn|open|least) INLINE=false; [ "$SIZE" != 10m ] || { N=8000000; RATIO=0.35; } ;;
    all) [ "$SIZE" != 10m ] || usage "no all at 10m" ;;
    *) usage "no group" ;;
esac
case "$GROUP" in
    all) GROUPS_RUN="build search insert update delete churn open filter" ;;
    write) GROUPS_RUN="insert update delete" ;;
    buildw) GROUPS_RUN=build ;;
    *) GROUPS_RUN="$GROUP" ;;
esac
HEAP="${HEAP:-$heap}"; MEM="${MEM:-$mem}"; LIMIT="${LIMIT:-$limit}"
SIMILARITY=COSINE
case "$SET" in
    cohere) DIM=768; BASE="$DATA/wiki-cohere-768/wikipedia_base_prefix10M.bin"; [ "$SIZE" != smoke ] || BASE="$DATA/wiki-cohere-768/wikipedia_base_prefix1M.bin"
        QUERIES="$DATA/wiki-cohere-768/wikipedia_query.bin"; ABOUT="768 dimensions (Cohere Wikipedia, cosine)" ;;
    caselaw) [ "$SIZE" != 10m ] || usage "Caselaw has 7.4 million rows"
        DIM=1536; BASE="$DATA/caselaw-1536/caselaw_base_embeddings.bin"; [ "$SIZE" != smoke ] || BASE="$DATA/caselaw-1536/caselaw_base_prefix1M.bin"
        QUERIES="$DATA/caselaw-1536/caselaw_query_embeddings.bin"; ABOUT="1,536 dimensions (Caselaw, cosine)" ;;
    sift) DIM=128; SIMILARITY=EUCLIDEAN; BASE="$DATA/bigann-128/base_prefix10M.u8bin"
        QUERIES="$DATA/bigann-128/query.public.10K.u8bin"; ABOUT="128 dimensions (SIFT, the first rows of BIGANN, Euclidean)" ;;
esac
ABOUT+=", $ROW_BITS-bit floats in the rows"
STORE="$HERE/store/$SET$ROW_BITS-$N-b$BEAM-t$BUILD_THREADS-r$REP"
O="$HERE/$OUT"; [ ! -e "$O" ] || { echo "$O exists: a label runs once" >&2; exit 2; }
if [ "$GROUP" = clean ]; then
    mkdir -p "$O" || exit 2
    { echo "# clean $OUT"; echo; for s in "$STORE" $([ "$SIZE" != 10m ] || echo "$HERE/store/$SET$ROW_BITS-8000000-b$BEAM-t$BUILD_THREADS-r$REP"); do
        if [ -d "$s" ]; then du -sh "$s" && rm -rf -- "$s" && echo "deleted"; else echo "$s is not there"; fi; done; echo; echo "VALID $OUT"; } > "$O/summary.md"
    tail -1 "$O/summary.md"; exit 0
fi
for f in "$J/java" "$BASE" "$QUERIES" "$HERE/lib/libarcadedb_diskann.so"; do [ -e "$f" ] || { echo "missing $f" >&2; exit 2; }; done
systemd-run --user --scope -q true || { echo "no systemd --user scope on this host: the memory limit per arm needs one" >&2; exit 2; }
W="${WORK:-$HERE/work}/$OUT"; [ ! -e "$W" ] || { echo "$W exists" >&2; exit 2; }

# the arms, turned by the repetition, so that no arm always runs first or on a machine an earlier one has heated
all=(diskann-8 jvector-int8 jvector-float diskann-1 jvector-binary jvector-float-inline diskann-4 jvector-int8-inline diskann-2)
arms=()
for (( i = 0; i < ${#all[@]}; i++ )); do
    a="${all[$(( (i + (REP - 1) * 3) % ${#all[@]} ))]}"
    case "$a" in
        jvector-float*) width=float ;;
        jvector-int8*) width=8 ;;
        jvector-binary) width=1 ;;
        *) width="${a#diskann-}" ;;
    esac
    [[ "$a" != *-inline ]] || [ "$INLINE" = true ] || continue
    [ -z "$WIDTHS" ] || [[ " $WIDTHS " == *" $width "* ]] || continue
    arms+=("$a")
done

# with 768 dimensions 3.3 KB a row in the rows, up to 3.3 KB more in an index; the kept databases of a build, one copy at work, and the rows
copies=3; [[ " $GROUPS_RUN " != *" build "* ]] || copies=$(( ${#arms[@]} + 2 ))
need=$(( N / 1000 * (5 * DIM / 768 + 1) * copies / 1000 + 2 )); free=$(df -BG --output=avail "$HERE" | tail -1 | tr -dc 0-9)
[ "$free" -gt "$need" ] || { echo "$need GB of disk needed, $free free" >&2; exit 2; }
mkdir -p "$O" "$W/tmp" || exit 2
trap 'rm -rf -- "$W"' EXIT
cd "$O" || exit 2  # the engine writes its log folder into the working directory

CP="$(find "$HERE/lib" -name '*.jar' | sort | tr '\n' ':')"
R="$O/results.jsonl"; : > "$R"; ST="$O/statuses.tsv"; : > "$ST"
throttled() { cat /sys/devices/system/cpu/cpu0/thermal_throttle/package_throttle_total_time_ms 2>/dev/null || echo 0; }
T0=$(throttled); S0=$SECONDS
{ echo "host: $(uname -r), $(nproc --all) threads, $(free -g | awk '/^Mem/ {print $2 " GiB, " $7 " available"}'), cores allowed $(awk '/^Cpus_allowed_list/ {print $2}' /proc/self/status)  "
  echo "start: $(date -u +%FT%TZ), load $(cut -d' ' -f1-3 /proc/loadavg)  "
  echo "java: $("$J/java" -version 2>&1 | head -1)  "
  cat "$HERE/lib/BUILD"
  [ "$NATIVE" = false ] || echo "JVector runs with its native library (arcadedb.vectorIndex.nativeVectorization)"; } > "$O/host.txt"
options=(--add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Djava.io.tmpdir="$W/tmp" -Darcadedb.diskann.library="$HERE/lib/libarcadedb_diskann.so"
    -Darcadedb.vectorIndex.graphBuildParallelism=$BUILD_THREADS -Darcadedb.vectorIndex.nativeVectorization=$NATIVE)
# the smoke would wait 15 s for the idle timer after each of its writes
[ "$SIZE" != smoke ] || options+=(-Darcadedb.vectorIndex.inactivityRebuildTimeoutMs=2000)

# kit NAME MODE [key=value ...]: one process, its status in statuses.tsv. 3: this build has no such arm. A planned kill is 137 and no failure
kit() {
    local name=$1 mode=$2 start=$SECONDS code verdict; shift 2
    systemd-run --user --scope -q ${SCOPE_SLICE:+--slice="$SCOPE_SLICE"} -p MemoryMax="$MEM" -p MemorySwapMax=0 -- timeout -k 30 "$LIMIT" "$J/java" -Xms"$HEAP" -Xmx"$HEAP" \
        -XX:+AlwaysPreTouch -XX:ActiveProcessorCount=4 "${options[@]}" -cp "$CP" com.arcadedb.index.vector.diskann.kit.KitE "$mode" out="$R" base="$BASE" queries="$QUERIES" \
        threads=4 q=$Q warm=$WARM seconds=$SECS n=$N degree=$DEGREE beam=$BEAM bits_key="$BITS_KEY" similarity=$SIMILARITY row_bits=$ROW_BITS selfsample=$SELF "$@" > "$O/$name.log" 2>&1
    code=$?
    case "$code" in
        0) verdict=ok ;;
        3) verdict="not in this build" ;;
        124) verdict="FAILED (over $LIMIT s)" ;;
        137) if [[ "$name" == prepare-*-kill-* ]] && grep -qa '"phase":"prepared"' "$O/$name.log"; then verdict="killed as planned"; code=0; else verdict="FAILED (killed, out of memory?)"; fi ;;
        *) verdict="FAILED (exit $code)" ;;
    esac
    printf '%s\t%s\t%s\n' "$name" "$verdict" $((SECONDS - start)) | tee -a "$ST"
    return $code
}
# one number of the last process of an arm: the seconds of its build, if it saved its graph, or its searches per second with 4 threads at
# the higher of the two recalls
speed() {
    case "$1" in
        build) jq -r --arg a "$2" 'select(.arm == $a and .phase == "build" and .graph_saved) | .complete_seconds' "$3" | tail -1 ;;
        search) jq -rs --arg a "$2" 'map(select(.arm == $a and .phase == "search" and .threads == 4)) | max_by(.effort).searches_per_second // empty' "$3" ;;
    esac
}
# least TASK ARM: halves the range between a heap that is enough and one that is not, on a scale of ratios, until they are 10% apart
least() {
    local task=$1 a=$2 high low mid heap_was=$HEAP limit_was=$LIMIT r_was=$R st_was=$ST full code now start took seen="$W/least.jsonl" db best
    case "$HEAP" in *g) high=$(( ${HEAP%g} * 1024 )) ;; *m) high=${HEAP%m} ;; *) note "least-$task-$a" "FAILED (heap $HEAP)"; return 1 ;; esac
    low=64
    attempt() {
        now=""; code=setup
        jq -c 'select(.phase | IN("build", "search", "memory") | not)' "$r_was" > "$seen" || return 1
        if [ "$task" = build ]; then fresh "$ROWS/db" || return 1; else get_arm "$a" "" && fresh "$DB" || return 1; fi
        HEAP="${1}m"; R="$seen"; ST="$O/least-tries.tsv"  # a try with too little memory is no failure of the run
        start=$SECONDS
        if [ "$task" = build ]; then kit "least-build-$1-$a" build arm="$a" db="$W/db"
        else kit "least-search-$1-$a" search arm="$a" db="$W/db" rids="$ROWS/rids" truth="$TRUTH"; fi
        code=$?; now="$(speed "$task" "$a" "$seen")"; HEAP=$heap_was; R=$r_was; ST=$st_was; return $code
    }
    keep() { best="$(jq -r --arg a "$a" --arg p "$([ "$task" = build ] && echo build || echo memory)" 'select(.arm == $a and .phase == $p) | .peak_outside_heap_bytes' "$seen" | tail -1)"; }
    if ! attempt "$high" || [ -z "$now" ]; then
        [ "${code:-1}" != 3 ] || { note "least-$task-$a" "not in this build"; return 0; }
        note "least-$task-$a" "FAILED (with the full heap)"; return 1
    fi
    took=$((SECONDS - start)); full=$now; keep; local at=$now; LIMIT=$((3 * took + 30)); [ $LIMIT -lt $limit_was ] || LIMIT=$limit_was
    while awk -v h=$high -v l=$low 'BEGIN { exit !(h > l * 1.1) }'; do
        mid=$(awk -v h=$high -v l=$low 'BEGIN { printf "%d", sqrt(h * l) }')
        if attempt "$mid" && [ -n "$now" ] && awk -v t="$task" -v f="$full" -v n="$now" 'BEGIN { exit !(t == "build" ? n <= f / 0.8 : n >= f * 0.8) }'; then
            high=$mid; at=$now; keep
        elif [ "$code" = setup ]; then LIMIT=$limit_was; note "least-$task-$a" "FAILED (no database for a try)"; return 1
        else low=$mid; fi
    done
    LIMIT=$limit_was
    [ "$low" != 64 ] || high="$high or less"  # no try was too small
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$task" "$a" "$high" "$(( ${best:-0} / 1000000 ))" "$full" "$at" >> "$O/least.tsv"
    note "least-$task-$a" ok
}
note() { printf '%s\t%s\t0\n' "$1" "$2" | tee -a "$ST"; }
# the files on the disk and out of the file cache, so that every arm reads, and is charged for, its own pages
cold() { sync -f "$1" && find "$1" -type f -exec sh -c 'for f; do dd if="$f" iflag=nocache count=0 status=none; done' sh {} +; }
fresh() { rm -rf -- "$W/db" && cp -r "$1" "$W/db" && cold "$W/db"; }

# where new databases go: a build keeps them
KEEP="$W/own"; [[ " $GROUPS_RUN " != *" build "* ]] || KEEP="$STORE"
mkdir -p "$KEEP" || exit 2
ROWS=""
get_rows() {
    local d
    for d in "$STORE/rows" "$KEEP/rows"; do [ ! -e "$d/done" ] || { ROWS="$d"; return 0; }; done
    d="$KEEP/rows"; rm -rf -- "$d"; mkdir -p "$d" || return 1
    kit rows rows db="$d/db" rids="$d/rids" && touch "$d/done" && ROWS="$d"
}
# the database with the index of an arm in DB, built and measured here when store/ has none
get_arm() {
    local a=$1 d
    [ "$2" = measure ] || for d in "$STORE/$a" "$KEEP/$a"; do [ ! -e "$d/done" ] || { DB="$d/db"; return 0; }; done
    d="$KEEP/$a"
    fresh "$ROWS/db" && kit "build-$a" build arm="$a" db="$W/db" || return $?
    rm -rf -- "$d" && mkdir -p "$d" && mv "$W/db" "$d/db" && touch "$d/done" && DB="$d/db"
}
drop_arm() { local a left=(); for a in "${arms[@]}"; do [ "$a" = "$1" ] || left+=("$a"); done; arms=("${left[@]}"); }
start_arms="$(IFS=,; echo "${arms[*]}")"

run() {
    local a op batch end one settle writers=()
    get_rows || return 1
    # an arm without a database takes no part in what follows
    for a in "${arms[@]}"; do
        get_arm "$a" "$([[ " $GROUPS_RUN " != *" build "* ]] || echo measure)" || drop_arm "$a"
    done
    [ "${#arms[@]}" -gt 0 ] || return 1
    [ "$GROUPS_RUN" != build ] || return 0

    TRUTH="$ROWS/truth-$Q"
    [ -e "$TRUTH.done" ] || { kit truth truth truth="$TRUTH" && touch "$TRUTH.done"; } || return 1
    for a in "${arms[@]}"; do get_arm "$a" "" && fresh "$DB" && kit "curve-$a" curve arm="$a" db="$W/db" rids="$ROWS/rids" truth="$TRUTH"; done
    kit match match || return 1
    for a in "${arms[@]}"; do get_arm "$a" "" && fresh "$DB" && kit "tune-$a" tune arm="$a" db="$W/db" rids="$ROWS/rids" truth="$TRUTH"; done
    for a in "${arms[@]}"; do [[ "$a" == *-inline ]] || writers+=("$a"); done

    for group in $GROUPS_RUN; do
        case "$group" in
            least)
                [ "$SIZE" = smoke ] || { WARM=5; SECS=5; }
                for a in "${arms[@]}"; do least build "$a"; least search "$a"; done ;;
            search|filter)
                for a in "${arms[@]}"; do get_arm "$a" "" && fresh "$DB" && kit "$group-$a" "$group" arm="$a" db="$W/db" rids="$ROWS/rids" truth="$TRUTH"; done ;;
            insert|update|delete)
                for batch in 1 100 10000; do
                    # every wait is a whole rebuild of the JVector graph: one per kind of write at 1m
                    settle=$SETTLE; [ "$SIZE" != 1m ] || [ "$batch" = 100 ] || settle=0
                    for a in "${writers[@]}"; do
                        get_arm "$a" "" && fresh "$DB" && kit "$group-$batch-$a" write arm="$a" db="$W/db" rids="$ROWS/rids" op="$group" batch=$batch settle=$settle
                    done
                done ;;
            churn)
                for a in "${writers[@]}"; do get_arm "$a" "" && fresh "$DB" && kit "churn-$a" churn arm="$a" db="$W/db" rids="$ROWS/rids" ratio=$RATIO points=$POINTS settle=$SETTLE; done ;;
            open)
                for one in $OPENS; do
                    end="${one%-*}"
                    settle=$SETTLE; [ "$SIZE" != 1m ] || [ "$one" = kill-100000 ] || settle=0
                    # JVector leaves so few rows outside its graph for good, and scans them in every search
                    [ "$one" != kill-1000 ] || settle=0
                    for a in "${writers[@]}"; do
                        get_arm "$a" "" && fresh "$DB" && kit "prepare-$a-$one" prepare arm="$a" db="$W/db" rids="$ROWS/rids" added="$W/added" end="$end" rows="${one#*-}" &&
                            cold "$W/db" && kit "open-$a-$one" open arm="$a" db="$W/db" rids="$ROWS/rids" added="$W/added" end="$end" rows="${one#*-}" settle=$settle right=$((LIMIT / 2))
                    done
                done
                for one in 0 100; do
                    for a in "${writers[@]}"; do get_arm "$a" "" && fresh "$DB" && kit "still-$one-$a" still arm="$a" db="$W/db" rids="$ROWS/rids" rows=$one; done
                done ;;
        esac
    done
    return 0  # an arm that failed is in statuses.tsv
}
run || note run "FAILED (stopped before its groups)"

T1=$(throttled); ELAPSED=$((SECONDS - S0)); [ "$ELAPSED" -gt 0 ] || ELAPSED=1
# outside causes only: the processor slowed itself for heat during more than 5% of the run
PCT=$(awk -v d=$((T1 - T0)) -v s=$ELAPSED 'BEGIN { printf "%.1f", d / (s * 10) }')
cp "$ST" "$ST.final"
HEAP_WAS=$HEAP; HEAP=1g
kit summary summary set="$ABOUT" summary="$O/summary.md" label="$OUT" groups="${GROUPS_RUN// /,}" arms="$start_arms" host="$O/host.txt" statuses="$ST.final" throttled="$PCT" elapsed="$ELAPSED" \
    heap="$HEAP_WAS" memory="$MEM" build_threads=$BUILD_THREADS rep="$REP" opens="${OPENS// /,}" points=$POINTS ||
    { echo "# $OUT"; echo; cat "$ST"; echo; echo "INVALID $OUT (the summary failed, see summary.log)"; } > "$O/summary.md"
if [ -s "$O/least.tsv" ]; then
    { head -n -1 "$O/summary.md"; echo "## The smallest memory"; echo
      echo "The smallest heap with which the work still goes at 80% of its speed with $HEAP_WAS of heap (found to 10%), and the peak outside the heap then."; echo
      echo "| work | arm | heap MiB | outside MB | together MB | speed with the full heap | speed then |"; echo "|---|---|---|---|---|---|---|"
      awk -F'\t' '{ u = $1 == "build" ? " s" : " searches/s"; printf "| %s | %s | %s | %s | %d | %s | %s |\n", $1, $2, $3, $4, $3 * 1.048576 + $4, $5 u, $6 u }' "$O/least.tsv"
      echo; tail -1 "$O/summary.md"; } > "$O/summary.new" && mv "$O/summary.new" "$O/summary.md"
fi
tail -1 "$O/summary.md"
