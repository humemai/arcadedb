#!/usr/bin/env bash
# build.sh <out dir> [test]: the engine classes of this worktree, the native library, the module (and its test). No Maven.
# TEST names one test instead of all of them (class#method).
# Needs JDK 25 (JAVA_HOME), cargo, and the engine's dependency jars as a ':' list in DEPS_CP.
# LIBS: the output of native/build-platforms.sh, which goes into the module's jar; the test then takes its library from there.
set -euo pipefail
M="$(cd "$(dirname "$0")" && pwd)"; W="$(dirname "$M")"; O="${1:?out directory}"; J="${JAVA_HOME:?}/bin"; CP="${DEPS_CP:?}"
mkdir -p "$O"; O="$(cd "$O" && pwd)"
# uncommitted engine edits rebuild the jar too, and show in the name the kit records
rev="$(git -C "$W" rev-parse HEAD)"
[ -z "$(git -C "$W" status --porcelain -- engine)" ] || rev="$rev+$( { git -C "$W" diff HEAD -- engine; git -C "$W" status --porcelain -- engine
    # the diff leaves out new files: their content counts too
    (cd "$W" && git ls-files -z -o --exclude-standard -- engine | xargs -0r sha256sum); } | sha256sum | cut -c1-12)"
if [ ! -f "$O/engine.rev" ] || [ "$(cat "$O/engine.rev")" != "$rev" ]; then
    rm -rf -- "$O/engine" "$O/gen"; mkdir -p "$O/engine" "$O/gen"
    antlr="$(tr ':' '\n' <<< "$CP" | grep -E '/(antlr4|antlr4-runtime|antlr-runtime|ST4|treelayout|javax.json|icu4j)-[^/]*\.jar$' | tr '\n' ':')${ANTLR_CP:-}"
    for g in "$W"/engine/src/main/antlr4/com/arcadedb/query/*/grammar; do
        p="${g#"$W/engine/src/main/antlr4/"}"; mkdir -p "$O/gen/$p"
        for f in "$g"/*Lexer.g4 "$g"/*Parser.g4; do
            "$J/java" -Xmx1g -cp "$antlr" org.antlr.v4.Tool -visitor -listener -package "${p//\//.}" -lib "$O/gen/$p" -o "$O/gen/$p" "$f"
        done
    done
    find "$W/engine/src/main/java" "$O/gen" -name '*.java' > "$O/engine.sources"
    "$J/javac" -J-Xmx2g -source 21 -target 21 --add-modules jdk.incubator.vector --add-exports java.management/sun.management=ALL-UNNAMED -proc:none -nowarn -d "$O/engine" -cp "$CP" @"$O/engine.sources"
    cp -r "$W/engine/src/main/resources/." "$O/engine/"
    "$J/jar" --create --file "$O/arcadedb-engine.jar" -C "$O/engine" .
    echo "$rev" > "$O/engine.rev"
fi
(cd "$M/native" && CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$O/cargo}" cargo build --release --locked)
cp "${CARGO_TARGET_DIR:-$O/cargo}/release/libarcadedb_diskann.so" "$O/"
rm -rf -- "$O/module"; mkdir -p "$O/module"
"$J/javac" -J-Xmx1g --release 22 --add-modules jdk.incubator.vector -proc:none -Xlint:all,-incubating -d "$O/module" -cp "$O/arcadedb-engine.jar:$CP" $(find "$M/src/main/java" -name '*.java')
cp -r "$M/src/main/resources/." "$O/module/"
library=(-Darcadedb.diskann.library="$O/libarcadedb_diskann.so")
if [ -n "${LIBS:-}" ]; then
    mkdir -p "$O/module/META-INF/native/arcadedb-diskann"; cp -r "$LIBS/." "$O/module/META-INF/native/arcadedb-diskann/"; library=()
fi
"$J/jar" --create --file "$O/arcadedb-vector-diskann.jar" -C "$O/module" .
# what each part was built from: the commit checked out, and the last one that changed the part's own sources
part() { # NAME PATHSPEC...
    local name="$1" dirty=""; shift
    [ -z "$(git -C "$W" status --porcelain -- "$@")" ] || dirty=" WITH UNCOMMITTED CHANGES"
    echo "$name: built at $(git -C "$W" rev-parse HEAD)$dirty, sources last changed in $(git -C "$W" log -1 --format=%H -- "$@")"
}
KIT=vector-diskann/src/main/java/com/arcadedb/index/vector/diskann/kit; SIZES=vector-diskann/src/main/java/com/arcadedb/index/vector/VectorIndexSizes.java
{ part "engine (arcadedb-engine.jar)" engine
  part "native library (libarcadedb_diskann.so, ABI $(sed -n 's/^pub const DG_ABI_VERSION: u32 = \([0-9]*\);.*/\1/p' "$M/native/src/lib.rs"))" vector-diskann/native
  part "Java binding (arcadedb-vector-diskann.jar)" vector-diskann/src/main ":(exclude)$KIT" ":(exclude)$SIZES"
  part "measuring code (arcadedb-vector-diskann.jar)" "$KIT" "$SIZES"; } > "$O/parts"
[ "${2:-}" = test ] || exit 0
rm -rf -- "$O/test"; mkdir -p "$O/test/classes" "$O/test/tmp"
"$J/javac" -J-Xmx1g --release 25 -proc:none -nowarn -d "$O/test/classes" -cp "$O/arcadedb-vector-diskann.jar:$O/arcadedb-engine.jar:$CP" $(find "$M/src/test/java" -name '*.java') ${RUNNER:?a main class that runs named JUnit classes}
cp -r "$M/src/test/resources/." "$O/test/classes/"
# the limit ends a hang that the test's own cannot interrupt, so that it frees its slot
(cd "$O/test" && timeout -k 10 900 "$J/java" -Xmx1g -ea -Djava.io.tmpdir="$O/test/tmp" --enable-native-access=ALL-UNNAMED --add-modules jdk.incubator.vector "${library[@]}" \
    -cp "$O/arcadedb-vector-diskann.jar:$O/arcadedb-engine.jar:$O/test/classes:$CP" Run ${TEST:-com.arcadedb.index.vector.diskann.DiskAnnIndexTest com.arcadedb.index.vector.VectorFormsTest})
