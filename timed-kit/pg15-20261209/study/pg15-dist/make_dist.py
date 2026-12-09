"""make_dist.py: writes the study folder pg15-dist from the pg14 head6 folder (the single source of the verbatim files), and the sums.

  uv run --no-project --python 3.12 python make_dist.py build            copy the verbatim files, write config.env (engine pins left as <PIN_ME_*>), run_ab.sh, SHA256SUMS
  uv run --no-project --python 3.12 python make_dist.py pins JAR_SHA256 VERSION   write the two pins that exist only after the build, then SHA256SUMS

Verbatim files: byte for byte those of the pg14 head6 folder (check_dist.py checks them against SRC). The files that are new in pg15-dist are study15d.py,
read15d.py, check_dist.py and this file. run_ab.sh is the pg14 one with the labels changed (a sed of the source, listed in RUN_AB_EDITS below)."""
from __future__ import annotations

import hashlib
import os
import re
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
SRC = Path(os.path.expanduser("~/build-scratch/pg14-20261128-head6"))
VERBATIM = ("pg13lib.py", "pg14lib.py", "backend_arcade.py", "backend_arcade14.py", "backend_pg.py", "backend_pg14.py", "pg_ref_server.sh", "study14.py")
COMMIT = "b16ee4ce0a51c6b7fc1a2b948f846af284b55556"
TREE = "{TREE}"
NEW_FILES = ("study15d.py", "read15d.py", "check_dist.py", "make_dist.py")
RUN_AB_EDITS = (
    ("pg14-smoke | pg14-ref | pg14-main) ;;", "pg15d-smoke | pg15d-ref | pg15d-main | pg15d-extra) ;;"),
    ("OUT must be pg14-smoke, pg14-ref or pg14-main", "OUT must be pg15d-smoke, pg15d-ref, pg15d-main or pg15d-extra"),
    ('PHASE="${OUT#pg14-}"', 'PHASE="${OUT#pg15d-}"\nexport OUT'),
    ('REF_OUT="$OUT_ROOT/pg14-ref"', 'REF_OUT="$OUT_ROOT/pg15d-ref"'),
    ("pg14-main needs the finished pg14-ref", "pg15d-main needs the finished pg15d-ref"),
    ('if [ "$PHASE" != main ]; then\n    bash "$HERE/pg_ref_server.sh" start', 'if [ "$PHASE" != main ] && [ "$PHASE" != extra ]; then\n    bash "$HERE/pg_ref_server.sh" start'),
    ('timeout "$PG13_MAX_SECONDS" "${UVRUN[@]}" python "$HERE/study14.py" "$PHASE" "$O" >>"$O/log.txt" 2>&1 || rc=$?',
     'if [ "$PHASE" = extra ]; then\n    # three fresh JVMs for the idle footprint of each kind, then the join cap study in one JVM\n'
     '    for mode in idle-sql idle-pg idle-sql idle-pg idle-sql idle-pg join; do\n'
     '        mrc=0\n        timeout "$PG13_MAX_SECONDS" "${UVRUN[@]}" python "$HERE/study15d.py" "$mode" "$O" >>"$O/log.txt" 2>&1 || mrc=$?\n'
     '        printf \'mode %s rc %s\\n\' "$mode" "$mrc" >>"$O/env.txt"\n        if [ "$mrc" != 0 ] && [ "$rc" = 0 ]; then rc=$mrc; fi\n    done\nelse\n'
     '    timeout "$PG13_MAX_SECONDS" "${UVRUN[@]}" python "$HERE/study15d.py" "$PHASE" "$O" >>"$O/log.txt" 2>&1 || rc=$?\nfi'),
    ('"$HERE/read_results14.py"', '"$HERE/read15d.py"'),
    ('"$OUT_ROOT"/pg14-*) rm -rf', '"$OUT_ROOT"/pg15d-*) rm -rf'),
    ("make_studies14.py", "make_dist.py"),
    ('if [ "$PHASE" = smoke ]; then\n    export PG14_SMOKE=1', 'if [ "$PHASE" = smoke ] || { [ "$PHASE" = extra ] && [ "${PG15D_TINY:-0}" = 1 ]; }; then\n    export PG14_SMOKE=1'),
)
PG_IMAGE_OLD = "postgres@sha256:9770878138a2e83abcb10856d30cc3f24dae0d317bb956db6ab9159de6c3c80d"
PG_IMAGE_NEW = "postgres@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328"   # postgres:18.7 (the local tag of 2026-12-09)


