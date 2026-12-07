"""Phase 5, addendum 3: a POST HOC RE-RUN of the pg arm only, on head d5cf2af42e of the fork prototype branch (fork PRs #81 to #84: ILIKE and
NOT ILIKE with ESCAPE, string_agg, correlated scalar and IN subqueries, NULL typing in INSERT ... SELECT, VALUES as a query). Rules:
PREREG-phase5-addendum3.md, written before any run of this arm. The 12 registered cells and the `sql_script` arm stay as they are; this re-run is
reported next to them and never replaces them. Same 28 tasks, same system prompt, tool description and catalog text, same models, 3 runs per task.

It uses its own run directory (runs/phase5c: base store, catalog, engine record of the new jar), its own runs file and its own ledger
(ledger5c.json, cap 8 USD for the whole re-run). Nothing registered is edited: this file imports phase5 (H) and adds probes, the estimate, a guard
and the commands; ledger_add and the loop are the registered ones, pointed at the new ledger by PGARM5_LEDGER before the import.

  phase5c.py probes   --run DIR --label L   the constructs the registered head refused (ILIKE, a correlated subquery, string_agg, ...), each with a reference result
  phase5c.py estimate --run DIR             the estimate per cell (the measured cost of the registered pg cell of the same model) and ledger5c.json
  phase5c.py run      --run DIR --model M [--dry-run] [--workers N] [--tasks ..]    one cell, guarded; needs ANTHROPIC_API_KEY in that command only
  phase5c.py cell-check --run DIR --model M
  phase5c.py opus-check --run DIR
  phase5c.py table    --run DIR             the re-run next to the registered pg arm and the sql_script arm
(base, goldcheck and dry are the registered commands of phase5.py on the new run directory; see phase5c.sh)
"""
import argparse
import collections
import concurrent.futures
import json
import os
import random
import sys
import threading

HERE = os.path.dirname(os.path.abspath(__file__))
RUN5C = os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase5c")
REG_RUN = os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase5")
LEDGER5C = os.path.join(HERE, "ledger5c.json")
os.environ["PGARM5_LEDGER"] = LEDGER5C  # before phase5 is imported: the registered ledger code then writes the NEW ledger
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import phase5 as H  # noqa: E402
import phase5_engine as E  # noqa: E402

assert H.LEDGER5 == LEDGER5C
ARM = "pg"
HEAD = "d5cf2af42e5e1b5e36b5e6ef88e023cd48a08968"
VARIANT_CAP = 8.0
CELL_CAP_FACTOR = 2.0
MODELS = H.MODELS
RUNS_FILE = "runs-pg-d5cf2af42e.jsonl"
SHORT = {"claude-haiku-5-5": "Haiku 5.5", "claude-sonnet-5-5": "Sonnet 5.5", "claude-opus-5-5": "Opus 5.5"}


def reg_runs(name="runs.jsonl"):
    p = os.path.join(REG_RUN, name)
    return [json.loads(line) for line in open(p)] if os.path.exists(p) else []


def new_runs(run):
    p = os.path.join(run, RUNS_FILE)
    return [json.loads(line) for line in open(p)] if os.path.exists(p) else []


def study_total_before():
    """Phases 1 to 4 (ledger.json) plus everything phase 5 spent so far (ledger5.json: the 12 cells, the canaries, sql_script)."""
    l5 = json.load(open(os.path.join(HERE, "ledger5.json")))["spent_usd"]
    return H.study_spent() + l5


