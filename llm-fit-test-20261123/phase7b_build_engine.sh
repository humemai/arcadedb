#!/usr/bin/env bash
# Phase 7b (copy of phase6_build_engine.sh, output dir art-p7b-SHA): build the engine jar of ONE commit (copy of phase5c_build_engine.sh; docker cpuset taken from the build slot (taskset), memory 6g, run through build-slot.sh). Usage: bash phase6_build_engine.sh FULL_SHA
# Cores 12-15 at nice 19 (coordinator message of 2026-11-25: one build at a time), build tree on disk below build-scratch (never /tmp). Nothing here touches the mini or ArcadeData (origin is never used).
# Output: $D/head.txt (commit, subject), $D/jars/ (the jar directory of phase 2 with the engine jar replaced), $D/SHA256, $D/BUILD_DONE or BUILD_FAILED.
set -euo pipefail
export SSH_AUTH_SOCK=/run/user/1000/gcr/.ssh
OUT=$HOME/build-scratch/pg-llm-arm
REPO=$HOME/repos/humemai/arcadedb
OLDJARS=$HOME/build-scratch/pg-llm-arm/art-3ebb25e786/jars
BRANCH=humemai/feat/postgresql-prototype
df -h /tmp "$OUT" | cat
free -h | cat
ok=0
for i in 1 2 3; do
  if timeout 90 git -C "$REPO" fetch humemai; then ok=1; break; fi
  echo "fetch attempt $i failed, retry"; sleep 15
done
echo "fetched=$ok (0 means the local ref of the last fetch is used)"
SHA="${1:?full sha}"
[ "$(git -C "$REPO" cat-file -t "$SHA")" = commit ]
git -C "$REPO" merge-base --is-ancestor "$SHA" "$BRANCH"  # the commit is on the prototype branch
D="$OUT/art-p7b-${SHA:0:10}"
mkdir -p "$D"
if [ -e "$D/BUILD_DONE" ] && [ -e "$D/jars/arcadedb-engine-26.12.1-SNAPSHOT.jar" ]; then
  echo "jar of $SHA already built: kept as it is (a rebuild could change the jar bytes)"; cat "$D/SHA256"; exit 0
fi
rm -f "$D/BUILD_DONE" "$D/BUILD_FAILED"
trap 'touch "$D/BUILD_FAILED"' ERR
echo "fetched=$ok" > "$D/fetched.txt"
{ echo "commit $SHA"; git -C "$REPO" log -1 --format='date %ci%nsubject %s' "$SHA"; echo "--- first-parent log (newest 25)"; git -C "$REPO" log --first-parent -25 --format='%h %ci %s' "$SHA" | cut -c1-170; } | tee "$D/head.txt"
[ "$(git -C "$REPO" cat-file -t "$SHA")" = commit ]
# the dependencies of the engine module are the same as at the phase 2 commit (3ebb25e786)? then the phase 2 jar directory is reusable
if git -C "$REPO" diff --quiet 3ebb25e786 "$SHA" -- engine/pom.xml pom.xml; then echo "engine pom and root pom: identical to phase 2 commit" | tee "$D/pomcheck.txt"; else echo "POM DIFFERS from phase 2 commit (engine/pom.xml: only lz4-java 1.14.1 to 1.15.0; the jar directory gets lz4-java 1.15.0 below)" | tee "$D/pomcheck.txt"; fi
rm -rf "$D/src" && mkdir -p "$D/src" "$D/jar" "$D/home"
git -C "$REPO" archive --format=tar "$SHA" | tar -x -C "$D/src"
if [ ! -d "$D/m2" ]; then
  mkdir -p "$D/m2"
  nice -n 19 cp -a $HOME/build-scratch/pg14-build/m2/. "$D/m2/"
fi
rm -rf "$D/m2/com/arcadedb"
IMG=maven:3.9-eclipse-temurin-21
MVN="nice -n 19 mvn --batch-mode --errors -ntp -T 2 -Dmaven.repo.local=/work/m2 -Dmaven.buildNumber.revisionOnScmFailure=${SHA:0:12} -pl engine -am -DskipTests clean package"
CMD="$MVN -o || $MVN; echo MVN-RC \$?"
docker run --rm --cpuset-cpus="$(taskset -pc $$ | sed "s/.*: //")" --memory=6g -u "$(id -u):$(id -g)" -e HOME=/work/home \
  -v "$D/src:/src" -v "$D/m2:/work/m2" -v "$D/home:/work/home" -w /src --entrypoint bash "$IMG" -c "$CMD" >"$D/build.log" 2>&1
grep -q '^MVN-RC 0' "$D/build.log"
cp "$D/src/engine/target/arcadedb-engine-26.12.1-SNAPSHOT.jar" "$D/jar/"
rm -rf "$D/jars" && mkdir -p "$D/jars"
cp -a "$OLDJARS/." "$D/jars/"
cp "$D/jar/arcadedb-engine-26.12.1-SNAPSHOT.jar" "$D/jars/arcadedb-engine-26.12.1-SNAPSHOT.jar"
L=$(find "$D/m2/at/yawk/lz4" -name "lz4-java-1.15.0.jar" | head -1); [ -n "$L" ]
rm -f "$D"/jars/lz4-java-*.jar; cp "$L" "$D/jars/"
sha256sum "$D/jars/arcadedb-engine-26.12.1-SNAPSHOT.jar" | tee "$D/SHA256"
touch "$D/BUILD_DONE"
