"""Combined phase 7 table: six cells on engine b16ee4ce0a (runs/phase7) plus the two pg cells on f5717f83f3 (runs/phase7b). Usage: uv run ... python combine7b.py"""
import argparse, json, os, re, sys, tempfile
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import phase7_run as R  # noqa: E402

B = os.path.expanduser("~/build-scratch/pg-llm-arm/runs")
OLD, NEW = "b16ee4ce0a", "f5717f83f3"
old = [json.loads(x) for x in open(f"{B}/phase7/runs7.jsonl")]
new = [json.loads(x) for x in open(f"{B}/phase7b/runs7.jsonl")]
assert all(r["arm"] == "pg" for r in new) and len(new) == 648, len(new)
rows = [r for r in old if r["arm"] != "pg"] + new
assert len(rows) == 8 * 324, len(rows)
d = tempfile.mkdtemp(prefix="p7comb-", dir=os.path.expanduser("~/build-scratch"))
with open(f"{d}/runs7.jsonl", "w") as f:
    for r in rows:
        f.write(json.dumps(r) + "\n")
os.symlink(f"{B}/phase7b/refcheck7.json", f"{d}/refcheck7.json")
a = argparse.Namespace(run=d)
import io, contextlib  # noqa: E402
with contextlib.redirect_stdout(io.StringIO()):
    R.cmd_table(a)
txt = open(f"{d}/table7.md").read()
out = []
for line in txt.split("\n"):
    m = re.match(r"^\| (claude-\S+) \| (pg|sql|sql_doc|cypher) \|(.*)$", line)
    if m:
        eng = NEW if m.group(2) == "pg" else OLD
        line = f"| {m.group(1)} | {m.group(2)} ({eng}) |{m.group(3)}"
    elif line.startswith("### pg arm capability"):
        line += f" (engine {NEW})"
    out.append(line)
open(os.path.join(HERE, "results", "phase7b", "table7-combined.md"), "w").write("\n".join(out))
print("\n".join(out))