# ---------------------------------------------------------------- probes
def probe_cases():
    n = 'content'
    return [
        ("ILIKE", f"SELECT count(*) AS n FROM \"Memory\" WHERE {n} ILIKE '%OSAKA%'", "SELECT count(*) AS n FROM \"Memory\" WHERE lower(content) LIKE '%osaka%'", "same"),
        ("NOT ILIKE with ESCAPE", f"SELECT count(*) AS n FROM \"Memory\" WHERE {n} NOT ILIKE '%OSAKA%' ESCAPE '\\'", "SELECT count(*) AS n FROM \"Memory\" WHERE lower(content) NOT LIKE '%osaka%'", "same"),
        ("string_agg", "SELECT string_agg(name, ', ') AS names FROM \"Topic\"", "SELECT name FROM \"Topic\"", "agg"),
        ("string_agg in a correlated scalar subquery",
         "SELECT m.id, (SELECT string_agg(p.name, ',') FROM \"MENTIONS\" x JOIN \"Person\" p ON p.rid = x.target_id WHERE x.source_id = m.rid) AS names FROM \"Memory\" m WHERE m.id <= 3 ORDER BY m.id",
         "SELECT m.id, p.name FROM \"Memory\" m JOIN \"MENTIONS\" x ON x.source_id = m.rid JOIN \"Person\" p ON p.rid = x.target_id WHERE m.id <= 3 ORDER BY m.id", "agg2"),
        ("correlated scalar subquery (count)",
         "SELECT m.id, (SELECT count(*) FROM \"ABOUT\" a WHERE a.source_id = m.rid) AS n FROM \"Memory\" m WHERE m.id <= 3 ORDER BY m.id",
         "SELECT m.id, count(a.id) AS n FROM \"Memory\" m LEFT JOIN \"ABOUT\" a ON a.source_id = m.rid WHERE m.id <= 3 GROUP BY m.id ORDER BY m.id", "same"),
        ("correlated IN subquery",
         "SELECT m.id FROM \"Memory\" m WHERE m.rid IN (SELECT x.source_id FROM \"MENTIONS\" x WHERE x.source_id = m.rid) AND m.id <= 5 ORDER BY m.id",
         "SELECT DISTINCT m.id FROM \"Memory\" m JOIN \"MENTIONS\" x ON x.source_id = m.rid WHERE m.id <= 5 ORDER BY m.id", "same"),
        ("NULL typing in INSERT ... SELECT",
         "INSERT INTO \"Memory\" (id, content, kind, importance, created) SELECT 9001, 'probe', 'note', NULL, '2026-07-01'", None, "ok"),
        ("VALUES as a query", "SELECT * FROM (VALUES (1, 'a'), (2, 'b')) AS t(a, b) ORDER BY a", None, "ok"),
    ]


def rows_of(res):
    return json.loads(res["text"])["rows"] if res["ok"] and res["text"].startswith("{") else None


def cmd_probes(a):
    H.apply_cpus(a.cpus)
    ctx = H.load_ctx(a.run)
    out = {"label": a.label, "engine": ctx["engine"]["stamp"], "probes": {}}
    for name, text, ref, mode in probe_cases():
        eng = E.open_run(ARM, ctx, os.path.join(RUN5C, "work", "probe"))
        try:
            r = eng.tool(text)
            row = {"ok": r["ok"], "sqlstate": r["sqlstate"], "error": None if r["ok"] else r["text"][:200], "match": None}
            if r["ok"] and ref:
                q = eng.tool(ref)
                got, want = rows_of(r), rows_of(q)
                if mode == "same":
                    row["match"] = got == want
                elif mode == "agg":
                    row["match"] = sorted(x.strip() for x in got[0][0].split(",")) == sorted(x[0] for x in want)
                elif mode == "agg2":
                    agg = {}
                    for i, nm in want:
                        agg.setdefault(i, []).append(nm)
                    row["match"] = bool(got) and all(sorted((g[1] or "").split(",")) == sorted(agg.get(g[0], [""])) if g[1] else g[0] not in agg for g in got)
            elif r["ok"]:
                row["match"] = True
            out["probes"][name] = row
        finally:
            eng.close()
    path = os.path.join(RUN5C, f"probes-{a.label}.json")
    H.jdump(out, path)
    for k, v in out["probes"].items():
        print(f"{a.label}: {k}: " + ("ok" + ("" if v["match"] in (True, None) else " BUT RESULT DIFFERS") if v["ok"] else f"refused ({v['sqlstate']}) {v['error'][:110]}"))
    sys.stdout.flush()
    os._exit(0)


