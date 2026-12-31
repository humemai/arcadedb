#!/usr/bin/env bash
# make-kit.sh <build output of build.sh> <kit folder> [run_ab.sh|run_ab_e.sh|run_ab_fair.sh]: the kit a host runs; the script becomes its run_ab.sh. DEPS_CP as for build.sh. Test and script-language jars stay out.
set -euo pipefail
M="$(cd "$(dirname "$0")/.." && pwd)"; B="${1:?build output}"; K="${2:?kit folder}"
[ ! -e "$K" ] || { echo "$K exists" >&2; exit 2; }
mkdir -p "$K/lib"
tr ':' '\n' <<< "${DEPS_CP:?}" | grep -E '/(slf4j-api|disruptor|lz4-java|lucene-[a-z0-9-]+|s2-geometry-library-java|spatial4j|jts-core|gson|error_prone_annotations|jvector|commons-math3|agrona|snakeyaml|antlr4-runtime)-[0-9][^/]*\.jar$' |
    while read -r f; do cp "$f" "$K/lib/"; done
cp "$B/arcadedb-engine.jar" "$B/arcadedb-vector-diskann.jar" "$B/libarcadedb_diskann.so" "$K/lib/"
cp "$M/kit/${3:-run_ab.sh}" "$K/run_ab.sh"
cp "$M/NOTICE" "$M/LICENSE-DiskANN.txt" "$M/NOTICE-DiskANN.txt" "$K/"
# two spaces at the end: a line break in the summary
{ sed 's/$/  /' "$B/parts"
  echo "run_ab.sh: ${3:-run_ab.sh}, last changed in $(git -C "$M" log -1 --format=%H -- "kit/${3:-run_ab.sh}")$([ -z "$(git -C "$M" status --porcelain -- "kit/${3:-run_ab.sh}")" ] || echo " WITH UNCOMMITTED CHANGES")  "
  echo "DiskANN b5030451cabbba0bd66cc3f7155a0d99051317ce, x86-64 (AVX2 or AVX-512 chosen at run time); JVector $(basename "$K"/lib/jvector-*.jar .jar)  "; } > "$K/lib/BUILD"
sums=MANIFEST.sha256
# the fair comparison: its table program, its text, the hashes of its inputs, and sums that it checks itself before every label
if [ "${3:-}" = run_ab_fair.sh ]; then
    cp "$M/kit/tables.jq" "$M/kit/inputs.txt" "$K/"; cp "$M/kit/README-fair.md" "$K/README.md"; sums=SHA256SUMS
fi
(cd "$K" && find . -type f ! -name "$sums" | LC_ALL=C sort | xargs sha256sum > "$sums")
