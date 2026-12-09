"""make_pins.py [<jar_sha256> <version_line> <source_tree>]   Writes the engine block of every study folder's config.env from ONE place and regenerates each SHA256SUMS.
Without arguments it writes the placeholders (<PIN-ME>) that make run_ab.sh refuse. With the arguments, after the build on the mini (PROVENANCE-jdk21.txt), it writes the real pins.
Run:  uv run --no-project --python 3.12 python make_pins.py [args]"""
import hashlib
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
COMMIT = "b16ee4ce0a51c6b7fc1a2b948f846af284b55556"
PG_IMAGE = "postgres@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328"      # PostgreSQL 18.7
FOLDERS = ("pg15-tpch22", "pg15-pairs", "pg15-core", "pg15-dist", "pg15-agent")
sha, ver, tree = (sys.argv[1:4] + ["<PIN-ME>"] * 3)[:3] if len(sys.argv) > 1 else ("<PIN-ME>",) * 3
ver_line = f"26.12.1-SNAPSHOT (build {COMMIT[:12]}/{ver}/UNKNOWN_BRANCH)" if ver != "<PIN-ME>" else f"26.12.1-SNAPSHOT (build {COMMIT[:12]}/<PIN-ME>/UNKNOWN_BRANCH)"
BLOCK = f"""# ---- this study: the engine under test (written by make_pins.py of the kit from the PROVENANCE file of the mini build; do not edit) ----
# role head: fork humemai/arcadedb feat/postgresql-prototype at {COMMIT}
PG13_STUDY_ROLE=head
PG13_TRAVERSAL_MODEL=bound-start
PG13_ENGINE_COMMIT='{COMMIT}'
PG13_ENGINE_JAR_SHA256='{sha}'
PG13_ENGINE_JAR="$HOME/engine-builds/pg15/{COMMIT}/arcadedb-engine-26.12.1-SNAPSHOT.jar"
PG13_ENGINE_BUILD_JDK=21
PG13_ENGINE_BUILD_IMAGE='eclipse-temurin@sha256:92a2a4d7a928d057e7bd999c418d66c26a34eb9a0442f3ab67721c3f88110b2d'
PG13_ENGINE_VERSION='{ver_line}'
PG13_ENGINE_SOURCE_TREE='{tree}'
"""
for f in FOLDERS:
    d = ROOT / "study" / f
    p = d / "config.env"
    if not p.exists():
        print("skip (no config.env yet)", f)
        continue
    s = p.read_text()
    marker = re.search(r"^# ---- (this study|engine)", s, re.M)
    head = s[:marker.start()] if marker else re.sub(r"^PG13_(STUDY_ROLE|TRAVERSAL_MODEL|ENGINE_[A-Z_0-9]+)=.*\n", "", s, flags=re.M)
    if f == "pg15-tpch22" or f == "pg15-agent":
        pass
    head = re.sub(r"^PG13_PG_IMAGE=.*$", lambda m: m.group(0) if f == "pg15-agent" else f"PG13_PG_IMAGE={PG_IMAGE}", head, flags=re.M)
    head = re.sub(r"^PG13_STUDY_ROLE=.*\n|^PG13_TRAVERSAL_MODEL=.*\n", "", head, flags=re.M)
    p.write_text(head + BLOCK)
    lines = []
    for q in sorted(d.rglob("*")):
        if q.is_file() and q.name != "SHA256SUMS" and "__pycache__" not in q.parts and q.suffix not in (".pyc",) and not q.name.endswith(".out"):
            lines.append(f"{hashlib.sha256(q.read_bytes()).hexdigest()}  {q.relative_to(d)}\n")
    (d / "SHA256SUMS").write_text("".join(lines))
    print("wrote", f, len(lines), "files", hashlib.sha256((d / "SHA256SUMS").read_bytes()).hexdigest()[:12])