# ---------------------------------------------------------------- estimate, guard, run
def cmd_estimate(a):
    dry = [json.loads(line) for line in open(os.path.join(a.run, "dry.jsonl")) if json.loads(line)["arm"] == ARM]
    reg = reg_runs()
    est = {"arm": ARM, "head": HEAD, "variant_cap_usd": VARIANT_CAP, "cell_cap_factor": CELL_CAP_FACTOR, "tasks": len({r["task"] for r in dry}), "per_model": {}}
    for m in MODELS:
        cost = sum(r["usd"] for r in reg if r["model"] == m and r["arm"] == ARM)
        est["per_model"][m] = {"registered_pg_cell_usd": round(cost, 4), "estimate_usd": round(cost, 4), "cell_cap_usd": round(CELL_CAP_FACTOR * cost, 4),
                               **{f"scenario_{s}": round(H.scenario_cost(dry, m, sp) * H.RUNS, 3) for s, sp in H.SCEN.items()}}
    est["sum_cell_caps_usd"] = round(sum(v["cell_cap_usd"] for v in est["per_model"].values()), 4)
    est["dry"] = {"runs": len(dry), "success": sum(1 for r in dry if r["success"]), "mean_stub_calls": round(sum(r["calls_n"] for r in dry) / len(dry), 2)}
    assert est["sum_cell_caps_usd"] <= VARIANT_CAP, "the cell caps must fit under the re-run cap"
    H.jdump(est, os.path.join(a.run, "estimate-pg-d5cf.json"))
    led = {"phase": "5c", "cap_usd": VARIANT_CAP, "study_cap_usd": H.STUDY_CAP, "spent_usd": 0.0, "cell_caps": {f"{m}|{ARM}": (est["per_model"][m]["cell_cap_usd"] if m != MODELS[2] else None) for m in MODELS},
           "entries": [], "note": "Addendum 3: post hoc re-run of the pg arm on head d5cf2af42e. Own ledger, own cap of 8 USD for the whole re-run. The phase 5 ledger (ledger5.json) is not touched."}
    if os.path.exists(LEDGER5C):
        old = json.load(open(LEDGER5C))
        led["entries"], led["spent_usd"] = old.get("entries", []), old.get("spent_usd", 0.0)
    H.jdump(led, LEDGER5C)
    print(json.dumps(est, indent=1))


def cell_cap(a, est):
    led = H.load_l5()
    if a.model == MODELS[2]:
        ok, why, _ = opus_rule(a.run)
        if not ok:
            raise SystemExit(f"refuse: the stop rule for {a.model} on the re-run says DROP: {why}")
        return est["per_model"][a.model]["cell_cap_usd"], led
    return led["cell_caps"].get(f"{a.model}|{ARM}"), led


def cmd_run(a):
    ctx = H.load_ctx(a.run)
    if ctx["engine"].get("catalog_source", {}).get("pg") != "engine" or HEAD[:10] not in ctx["engine"]["stamp"]["arcadedb_version"]:
        raise SystemExit("refuse: this run directory was not built by `base` on the jar of the head d5cf2af42e")
    est = json.load(open(os.path.join(a.run, "estimate-pg-d5cf.json")))
    cap, led = cell_cap(a, est)
    if cap is None:
        raise SystemExit(f"refuse: no cap for {a.model}|{ARM} in ledger5c.json (run `estimate` first)")
    cell_spent = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{a.model}|{ARM}")
    need = max(0.0, cap - cell_spent)
    if led["spent_usd"] + need > led["cap_usd"]:
        raise SystemExit(f"refuse: re-run spent {led['spent_usd']:.3f} + cell cap remainder {need:.3f} > re-run cap {led['cap_usd']}")
    if study_total_before() + led["spent_usd"] + need > H.STUDY_CAP:
        raise SystemExit("refuse: the study cap would be passed")
    tasks = [t for t in ctx["tasks"] if not a.tasks or t["id"] in a.tasks.split(",")]
    path = os.path.join(a.run, RUNS_FILE)
    have = {r["key"] for r in new_runs(a.run)}
    todo = [(t, i) for i in range(1, H.RUNS + 1) for t in tasks if f"{a.model}|{ARM}|{t['id']}|{i}" not in have]
    random.Random(5).shuffle(todo)
    per_run = cap / (len(ctx["tasks"]) * H.RUNS)
    print(f"cell {a.model}|{ARM} on d5cf2af42e: {len(todo)} runs to do, cell cap {cap}, re-run spent {led['spent_usd']:.4f} of {led['cap_usd']}")
    if a.dry_run:
        print("dry run of the guard: nothing sent")
        return
    import anthropic
    client = anthropic.Anthropic(max_retries=4, timeout=300.0)
    sys_t, tool = H.system_text(ARM, ctx), H.tool_def(ARM)
    stop = threading.Event()

    def work(job):
        task, idx = job
        if stop.is_set():
            return None
        led = H.load_l5()
        cs = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{a.model}|{ARM}")
        if led["spent_usd"] + per_run > led["cap_usd"] or cs + per_run > cap * H.OVERRUN:
            stop.set()
            return None
        try:
            rec = H.run_task(client, a.model, ARM, task, ctx, os.path.join(a.run, "work", f"{a.model}-{ARM}-{task['id']}-{idx}"), sys_t, tool, idx)
        except H.HarnessError as e:
            print(f"HARNESS ERROR {task['id']} run {idx}: {e}")
            stop.set()
            return None
        rec["head"] = HEAD
        with H.LOCK:
            with open(path, "a") as f:
                f.write(json.dumps(rec) + "\n")
        H.ledger_add(a.model, ARM, rec)
        print(f"{rec['key']} success={rec['success']} calls={rec['calls_n']} errors={rec['error_calls']} usd={rec['usd']:.4f}", flush=True)
        return rec

    with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
        list(ex.map(work, todo))
    print("stopped early by a cap or an error" if stop.is_set() else "cell complete")
    sys.stdout.flush()
    os._exit(1 if stop.is_set() else 0)


