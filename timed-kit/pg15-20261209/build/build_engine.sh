#!/usr/bin/env bash
# Mini, on cores 12-17 at nice 19, no Tower job. Builds the engine jar of ONE commit for the study pg15-20261209-kit (fork
# humemai/arcadedb#13) with the recipe of pg13-kit-20261123/build/s2_build.sh (version 2 of the kit: the same image, mvnw command, docker
# flags and PROVENANCE format). The source tarball and SOURCES.txt are next to this script (make_pg13_head9.py sources writes them).
# usage (from the laptop, in the foreground of a background tool call): ssh mini 'bash ~/build-scratch/pg15-build/in/build_engine.sh'
# Exit: 0 built, 2 a missing or changed input or an existing target, 3 a Tower job is running, 4 the build failed.
set -euo pipefail

SHA=b16ee4ce0a51c6b7fc1a2b948f846af284b55556
LABEL=head9
S12=${SHA:0:12}
IMG21="eclipse-temurin@sha256:92a2a4d7a928d057e7bd999c418d66c26a34eb9a0442f3ab67721c3f88110b2d"
D="$HOME/build-scratch/pg15-build"
IN="$D/in"
DEST="$HOME/engine-builds/pg15/$SHA"
JAR=arcadedb-engine-26.12.1-SNAPSHOT.jar

jobs_active="$(systemctl --user list-units --state=active --no-legend 'humem-job-*')"
if [ -n "$jobs_active" ]; then
    echo "A TOWER JOB IS RUNNING: not building"
    printf '%s\n' "$jobs_active"
    exit 3
fi
(cd "$IN" && sha256sum --quiet -c SHA256SUMS) || { echo "the inputs differ from SHA256SUMS"; exit 2; }
grep -q "^$LABEL $SHA tree " "$IN/SOURCES.txt" || { echo "SOURCES.txt does not name $SHA"; exit 2; }
[ ! -e "$DEST" ] || { echo "$DEST exists: a built jar is never overwritten"; exit 2; }
docker image inspect "$IMG21" --format '{{.Id}} {{.Created}}' || { echo "image $IMG21 is not on this host"; exit 2; }

mkdir -p "$D/m2" "$D/home" "$D/logs"
# a private copy of a warm m2 cache of an earlier build, without any com/arcadedb artifact; with none, Maven downloads everything
if [ ! -d "$D/m2/repository" ]; then
    for cache in "$HOME/build-scratch/pg13-v2-build/m2" "$HOME/build-scratch/pg53-validate/m2"; do
        if [ -d "$cache/repository" ]; then
            taskset -c 12-17 nice -n 19 cp -a "$cache/." "$D/m2/"
            echo "m2 cache copied from $cache"
            break
        fi
    done
fi
rm -rf -- "$D/m2/repository/com/arcadedb"

src="$D/s/$LABEL"
log="$D/logs/build-$LABEL-jdk21.log"
rm -rf -- "$src"
mkdir -p "$src"
tar -xzf "$IN/src-$LABEL.tgz" -C "$src"
cmd="java -version 2>&1; nice -n 19 ./mvnw --batch-mode --errors --show-version -ntp -T 4 -Dmaven.repo.local=/work/m2/repository -Dmaven.buildNumber.revisionOnScmFailure=$S12 -pl engine -am -DskipTests clean package; rc=\$?; echo \"MVN-RC \$rc\"; if [ \$rc -eq 0 ]; then mkdir -p /tmp/p && cd /tmp/p && jar xf /src/engine/target/$JAR com/arcadedb/arcadedb.properties && echo ---PROPERTIES--- && grep -v '^#' com/arcadedb/arcadedb.properties; fi; exit \$rc"
echo "build $LABEL $SHA start $(date -u +%FT%TZ)"
rc=0
docker run --rm --name "pg15-$LABEL-jdk21" --cpuset-cpus=12-17 --memory=16g \
    -u "$(id -u):$(id -g)" -e HOME=/work/home -e MAVEN_USER_HOME=/work/m2 \
    -v "$src:/src" -v "$D/m2:/work/m2" -v "$D/home:/work/home" -w /src \
    --entrypoint bash "$IMG21" -c "$cmd" >"$log" 2>&1 || rc=$?
echo "build $LABEL rc=$rc end $(date -u +%FT%TZ)"
grep -E 'BUILD |Total time|MVN-RC' "$log" | cut -c1-160 || true
if [ "$rc" -ne 0 ] || [ ! -f "$src/engine/target/$JAR" ]; then
    echo "BUILD-FAILED, log $log"
    tail -n 30 "$log" | cut -c1-250
    exit 4
fi

mkdir -p "$DEST"
cp "$src/engine/target/$JAR" "$DEST/$JAR"
sum="$(sha256sum "$DEST/$JAR" | cut -d' ' -f1)"
{
    echo "commit $SHA"
    echo "source $(grep "^$LABEL " "$IN/SOURCES.txt")"
    echo "label $LABEL"
    echo "jdk 21"
    echo "image $IMG21"
    echo "image_id $(docker image inspect "$IMG21" --format '{{.Id}}')"
    echo "java_version_lines"
    sed -n '/^openjdk version\|^Java version\|^OpenJDK Runtime/p' "$log" | sed -n '1,3p'
    echo "maven_line $(grep -m1 '^Apache Maven' "$log")"
    echo "maven_home_line $(grep -m1 '^Maven home' "$log")"
    echo "build_container_command $cmd"
    echo "docker_run_flags --rm --cpuset-cpus=12-17 --memory=16g -u $(id -u):$(id -g) -e HOME=/work/home -e MAVEN_USER_HOME=/work/m2 -v <source tree>:/src -v <private m2 copy>:/work/m2 -v <home>:/work/home -w /src --entrypoint bash <image> -c <command>"
    echo "built_at $(date -u +%FT%TZ)"
    echo "jar $DEST/$JAR"
    echo "jar_bytes $(stat -c %s "$DEST/$JAR")"
    echo "jar_sha256 $sum"
    echo "properties_of_the_jar"
    sed -n '/^---PROPERTIES---$/,$p' "$log" | tail -n +2
} >"$DEST/PROVENANCE-jdk21.txt"
cp "$log" "$DEST/build-jdk21.log"
echo "jar $DEST/$JAR"
echo "jar_sha256 $sum"
echo "BUILD DONE $(date -u +%FT%TZ)"
