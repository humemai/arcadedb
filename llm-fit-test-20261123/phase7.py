"""Phase 7 CLI. Rules: PREREG-phase7.md. Commands (heavy ones run under taskset 0-3 nice 10 via phase7.sh):
  build --run DIR          the base store (richer seed) on the phase 6 jar, the catalogs the engine reports, engine.json
  probe --run DIR FILE     run blocks "=== arm" + text from FILE once each on a fresh copy; print rows or error (used while writing reference queries)
  summary                  dump facts about the seed (for writing questions)
"""
import argparse
import hashlib
import json
import os
import sys

import phase7_lib as L
import phase7_store as ST
import phase5_engine as E


def jdump(o, p):
    json.dump(o, open(p, "w"), indent=1, default=str)


def cmd_build(a):
    os.makedirs(a.run, exist_ok=True)
    seed = ST.build_seed7()
    base = os.path.join(a.run, "base")
    stamp, counts = E.build_base(L.JARS, base, seed)
    cats, source = E.catalogs(L.JARS, base)
    jdump(cats, os.path.join(a.run, "catalogs.json"))
    jdump({"jars": L.JARS, "stamp": stamp, "counts": counts, "catalog_source": source, "seed": ST.SEED7,
           "catalog_sha256": {k: hashlib.sha256(v.encode()).hexdigest() for k, v in cats.items()}}, os.path.join(a.run, "engine.json"))
    print(json.dumps({"stamp": stamp, "counts": counts}))
    sys.stdout.flush()
    os._exit(0)


def cmd_probe(a):
    E.start(L.JARS)
    txt = open(a.file).read()
    blocks = [b for b in txt.split("=== ")[1:]]
    for b in blocks:
        arm, _, body = b.partition("\n")
        arm = arm.strip()
        r = L.run_arm(arm, os.path.join(a.run, "base"), body.strip(), os.path.join(a.run, "work", "probe"), want_state=a.state)
        print(f"--- {arm}: {body.strip()[:150]!r}")
        print("   ", r["status"], r["sqlstate"], (r["msg"] or "")[:300], "cols", r["cols"], "n", len(r["rows"]), "rows", json.dumps(r["rows"][:6], default=str)[:400])
    sys.stdout.flush()
    os._exit(0)


def cmd_summary(a):
    R = ST.build_seed7()
    import collections
    mt = collections.defaultdict(list)
    for m, t in R.E["ABOUT"]:
        mt[R.T["Topic"][t]["name"]].append(m)
    print("topics", {k: len(v) for k, v in mt.items()})
    mp = collections.Counter(R.T["Person"][p]["name"] for m, p in R.E["MENTIONS"])
    print("mentions", dict(mp.most_common()))
    print("kinds", collections.Counter(m["kind"] for m in R.T["Memory"].values()))
    print("imp", collections.Counter(m["importance"] for m in R.T["Memory"].values()))
    print("created months", collections.Counter(m["created"][:7] for m in R.T["Memory"].values()))
    print("roles", collections.Counter(p["role"] for p in R.T["Person"].values()))
    print("facts", collections.Counter(f["attribute"] for f in R.T["Fact"].values()))
    for i in (1, 2, 3):
        print(R.T["Memory"][i])


def qlist():
    import phase7_questions_src as Q
    return [dict(id=r[0], tier=r[1], family=r[2], kind=r[3], ordered=r[4], text=r[5]) for r in Q.Q]


def cmd_freeze(a):
    qs = qlist()
    p = os.path.join(L.HERE, "questions7.json")
    json.dump(qs, open(p, "w"), indent=1)
    print(len(qs), hashlib.sha256(open(p, "rb").read()).hexdigest())


def cmd_gold(a):
    import phase7_refs_pg as RP
    c = L.pg_start()
    try:
        print(c.execute("SELECT version()").fetchone()[0])
        L.pg_load(c, ST.build_seed7())
        out = {}
        for q in qlist():
            g = L.pg_gold(c, RP.PG[q["id"]], q["kind"] == "write")
            out[q["id"]] = g
            n = len(g["rows"]) if "rows" in g else "state"
            print(q["id"], q["tier"], n, json.dumps(g.get("rows", [])[:3], default=str)[:110])
        jdump(out, os.path.join(a.run, "gold7.json"))
    finally:
        L.pg_stop()


def ref_texts():
    import phase7_refs_pg as RP
    import phase7_refs_sql as RS
    import phase7_refs_cy as RC
    return {"pg": RP.PG, "sql": RS.SQ, "cypher": RC.CY}


def judge(q, r, gold):
    """ok | wrong | error classes. Reads: rows against the gold rows by the registered comparison; writes: final state against the gold state."""
    if not r["ok"]:
        return r["klass"] or "error"
    if q["kind"] == "write":
        return "ok" if L.compare_state(gold["state"], r["state"]) else "wrong"
    return "ok" if L.compare_rows(gold["rows"], r["rows"], q["ordered"]) else "wrong"


def cmd_refcheck(a):
    E.start(L.JARS)
    gold = json.load(open(os.path.join(a.run, "gold7.json")))
    refs = ref_texts()
    only = set(a.file.split(",")) if a.file else None
    out = {}
    for q in qlist():
        if only and q["id"] not in only:
            continue
        out[q["id"]] = {}
        for arm in ("pg", "sql", "cypher"):
            txt = refs[arm].get(q["id"])
            if txt is None:
                out[q["id"]][arm] = {"status": "none"}
                continue
            r = L.run_arm(arm, os.path.join(a.run, "base"), txt, os.path.join(a.run, "work", "ref"), want_state=q["kind"] == "write")
            st = judge(q, r, gold[q["id"]])
            out[q["id"]][arm] = {"status": st, "msg": (r["msg"] or "")[:200], "sqlstate": r["sqlstate"], "n": len(r["rows"]),
                                 "rows": json.dumps(r["rows"][:3], default=str)[:150] if st == "wrong" else None}
            if st != "ok":
                print(q["id"], arm, st, r["sqlstate"], (r["msg"] or "")[:160].replace("\n", " "), out[q["id"]][arm]["rows"] or "", "| gold", json.dumps(gold[q["id"]].get("rows", "state"), default=str)[:100] if st == "wrong" else "")
    jdump(out, os.path.join(a.run, "refcheck7.json" if not only else "refcheck7-part.json"))
    import collections
    cnt = collections.Counter((q["tier"], arm, out[q["id"]][arm]["status"] == "ok") for q in qlist() if q["id"] in out for arm in out[q["id"]])
    print(sorted(cnt.items()))
    sys.stdout.flush()
    os._exit(0)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd")
    ap.add_argument("file", nargs="?")
    ap.add_argument("--run", default=L.RUN)
    ap.add_argument("--state", action="store_true")
    a = ap.parse_args()
    {"build": cmd_build, "probe": cmd_probe, "summary": cmd_summary, "freeze": cmd_freeze, "gold": cmd_gold, "refcheck": cmd_refcheck}[a.cmd](a)


if __name__ == "__main__":
    main()
