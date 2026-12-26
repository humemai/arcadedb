#!/usr/bin/env bash
# try.sh WITH(1|0) MARCH
set -e
cd "$(dirname "$0")"; R=../src/main; P=:; case "$(uname -s)" in MINGW*|MSYS*) P=';';; esac
M=https://repo1.maven.org/maven2; g() { [ -f "$(basename "$1")" ] || curl -sfO "$M/$1"; }
g io/github/jbellis/jvector/4.0.2/jvector-4.0.2.jar; g org/graalvm/nativeimage/svm/25.0.2/svm-25.0.2.jar; g org/graalvm/compiler/compiler/25.0.2/compiler-25.0.2.jar
for x in collections word nativeimage; do g org/graalvm/sdk/$x/25.0.2/$x-25.0.2.jar; done
CP=jvector-4.0.2.jar; B=$CP$P; for j in svm compiler collections word nativeimage; do B="$B$j-25.0.2.jar$P"; done
rm -rf c; mkdir c; javac --release 21 -d c -cp $CP Check.java
A=()
if [ "$1" = 1 ]; then
  javac --release 21 -d c -cp "$B" $R/java/com/arcadedb/nativeimage/VectorKernels*.java
  mkdir -p c/com/arcadedb/nativeimage; cp $R/resources/com/arcadedb/nativeimage/vector-kernels.c c/com/arcadedb/nativeimage/
  E=org.graalvm.nativeimage.builder; A=(--features=com.arcadedb.nativeimage.VectorKernelsFeature)
  for p in $E/com.oracle.svm.core $E/com.oracle.svm.core.option $E/com.oracle.svm.hosted $E/com.oracle.svm.hosted.c.codegen jdk.graal.compiler/jdk.graal.compiler.word; do A+=("-J--add-exports=$p=ALL-UNNAMED"); done
fi
N=native-image; command -v native-image.cmd >/dev/null && N=native-image.cmd
$N -O3 -march=$2 --no-fallback --add-modules=jdk.incubator.vector ${A[@]+"${A[@]}"} -cp "c$P$CP" Check check-$1 > build-$1.log 2>&1 || { tail -40 build-$1.log; exit 1; }
echo "== with=$1 march=$2 $(uname -sm)"; ./check-$1 1 | tee out-$1; grep -q ' 0 wrong$' out-$1; grep -q 'bound ok' out-$1; grep -q 'nan NaN NaN' out-$1; grep -q ', 0 wrong;' out-$1
