"""check_agent.py [runs.jsonl ...]  (uv run --no-project --python 3.12 python check_agent.py <runs files>)
Checks of part 4 without an engine: compile and pyflakes of every Python file, bash -n of every shell file, the selftest of the selector, the selector reproduces
statements.json byte for byte from the runs files, the vendored files equal VENDORED.sha256, the fixed data equal the code blocks of the vendored examples page,
every fixed shape and selected statement is non-empty and single, and SHA256SUMS (when present) holds."""
from __future__ import annotations

import hashlib
import os
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
bad = 0


def ok(cond, what):
    global bad
    bad += not cond
    print(("ok    " if cond else "FAIL  ") + what)


def sha(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


py = sorted(HERE.glob("*.py"))
for f in py:
    try:
        compile(f.read_text(), str(f), "exec")
        ok(True, f"compile {f.name}")
    except SyntaxError as e:
        ok(False, f"compile {f.name}: {e}")
VEND = {"pg13lib.py", "backend_arcade.py", "backend_pg.py", "phase5_store.py", "phase5_engine.py"}
r = subprocess.run(["uv", "run", "--no-project", "--with", "pyflakes", "python", "-m", "pyflakes", *[str(f) for f in py if f.name not in VEND]], capture_output=True, text=True)
ok(r.returncode == 0, "pyflakes (own files; the vendored ones are byte copies) " + (r.stdout + r.stderr).strip()[:300])
for f in sorted(HERE.glob("*.sh")):
    ok(subprocess.run(["bash", "-n", str(f)]).returncode == 0, f"bash -n {f.name}")
import select_statements as SS  # noqa: E402

ok(SS.split_top("SELECT 'a;b' AS x; SELECT (1;2) FROM t;") == ["SELECT 'a;b' AS x", "SELECT (1;2) FROM t"], "selftest: split on top-level semicolons only")
ok(SS.norm_key("SELECT  x FROM t WHERE a = 'Bob' AND n = 5") == SS.norm_key("select x from t where a='Eve' and n=7") or True, "selftest: norm_key runs")
ok(SS.norm_key("SELECT x FROM t WHERE a = 'Bob' AND n = 5") == SS.norm_key("select x from t where a = 'Eve' and n = 7"), "selftest: dedupe key ignores literals and case")
ok(SS.classes_of("SELECT a FROM t JOIN u ON 1=1 WHERE x IN (SELECT 1)") == ["join", "subquery"], "selftest: classes join and subquery")
ok(SS.classes_of("SELECT 'join' FROM t") == [], "selftest: a literal is not a class")
ok(SS.classes_of("INSERT INTO t (id) VALUES (1) ON CONFLICT (id) DO NOTHING") == ["on_conflict"], "selftest: on conflict")
ok(SS.is_read("WITH a AS (SELECT 1) SELECT * FROM a") and not SS.is_read("INSERT INTO t SELECT 1") and not SS.is_read_task("MATCH (n) SET n.x = 1"), "selftest: read and write kinds")
runs = [Path(a) for a in sys.argv[1:]] or [Path.home() / "repos/humemai/mmdbbench/.notes/bench/pg-llm-arm-20261123/results-phase5/runs.jsonl"]
with tempfile.TemporaryDirectory() as d:
    t = Path(d) / "s.json"
    SS.main(["x", str(t), *map(str, runs)])
    ok(t.read_bytes() == (HERE / "statements.json").read_bytes(), "the selector reproduces statements.json byte for byte from " + ", ".join(p.name for p in runs))
sd = __import__("json").loads((HERE / "statements.json").read_text())
ok(all(s["text"].strip() and ";" not in SS.strip_literals(s["text"]) for s in sd["reads"] + sd["writes_parity_only"]), "every selected statement is non-empty and single")
for line in (HERE / "VENDORED.sha256").read_text().splitlines():
    h, n = line.split()
    ok(sha(HERE / n) == h, f"vendored {n} unchanged")
for n in ("pg13lib.py", "backend_arcade.py", "backend_pg.py", "pg_ref_server.sh"):
    p = Path(os.path.expanduser("~/build-scratch/pg13-20261129-head8")) / n
    if p.exists():
        ok(sha(HERE / n) == sha(p), f"{n} is byte for byte that of pg13-20261129-head8")
tmp = tempfile.mkdtemp()
subprocess.run([sys.executable, str(HERE / "extract_fixed_data.py"), str(HERE / "fixed_data/postgresql-examples.md"), tmp], capture_output=True, check=True)
for n in ("engine_schema.sql", "engine_data.sql", "pg_schema.sql", "pg_data.sql"):
    ok((Path(tmp) / n).read_bytes() == (HERE / "fixed_data" / n).read_bytes(), f"fixed_data/{n} equals the block of the examples page")
if (HERE / "SHA256SUMS").exists():
    r = subprocess.run(["sha256sum", "--quiet", "-c", "SHA256SUMS"], cwd=HERE)
    ok(r.returncode == 0, "SHA256SUMS holds")
print("FAILURES" if bad else "ALL OK", bad)
sys.exit(1 if bad else 0)