def opus_rule(run, recs=None):
    est = json.load(open(os.path.join(run, "estimate-pg-d5cf.json")))
    recs = new_runs(run) if recs is None else recs
    need = est["tasks"] * H.RUNS
    stats = collections.defaultdict(lambda: {"runs": 0, "in": 0, "read": 0, "write": 0, "out": 0})
    for r in recs:
        c = stats[r["model"]]
        c["runs"] += 1
        for k in ("in", "read", "write", "out"):
            c[k] += sum(q[k] for q in r["requests"])
    det = {"cells": {}}
    for m in MODELS[:2]:
        c = stats.get(m)
        if not c or c["runs"] < need:
            return False, f"cell {m}|{ARM} is not complete ({c['runs'] if c else 0} of {need} runs)", det
        measured, expected = H.usd_of(m, c), est["per_model"][m]["estimate_usd"]
        det["cells"][m] = {"measured_usd": round(measured, 4), "estimate_usd": expected, "ratio": round(measured / expected, 3)}
        if measured > H.OVERRUN * expected:
            return False, f"measured cost of {m}|{ARM} is {measured:.3f} USD, more than 1.25 times its estimate {expected:.3f}", det
    proj = H.usd_of(MODELS[2], stats[MODELS[1]])
    led = H.load_l5()
    opus_spent = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{MODELS[2]}|{ARM}")
    add = H.OPUS_MARGIN * max(0.0, proj - opus_spent)
    det.update({"opus_projected_usd_from_sonnet_tokens": round(proj, 4), "rerun_spent_usd": round(led["spent_usd"], 4), "projected_rerun_total_usd": round(led["spent_usd"] + add, 4),
                "rerun_cap_usd": led["cap_usd"]})
    if led["spent_usd"] + add > led["cap_usd"]:
        return False, f"re-run spent {led['spent_usd']:.3f} + 1.25 x projected Opus {proj:.3f} > re-run cap {led['cap_usd']}", det
    if study_total_before() + led["spent_usd"] + add > H.STUDY_CAP:
        return False, "the study cap would be passed", det
    return True, f"projected re-run total {det['projected_rerun_total_usd']:.3f} USD <= {led['cap_usd']}", det


def cmd_opus_check(a):
    ok, why, det = opus_rule(a.run)
    print(json.dumps(det, indent=1))
    print(("ALLOW: " if ok else "DROP: ") + why)


