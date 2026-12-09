"""select_statements.py <out statements.json> <runs.jsonl> [more runs files ...]
The selector of part 4 (rule: prereg-parts/agent.md). Deterministic: the same files give the same bytes. No timing is read."""
from __future__ import annotations

import hashlib
import json
import re
import sys
from pathlib import Path

RULE_VERSION = "agent-1"
K_PER_TASK, CAP_READS, CAP_WRITES = 3, 60, 40


def sha(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def strip_literals(s):
    return re.sub(r"'(?:[^']|'')*'", "''", s)


def split_top(text):
    out, buf, depth, q = [], [], 0, False
    i = 0
    while i < len(text):
        ch = text[i]
        if q:
            buf.append(ch)
            if ch == "'":
                if text[i + 1:i + 2] == "'":
                    buf.append("'")
                    i += 1
                else:
                    q = False
        elif ch == "'":
            q = True
            buf.append(ch)
        elif ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth -= 1
            buf.append(ch)
        elif ch == ";" and depth == 0:
            out.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
        i += 1
    out.append("".join(buf).strip())
    return [p for p in out if p]


def norm_key(s):
    t = strip_literals(s)
    t = re.sub(r"\s+", " ", t).strip().lower()
    return re.sub(r"\b\d+(?:\.\d+)?\b", "?", t)


CLASSES = (("join", r"\bjoin\b"), ("subquery", r"\(\s*select\b"), ("cte", r"^\s*with\b"), ("window", r"\bover\s*\("),
           ("on_conflict", r"\bon\s+conflict\b"), ("jsonb", r"->>|->|#>|@>"), ("vector", r"<->|<=>|<#>"))


def classes_of(s):
    t = strip_literals(s).lower()
    return [n for n, rx in CLASSES if re.search(rx, t)]


def is_read(s):
    t = strip_literals(s).lower()
    return bool(re.match(r"\s*(select|with)\b", t)) and not re.search(r"\b(insert|update|delete)\b", t)


def is_read_task(s):
    t = strip_literals(s).lower()
    return bool(re.match(r"\s*(select|with|match)\b", t)) and not re.search(r"\b(insert|update|delete|set|create|merge|remove|upsert)\b", t)


def main(argv):
    if len(argv) < 3:
        print(__doc__)
        return 2
    out, files = Path(argv[1]), [Path(a) for a in argv[2:]]
    seen, reads, writes, per_task = set(), [], [], {}
    dropped = {"error": 0, "no_class": 0, "duplicate": 0, "cap_task": 0, "cap_all": 0}
    first_ok = {}
    for f in files:
        for line in f.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            r = json.loads(line)
            if r.get("success") and (r["task"], r["arm"]) not in first_ok:
                first_ok[(r["task"], r["arm"])] = r
            if r["arm"] != "pg":
                continue
            for ci, call in enumerate(r["calls"]):
                if not call.get("ok"):
                    dropped["error"] += 1
                    continue
                for pi, piece in enumerate(split_top(call["stmt"])):
                    cl = classes_of(piece)
                    if not cl:
                        dropped["no_class"] += 1
                        continue
                    k = norm_key(piece)
                    if k in seen:
                        dropped["duplicate"] += 1
                        continue
                    seen.add(k)
                    kind = "read" if is_read(piece) else "write"
                    lst, cap = (reads, CAP_READS) if kind == "read" else (writes, CAP_WRITES)
                    tk = (r["task"], kind)
                    if per_task.get(tk, 0) >= K_PER_TASK:
                        dropped["cap_task"] += 1
                        continue
                    if len(lst) >= cap:
                        dropped["cap_all"] += 1
                        continue
                    per_task[tk] = per_task.get(tk, 0) + 1
                    lst.append({"id": f"{'r' if kind == 'read' else 'w'}{len(lst) + 1:02d}", "kind": kind, "text": piece, "classes": cl, "task": r["task"],
                                "provenance": {"file": f.name, "run": r["key"], "call": ci, "piece": pi}})
    finals = {}
    for task in sorted({t for t, _ in first_ok}):
        if all((task, a) in first_ok for a in ("pg", "sql", "cypher")):
            e = {}
            for arm in ("pg", "sql", "cypher"):
                r = first_ok[(task, arm)]
                cands = [(ci, c["stmt"]) for ci, c in enumerate(r["calls"]) if c.get("ok") and is_read_task(split_top(c["stmt"])[-1] if split_top(c["stmt"]) else "")]
                if cands:
                    ci, st = cands[-1]
                    e[arm] = {"text": split_top(st)[-1], "run": r["key"], "call": ci}
            if len(e) == 3:
                finals[task] = e
    doc = {"rule": RULE_VERSION, "caps": {"per_task_per_kind": K_PER_TASK, "reads": CAP_READS, "writes": CAP_WRITES},
           "sources": {f.name: sha(f) for f in files}, "dropped": dropped, "reads": reads, "writes_parity_only": writes, "task_final": finals}
    out.write_text(json.dumps(doc, indent=1, sort_keys=True) + "\n", encoding="utf-8")
    cnt = {}
    for s in reads + writes:
        for c in s["classes"]:
            cnt[(s["kind"], c)] = cnt.get((s["kind"], c), 0) + 1
    print(f"reads {len(reads)} writes {len(writes)} task_final {len(finals)} dropped {dropped}")
    for k, v in sorted(cnt.items()):
        print(f"  {k[0]:5} {k[1]:12} {v}")
    print("sha256", sha(out))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
