"""check_kit_all.py   (uv run --no-project --python 3.12 python check_kit_all.py [pins])   The checks of the whole pg15 kit, no engine, no data, no container.

  sums      every study folder's SHA256SUMS lists every file and every sum is right
  engine    the engine block of config.env is the same in the five folders and names the pinned commit; `pins` also demands that no <PIN-ME> is left in any of them
  pairs     pg15-pairs is the pg13-20261129-head8 folder except the files named in CHANGED_PAIRS (and those differ only by the edits of pg15 changes 1, 3 and 4)
  core      pg15-core is the pg14-20261128-head6 folder except config.env, SHA256SUMS
  tpch22    the reused files of pg15-tpch22 are those of head8; q01, q06, q14, q19 are the head8 query files; every query file is in queries/SOURCES.txt with its sha256
  compile   every .py of every folder compiles; bash -n of every shell file
  folders   the per-folder checks (check_dist.py, check_agent.py) report no failure
"""
from __future__ import annotations

import hashlib
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
ST = ROOT / "study"
FOLDERS = ("pg15-tpch22", "pg15-pairs", "pg15-core", "pg15-dist", "pg15-agent")
HEAD8 = Path(os.path.expanduser("~/build-scratch/pg13-20261129-head8"))
HEAD6 = Path(os.path.expanduser("~/build-scratch/pg14-20261128-head6"))
COMMIT = "b16ee4ce0a51c6b7fc1a2b948f846af284b55556"
CHANGED_PAIRS = {"config.env", "SHA256SUMS", "pg13lib.py", "backend_pg.py", "run_ab.sh", "smoke_local.sh"}
bad = 0
PINS = len(sys.argv) > 1 and sys.argv[1] == "pins"


def ok(cond, what):
    global bad
    bad += not cond
    print(("ok    " if cond else "FAIL  ") + what)


def sha(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def files(d):
    return {str(p.relative_to(d)): p for p in d.rglob("*") if p.is_file() and "__pycache__" not in p.parts}


def engine_block(f):
    s = (ST / f / "config.env").read_text()
    m = re.search(r"^PG13_ENGINE_COMMIT=.*$", s, re.M)
    return s[m.start():] if m else ""


def main():
    for f in FOLDERS:
        d = ST / f
        listed = {}
        for line in (d / "SHA256SUMS").read_text().splitlines():
            h, _, name = line.partition("  ")
            listed[name] = h
        have = {k: v for k, v in files(d).items() if k != "SHA256SUMS" and not k.endswith(".pyc")}
        ok(set(listed) == set(have) and all(sha(have[k]) == h for k, h in listed.items()), f"sums: {f}: {len(listed)} files listed, every sum right, nothing unlisted")
    blocks = {f: engine_block(f) for f in FOLDERS}
    ok(len(set(blocks.values())) == 1 or len({re.sub(r"^PG13_ENGINE_JAR=.*\n", "", b, flags=re.M) for b in blocks.values()}) == 1,
       "engine: the engine block of config.env is the same in the five folders")
    ok(all(f"PG13_ENGINE_COMMIT='{COMMIT}'" in b for b in blocks.values()), "engine: every folder pins the commit " + COMMIT[:12])
    if PINS:
        ok(all("<PIN-ME>" not in line for f in FOLDERS for line in (ST / f / "config.env").read_text().splitlines() if not line.lstrip().startswith("#")), "engine: no <PIN-ME> is left in any config.env value (comments are not read, as in run_ab.sh)")
    pairs = files(ST / "pg15-pairs")
    base = files(HEAD8)
    diff = {k for k in set(pairs) | set(base) if k not in base or k not in pairs or sha(pairs[k]) != sha(base[k])}
    ok(diff <= CHANGED_PAIRS, f"pairs: pg15-pairs differs from head8 only in {sorted(diff)} (allowed {sorted(CHANGED_PAIRS)})")
    a = (ST / "pg15-pairs/pg13lib.py").read_text()
    ok(a.replace("count(k.rid) AS edges_n", "count(k.id) AS edges_n").count("count(k.id) AS edges_n") == 1 and "count(k.rid)" in a, "pairs: pair 3 differs by count(k.rid) for count(k.id)")
    core = files(ST / "pg15-core")
    cbase = files(HEAD6)
    cdiff = {k for k in set(core) | set(cbase) if k not in cbase or k not in core or sha(core[k]) != sha(cbase[k])}
    ok(cdiff <= {"config.env", "SHA256SUMS"}, f"core: pg15-core differs from head6 only in {sorted(cdiff)}")
    t = ST / "pg15-tpch22"
    for n in ("pg13lib.py", "backend_arcade.py", "backend_pg.py", "pg_ref_server.sh"):
        ok(sha(t / n) == sha(HEAD8 / n), f"tpch22: {n} is byte for byte that of head8")
    for n in ("q01", "q06", "q14", "q19"):
        ok(sha(t / "queries" / f"{n}.sql") == sha(HEAD8 / "queries" / f"{n}.sql"), f"tpch22: {n}.sql is the head8 file")
    src = (t / "queries/SOURCES.txt").read_text()
    for n in range(1, 23):
        nm = f"q{n:02d}.sql"
        ok(f"{sha(t / 'queries' / nm)}  {nm}" in src, f"tpch22: {nm} is in SOURCES.txt with its sha256")
    for f in FOLDERS:
        for p in sorted((ST / f).rglob("*")):
            if "__pycache__" in p.parts or not p.is_file():
                continue
            if p.suffix == ".py":
                try:
                    compile(p.read_text(), str(p), "exec")
                    good = True
                except SyntaxError as e:
                    good = False
                    print(e)
                ok(good, f"compile: {f}/{p.name}")
            elif p.suffix == ".sh":
                ok(subprocess.run(["bash", "-n", str(p)]).returncode == 0, f"bash -n: {f}/{p.name}")
    for f, cmd in (("pg15-dist", ["check_dist.py"] + (["pins"] if PINS else [])), ("pg15-agent", ["check_agent.py"])):
        r = subprocess.run(["uv", "run", "--no-project", "--python", "3.12", "python"] + cmd, cwd=ST / f, capture_output=True, text=True)
        tail = [x for x in r.stdout.splitlines() if x.startswith("FAIL")]
        ok(r.returncode == 0 and not tail, f"folders: {f}/{cmd[0]} rc {r.returncode}, {len(tail)} FAIL lines" + ("" if not tail else " " + "; ".join(tail[:3])))
    print("ALL OK" if not bad else f"{bad} FAILED")
    return 1 if bad else 0


sys.exit(main())