def cmd_cell_check(a):
    est = json.load(open(os.path.join(a.run, "estimate-pg-d5cf.json")))
    rs = [r for r in new_runs(a.run) if r["model"] == a.model]
    need = est["tasks"] * H.RUNS
    measured, expected = sum(r["usd"] for r in rs), est["per_model"][a.model]["estimate_usd"]
    k = sum(r["success"] for r in rs)
    print(f"cell {a.model}|{ARM} on d5cf2af42e: {len(rs)} of {need} runs, success {H.pct(k, len(rs)) if rs else '0/0'}, measured {measured:.4f} USD, estimate {expected:.4f} "
          f"(ratio {measured / expected:.2f}), re-run spent {H.load_l5()['spent_usd']:.4f} of {VARIANT_CAP}")
    if len(rs) < need:
        print("INCOMPLETE")
        sys.exit(1)
    if measured > H.OVERRUN * expected:
        print("OVER: the measured cost passes the estimate by more than 25 percent; stop and report")
        sys.exit(1)
    print("cell-check ok")


def construct(c):
    e = c["err"] or ""
    if "ILIKE is not supported" in e:
        return "ILIKE (0A000)"
    if c["sqlstate"] == "42P01":
        return "correlated scalar subquery (42P01)"
    if "string_agg" in e:
        return "string_agg (42883)"
    if "UPDATE of the column" in e:
        return "UPDATE of an edge column (0A000, by design)"
    return f"other ({c['sqlstate'] or c['errcls']})"


def cmd_table(a):
    new, reg = new_runs(a.run), [r for r in reg_runs() if r["arm"] == ARM]
    sc = reg_runs("runs-sql-script.jsonl")
    txt = H.table(new) if new else "(no runs yet)"
    lines = ["\nThe re-run next to the registered pg arm and the sql_script arm (Wilson 95%; disjoint = the registered reading rule)\n",
             "| model | pg on d5cf2af42e | registered pg | sql_script | vs registered pg | vs sql_script |", "|---|---|---|---|---|---|"]

    def cell(m, src):
        return [r for r in src if r["model"] == m]

    def fmt(rs):
        return H.pct(sum(r["success"] for r in rs), len(rs)) if rs else "no runs"

    def dj(x, y):
        if not x or not y:
            return ""
        l1, h1 = H.wilson(sum(r["success"] for r in x), len(x))
        l2, h2 = H.wilson(sum(r["success"] for r in y), len(y))
        return "disjoint" if h1 < l2 or h2 < l1 else "overlap"
    for m in MODELS:
        n_, g_, s_ = cell(m, new), cell(m, reg), cell(m, sc)
        lines.append(f"| {SHORT[m]} | {fmt(n_)} | {fmt(g_)} | {fmt(s_)} | {dj(n_, g_)} | {dj(n_, s_)} |")
    cls = collections.defaultdict(lambda: collections.Counter())
    for tag, src in (("registered", reg), ("d5cf2af42e", new)):
        for r in src:
            for c in r["calls"]:
                if not c["ok"]:
                    cls[construct(c)][(r["model"], tag)] += 1
    cols = [(m, t) for m in MODELS for t in ("registered", "d5cf2af42e")]
    lines += ["\nError calls by class, registered pg against pg on d5cf2af42e\n", "| class | " + " | ".join(f"{SHORT[m].split()[0]} {t}" for m, t in cols) + " |", "|---|" + "---|" * len(cols)]
    for k in sorted(cls, key=lambda k: -sum(cls[k].values())):
        lines.append(f"| {k} | " + " | ".join(str(cls[k][c]) for c in cols) + " |")
    lines.append("| calls | " + " | ".join(str(sum(len(r["calls"]) for r in (reg if t == "registered" else new) if r["model"] == m)) for m, t in cols) + " |")
    out = txt + "\n" + "\n".join(lines)
    open(os.path.join(a.run, "table-pg-d5cf.md"), "w").write(out + "\n")
    print(out)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("probes", "estimate", "run", "cell-check", "opus-check", "table"):
        p = sub.add_parser(name)
        p.add_argument("--run", default=RUN5C)
        p.add_argument("--model")
        p.add_argument("--tasks")
        p.add_argument("--label", default="d5cf2af42e")
        p.add_argument("--workers", type=int, default=3)
        p.add_argument("--cpus", default="12-15")
        p.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    if a.cmd == "run":
        H.apply_cpus(a.cpus)
    {"probes": cmd_probes, "estimate": cmd_estimate, "run": cmd_run, "cell-check": cmd_cell_check, "opus-check": cmd_opus_check, "table": cmd_table}[a.cmd](a)


if __name__ == "__main__":
    main()