def sums():
    names = sorted(p.name for p in HERE.iterdir() if p.is_file() and p.name not in ("SHA256SUMS",) and not p.name.startswith("."))
    lines = [f"{hashlib.sha256((HERE / n).read_bytes()).hexdigest()}  {n}" for n in names]
    (HERE / "SHA256SUMS").write_text("\n".join(lines) + "\n", encoding="utf-8")


def build(tree):
    for n in VERBATIM:
        shutil.copyfile(SRC / n, HERE / n)
    cfg = (SRC / "config.env").read_text(encoding="utf-8")
    head, _ = cfg.split("# ---- this study: the engine under test", 1)
    if head.count(PG_IMAGE_OLD) != 1:
        raise SystemExit("pg image anchor")
    head = head.replace(PG_IMAGE_OLD, PG_IMAGE_NEW).replace("# PostgreSQL 18.6, the image", "# PostgreSQL 18.7 (kit-wide change of 2026-12-09, was 18.6), the image")
    head = head.replace("Pins and paths of the pg14 study (DRAFT, 2026-11-24)", "Pins and paths of the pg15-dist study (2026-12-09; the pg14 values, unchanged)")
    block = f"""# ---- this study: the engine under test (written by make_dist.py: `build` writes the commit, tree and jar path; `pins` writes the two values that exist only after the build) ----
# role head: fork humemai/arcadedb feat/postgresql-prototype at {COMMIT}
PG13_STUDY_ROLE=head
PG13_TRAVERSAL_MODEL=bound-start
PG13_ENGINE_COMMIT='{COMMIT}'
PG13_ENGINE_JAR_SHA256='<PIN_ME_JAR_SHA256>'
PG13_ENGINE_JAR="$HOME/engine-builds/pg15/{COMMIT}/arcadedb-engine-26.12.1-SNAPSHOT.jar"
PG13_ENGINE_BUILD_JDK=21
PG13_ENGINE_BUILD_IMAGE='eclipse-temurin@sha256:92a2a4d7a928d057e7bd999c418d66c26a34eb9a0442f3ab67721c3f88110b2d'
PG13_ENGINE_VERSION='<PIN_ME_VERSION>'
PG13_ENGINE_SOURCE_TREE='{tree}'
"""
    (HERE / "config.env").write_text(head + block, encoding="utf-8")
    ab = (SRC / "run_ab.sh").read_text(encoding="utf-8")
    for old, new in RUN_AB_EDITS:
        if ab.count(old) != 1 and old not in ("pg14-smoke | pg14-ref | pg14-main) ;;",):
            raise SystemExit(f"anchor count {ab.count(old)} for {old!r}")
        if old not in ab:
            raise SystemExit(f"anchor missing: {old!r}")
        ab = ab.replace(old, new)
    (HERE / "run_ab.sh").write_text(ab, encoding="utf-8")
    (HERE / "run_ab.sh").chmod(0o755)
    sums()


def pins(jar_sha, version):
    p = HERE / "config.env"
    s = p.read_text(encoding="utf-8")
    if not re.fullmatch(r"[0-9a-f]{64}", jar_sha):
        raise SystemExit("jar sha256 is not 64 hex")
    for old, new in (("<PIN_ME_JAR_SHA256>", jar_sha), ("<PIN_ME_VERSION>", version)):
        if s.count(old) != 1:
            raise SystemExit(f"{old} count {s.count(old)}")
        s = s.replace(old, new)
    p.write_text(s, encoding="utf-8")
    sums()


if __name__ == "__main__":
    a = sys.argv[1:]
    if a[:1] == ["build"] and len(a) == 2:
        build(a[1])
    elif a[:1] == ["pins"] and len(a) == 3:
        pins(a[1], a[2])
    else:
        print(__doc__)
        sys.exit(2)
