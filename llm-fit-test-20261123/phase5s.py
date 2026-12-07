"""Phase 5, addendum 2: the POST HOC SENSITIVITY arm `sql_script`. Rules: PREREG-phase5-addendum2.md (written before any run of this arm).
The registered 12 cells (4 arms x 3 models) stay the headline and are never replaced. This arm is the registered `sql` arm (same 28 tasks,
same prompts, same catalog text, same models, 3 runs per task) with one difference in the tool: a call whose text holds several statements
runs as ONE script (`sqlscript` language: LET variables outlive their statement, BEGIN and COMMIT are part of the script), a call with a
single statement still runs as one `sql` command, exactly as in the registered arm. Nothing of the registered code is changed: this file
imports phase5 (H) and phase5_engine (E) and adds a run class, a stub, a guard and the commands.

  phase5s.py goldcheck --run DIR     gold operations of every task as one script per session on the arm, plus script-semantics probes and a replay of the registered NullPointerException calls
  phase5s.py dry       --run DIR     the whole harness against the stub model on this arm (no network)
  phase5s.py estimate  --run DIR     estimate per cell (the measured cost of the registered sql cell of the same model) and the caps in ledger5.json
  phase5s.py run       --run DIR --model M [--dry-run] [--workers N] [--tasks ..]    one cell, guarded; needs ANTHROPIC_API_KEY in that command only
  phase5s.py cell-check --run DIR --model M   complete, and not more than 25 percent over its estimate
  phase5s.py opus-check --run DIR             the registered stop rule for Opus, applied to this arm and its cap
  phase5s.py table     --run DIR              the table of this arm next to the registered pg and sql arms
"""
import argparse
import collections
import concurrent.futures
import json
import os
import random
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import phase5 as H  # noqa: E402
import phase5_engine as E  # noqa: E402
import phase5_store as S  # noqa: E402
import seed3  # noqa: E402

ARM = "sql_script"
BASE_ARM = "sql"  # prompts, catalog text and stub plans of the registered arm
VARIANT_CAP = 6.0  # USD for the whole variant, in ledger5.json
CELL_CAP_FACTOR = 2.0  # a cell is capped at twice the measured cost of the registered sql cell of the same model
MODELS = H.MODELS
RUNS_FILE, DRY_FILE = "runs-sql-script.jsonl", "dry-sql-script.jsonl"


class ScriptRun(E.ArcadeRun):
    """The registered ArcadeDB sql engine run, with a script path for calls that hold several statements."""

    def __init__(self, base_dir, work, timeout=E.CALL_TIMEOUT):
        super().__init__(BASE_ARM, base_dir, work, timeout)
        self.arm = ARM

    def _script(self, text):
        db = self.db
        if not db.isTransactionActive():
            db.begin()  # the engine runs a script's writes inside a transaction; a script's own BEGIN and COMMIT work inside this one
        try:
            rs = db.command("sqlscript", text)
            cols, rows = [], []
            try:
                while rs.hasNext():
                    r = rs.next()
                    names = [str(n) for n in r.getPropertyNames()]
                    if not cols:
                        cols = names
                    rows.append([E.P.pyval(r.getProperty(n)) for n in names])
            finally:
                rs.close()
            if db.isTransactionActive():
                db.commit()
            return cols, rows
        except BaseException:
            if db.isTransactionActive():
                try:
                    db.rollback()
                except Exception:  # noqa: BLE001
                    pass
            raise

    def tool(self, statement):
        stmts = seed3.split_statements(statement or "")
        if len(stmts) <= 1:
            return super().tool(statement)  # the registered path: one statement, one `sql` command
        t0 = time.time()
        text = ";\n".join(stmts) + ";"
        try:
            cols, rows = self.call(self._script, text)
        except E.EngineTimeout:
            raise
        except Exception as e:  # noqa: BLE001
            state, cls, msg = E.P.jerr(e)
            return E.err_result(state, cls, msg, ARM, round((time.time() - t0) * 1000, 1))
        return E.ok_result(cols, rows, len(stmts), round((time.time() - t0) * 1000, 1))


def system_and_tool(ctx):
    return H.system_text(BASE_ARM, ctx), H.tool_def(BASE_ARM)


# ---------------------------------------------------------------- gold check, probes, replay
def probe_cases():
    T = "(SELECT FROM Topic WHERE name = 'travel')"
    v = "VERTEX Memory SET id = 121, content = '%s', kind = 'note', importance = 1, created = '2026-07-01'"
    return [("script with BEGIN, LET, CREATE EDGE FROM $m, COMMIT", f"BEGIN; LET m = CREATE {v % 'p1'}; CREATE EDGE ABOUT FROM $m TO {T}; COMMIT;", "vertex_and_edge"),
            ("script with LET and no BEGIN (the tool opens the transaction)", f"LET m = CREATE {v % 'p2'}; CREATE EDGE ABOUT FROM $m TO {T};", "vertex_and_edge"),
            ("script whose second statement does not parse", f"CREATE {v % 'p3'}; SELEC 1;", "nothing"),
            ("script whose second statement breaks the unique id at run time", f"CREATE {v % 'p4'}; CREATE {v % 'p4b'};", "nothing")]


def cmd_goldcheck(a):
    ctx = H.load_ctx(a.run)
    res = {"tasks": {}, "probes": {}, "replay": {}}
    work = os.path.join(a.run, "work", "gold-sql-script")
    for task in ctx["tasks"]:
        eng = ScriptRun(ctx["base_dir"], work)
        v = {"ok": False, "error": None, "diff": None, "calls": 0, "script_calls": 0}
        try:
            for sess in task["sessions"]:
                stmts = S.render_session(sess["ops"], "sql")
                if stmts:  # one call per session: the whole session as one script when it has several statements
                    r = eng.tool("; ".join(stmts))
                    v["calls"] += 1
                    v["script_calls"] += len(stmts) > 1
                    if not r["ok"]:
                        v["error"] = r["text"][:300]
                        raise H.HarnessError
                eng.end_session()
            diff = H.state_diff(S.norm_state(task["final_state"]), S.norm_state(eng.state()))
            v["diff"], v["ok"] = diff or None, not diff
        except H.HarnessError:
            pass
        finally:
            eng.close()
        res["tasks"][task["id"]] = v
    for name, text, expect in probe_cases():
        eng = ScriptRun(ctx["base_dir"], work)
        r = eng.tool(text)
        mem = eng.call(lambda: eng._q("SELECT id, content FROM Memory WHERE id = 121"))
        edge = eng.call(lambda: eng._q("SELECT out.id FROM ABOUT WHERE out.id = 121"))
        got = "vertex_and_edge" if mem and edge else ("vertex_only" if mem else "nothing")
        res["probes"][name] = {"call_ok": r["ok"], "error": None if r["ok"] else r["text"][:160], "state": got, "expected": expect, "as_expected": got == expect}
        eng.close()
    runs = [json.loads(line) for line in open(os.path.join(a.run, "runs.jsonl"))]
    npe = [(r, c) for r in runs if r["arm"] == BASE_ARM for c in r["calls"] if not c["ok"] and c["errcls"] == "NullPointerException"]
    rep = {"calls": len(npe), "multi_statement": 0, "ok_as_script": 0, "error_texts": collections.Counter()}
    for r, c in npe:
        if len(seed3.split_statements(c["stmt"])) < 2:
            continue
        rep["multi_statement"] += 1
        eng = ScriptRun(ctx["base_dir"], work)
        try:
            out = eng.tool(c["stmt"])
        finally:
            eng.close()
        if out["ok"]:
            rep["ok_as_script"] += 1
        else:
            rep["error_texts"][out["text"][:90]] += 1
    rep["error_texts"] = dict(rep["error_texts"])
    res["replay"] = rep
    H.jdump(res, os.path.join(a.run, "goldcheck-sql-script.json"))
    n_ok = sum(1 for v in res["tasks"].values() if v["ok"])
    print(f"{ARM}: gold as one script per session reproduces the reference state for {n_ok} of {len(res['tasks'])} tasks (script calls: {sum(v['script_calls'] for v in res['tasks'].values())})")
    for tid, v in res["tasks"].items():
        if not v["ok"]:
            print("  ", tid, v["error"] or json.dumps(v["diff"])[:300])
    for k, v in res["probes"].items():
        print("probe:", k, "->", v)
    print("replay of the registered NullPointerException calls:", json.dumps(res["replay"]))
    sys.stdout.flush()
    os._exit(0 if n_ok == len(res["tasks"]) and all(v["as_expected"] for v in res["probes"].values()) else 1)


# ---------------------------------------------------------------- dry run and estimate
def cmd_dry(a):
    H.apply_cpus(a.cpus)
    ctx = H.load_ctx(a.run)
    tasks = [t for t in ctx["tasks"] if not a.tasks or t["id"] in a.tasks.split(",")]
    out_path = os.path.join(a.run, DRY_FILE)
    open(out_path, "w").close()
    sys_t, tool = system_and_tool(ctx)

    def work(job):
        task, idx = job
        eng = ScriptRun(ctx["base_dir"], os.path.join(a.run, "work", f"dry-{ARM}-{task['id']}"))
        stub = H.Stub(BASE_ARM, task, eng, sys_t, tool, chunk=1 if task["id"] == "K3" else 6, err_first=(idx % 4 == 0), fail_once=(idx == 5))
        try:
            rec = H.run_task(H.stub_client(stub), "claude-haiku-5-5", ARM, task, ctx, "", sys_t, tool, idx, sleep=0.0, eng=eng)
        except BaseException:
            eng.close()
            raise
        rec.update({"dry": True, "psys_tokens": stub.psys})
        with H.LOCK:
            with open(out_path, "a") as f:
                f.write(json.dumps(rec) + "\n")
        return rec

    with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
        done = list(ex.map(work, [(t, i) for i, t in enumerate(tasks)]))
    ok = [r for r in done if r["success"]]
    print(f"dry {ARM}: {len(ok)} of {len(done)} scripted runs reach the gold state and answers; calls {sum(r['calls_n'] for r in done)}, "
          f"error calls {sum(r['error_calls'] for r in done)}, budget exhausted {sum(1 for r in done if r['budget_exhausted'])}, "
          f"script calls {sum(1 for r in done for c in r['calls'] if ';' in c['stmt'])}")
    for r in done:
        if not r["success"]:
            print("   not success:", r["task"], "state_norm_ok", r["state_norm_ok"], "answers_ok", r["answers_ok"], json.dumps(r["diff"])[:200] if r["diff"] else "")
    sys.stdout.flush()
    os._exit(0)


def registered_cost(run, model):
    runs = [json.loads(line) for line in open(os.path.join(run, "runs.jsonl"))]
    return sum(r["usd"] for r in runs if r["model"] == model and r["arm"] == BASE_ARM)


def cmd_estimate(a):
    dry = [json.loads(line) for line in open(os.path.join(a.run, DRY_FILE))]
    est = {"arm": ARM, "variant_cap_usd": VARIANT_CAP, "cell_cap_factor": CELL_CAP_FACTOR, "tasks": len({r["task"] for r in dry}), "per_model": {}}
    for m in MODELS:
        reg = registered_cost(a.run, m)
        est["per_model"][m] = {"registered_sql_cell_usd": round(reg, 4), "estimate_usd": round(reg, 4), "cell_cap_usd": round(CELL_CAP_FACTOR * reg, 4),
                               **{f"scenario_{s}": round(H.scenario_cost(dry, m, sp) * H.RUNS, 3) for s, sp in H.SCEN.items()}}
    est["sum_cell_caps_usd"] = round(sum(v["cell_cap_usd"] for v in est["per_model"].values()), 4)
    est["sum_cell_caps_haiku_sonnet_usd"] = round(sum(est["per_model"][m]["cell_cap_usd"] for m in MODELS[:2]), 4)
    est["dry"] = {"runs": len(dry), "success": sum(1 for r in dry if r["success"]), "mean_stub_calls": round(sum(r["calls_n"] for r in dry) / len(dry), 2)}
    assert est["sum_cell_caps_usd"] <= VARIANT_CAP, "the three cell caps must fit under the variant cap"
    H.jdump(est, os.path.join(a.run, "estimate-sql-script.json"))
    led = H.load_l5()
    led["variant_caps"] = {ARM: VARIANT_CAP}
    for m in MODELS:
        led["cell_caps"][f"{m}|{ARM}"] = est["per_model"][m]["cell_cap_usd"] if m != MODELS[2] else None  # Opus: set by the stop rule
    led["variant_note"] = ("sql_script: POST HOC SENSITIVITY arm of addendum 2 (the registered sql arm with scripts run as one script). Its cap of 6 USD is "
                           "for the whole variant and counts inside the phase 5 spend. The registered 12 cells are never replaced.")
    H.jdump(led, H.LEDGER5)
    print(json.dumps(est, indent=1))


# ---------------------------------------------------------------- guard, run, checks
def variant_spent(led):
    return sum(e["usd"] for e in led["entries"] if e["cell"].endswith("|" + ARM))


def variant_runs(run):
    p = os.path.join(run, RUNS_FILE)
    return [json.loads(line) for line in open(p)] if os.path.exists(p) else []


def opus_rule_variant(run, recs=None):
    """The registered rule applied to this arm: Haiku and Sonnet cells complete, no cell more than 25 percent over its estimate (the measured
    cost of the registered sql cell of the same model), and the ledger plus the Sonnet token counts priced as Opus with a 25 percent margin
    under the variant cap, the phase cap and the study cap."""
    est = json.load(open(os.path.join(run, "estimate-sql-script.json")))
    recs = variant_runs(run) if recs is None else recs
    need = est["tasks"] * H.RUNS
    det = {"cells": {}}
    stats = collections.defaultdict(lambda: {"runs": 0, "in": 0, "read": 0, "write": 0, "out": 0})
    for r in recs:
        c = stats[r["model"]]
        c["runs"] += 1
        for k in ("in", "read", "write", "out"):
            c[k] += sum(q[k] for q in r["requests"])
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
    det.update({"opus_projected_usd_from_sonnet_tokens": round(proj, 4), "variant_spent_usd": round(variant_spent(led), 4), "projected_variant_total_usd": round(variant_spent(led) + add, 4),
                "variant_cap_usd": VARIANT_CAP, "projected_phase_total_usd": round(led["spent_usd"] + add, 4), "phase_cap_usd": led["cap_usd"]})
    if variant_spent(led) + add > VARIANT_CAP:
        return False, f"variant spent {variant_spent(led):.3f} + 1.25 x projected Opus {proj:.3f} > variant cap {VARIANT_CAP}", det
    if led["spent_usd"] + add > led["cap_usd"] or H.study_spent() + led["spent_usd"] + add > H.STUDY_CAP:
        return False, "the phase or study cap would be passed", det
    return True, f"projected variant total {det['projected_variant_total_usd']:.3f} USD <= {VARIANT_CAP}", det


def cmd_opus_check(a):
    ok, why, det = opus_rule_variant(a.run)
    print(json.dumps(det, indent=1))
    print(("ALLOW: " if ok else "DROP: ") + why)


def cmd_cell_check(a):
    est = json.load(open(os.path.join(a.run, "estimate-sql-script.json")))
    rs = [r for r in variant_runs(a.run) if r["model"] == a.model]
    need = est["tasks"] * H.RUNS
    measured, expected = sum(r["usd"] for r in rs), est["per_model"][a.model]["estimate_usd"]
    k = sum(r["success"] for r in rs)
    print(f"cell {a.model}|{ARM}: {len(rs)} of {need} runs, success {H.pct(k, len(rs)) if rs else '0/0'}, measured {measured:.4f} USD, estimate {expected:.4f} "
          f"(ratio {measured / expected:.2f}), variant spent {variant_spent(H.load_l5()):.4f} of {VARIANT_CAP}")
    if len(rs) < need:
        print("INCOMPLETE")
        sys.exit(1)
    if measured > H.OVERRUN * expected:
        print("OVER: the measured cost passes the estimate by more than 25 percent; stop and report")
        sys.exit(1)
    print("cell-check ok")


def cmd_run(a):
    ctx = H.load_ctx(a.run)
    est = json.load(open(os.path.join(a.run, "estimate-sql-script.json")))
    led = H.load_l5()
    if a.model == MODELS[2]:
        ok, why, _ = opus_rule_variant(a.run)
        if not ok:
            raise SystemExit(f"refuse: the stop rule for {a.model} on {ARM} says DROP: {why}")
        cap = est["per_model"][a.model]["cell_cap_usd"]
    else:
        cap = led["cell_caps"].get(f"{a.model}|{ARM}")
    if cap is None:
        raise SystemExit(f"refuse: no cap for {a.model}|{ARM} in the ledger (run `estimate` first)")
    cell_spent = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{a.model}|{ARM}")
    need = max(0.0, cap - cell_spent)
    if variant_spent(led) + need > VARIANT_CAP:
        raise SystemExit(f"refuse: variant spent {variant_spent(led):.3f} + cell cap remainder {need:.3f} > variant cap {VARIANT_CAP}")
    if led["spent_usd"] + need > led["cap_usd"] or H.study_spent() + led["spent_usd"] + need > H.STUDY_CAP:
        raise SystemExit("refuse: the phase or study cap would be passed")
    tasks = [t for t in ctx["tasks"] if not a.tasks or t["id"] in a.tasks.split(",")]
    path = os.path.join(a.run, RUNS_FILE)
    have = {r["key"] for r in variant_runs(a.run)}
    todo = [(t, i) for i in range(1, H.RUNS + 1) for t in tasks if f"{a.model}|{ARM}|{t['id']}|{i}" not in have]
    random.Random(5).shuffle(todo)
    per_run = cap / (len(ctx["tasks"]) * H.RUNS)
    print(f"cell {a.model}|{ARM}: {len(todo)} runs to do, cell cap {cap}, variant spent {variant_spent(led):.4f} of {VARIANT_CAP}, phase spent {led['spent_usd']:.3f} of {led['cap_usd']}")
    if a.dry_run:
        print("dry run of the guard: nothing sent")
        return
    import anthropic
    client = anthropic.Anthropic(max_retries=4, timeout=300.0)
    sys_t, tool = system_and_tool(ctx)
    stop = threading.Event()

    def work(job):
        task, idx = job
        if stop.is_set():
            return None
        led = H.load_l5()
        cs = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{a.model}|{ARM}")
        if variant_spent(led) + per_run > VARIANT_CAP or cs + per_run > cap * H.OVERRUN or led["spent_usd"] + per_run > led["cap_usd"]:
            stop.set()
            return None
        eng = ScriptRun(ctx["base_dir"], os.path.join(a.run, "work", f"{a.model}-{ARM}-{task['id']}-{idx}"))
        try:
            rec = H.run_task(client, a.model, ARM, task, ctx, "", sys_t, tool, idx, eng=eng)
        except H.HarnessError as e:
            eng.close()
            print(f"HARNESS ERROR {task['id']} run {idx}: {e}")
            stop.set()
            return None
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


def cmd_table(a):
    recs = variant_runs(a.run)
    reg = [json.loads(line) for line in open(os.path.join(a.run, "runs.jsonl"))]
    allr = recs + [r for r in reg if r["arm"] in ("pg", "sql")]
    txt = H.table(allr)
    lines = ["\nThe sensitivity arm next to the registered pg and sql arms (Wilson 95%; disjoint = the registered reading rule)\n",
             "| model | sql_script | sql (registered) | pg (registered) | sql_script vs sql disjoint | sql_script vs pg disjoint |", "|---|---|---|---|---|---|"]

    def cell(m, arm, src):
        return [r for r in src if r["model"] == m and r["arm"] == arm]

    def fmt(rs):
        return H.pct(sum(r["success"] for r in rs), len(rs)) if rs else "no runs"

    def dj(x, y):
        if not x or not y:
            return ""
        l1, h1 = H.wilson(sum(r["success"] for r in x), len(x))
        l2, h2 = H.wilson(sum(r["success"] for r in y), len(y))
        return "yes" if h1 < l2 or h2 < l1 else "no"
    for m in MODELS:
        s, q, p = cell(m, ARM, recs), cell(m, "sql", reg), cell(m, "pg", reg)
        lines.append(f"| {m} | {fmt(s)} | {fmt(q)} | {fmt(p)} | {dj(s, q)} | {dj(s, p)} |")
    out = txt + "\n" + "\n".join(lines)
    open(os.path.join(a.run, "table-sql-script.md"), "w").write(out + "\n")
    print(out)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("goldcheck", "dry", "estimate", "run", "cell-check", "opus-check", "table"):
        p = sub.add_parser(name)
        p.add_argument("--run", default=os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase5"))
        p.add_argument("--model")
        p.add_argument("--tasks")
        p.add_argument("--workers", type=int, default=3)
        p.add_argument("--cpus", default="12-15")
        p.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    if a.cmd in ("goldcheck", "run"):
        H.apply_cpus(a.cpus)
    {"goldcheck": cmd_goldcheck, "dry": cmd_dry, "estimate": cmd_estimate, "run": cmd_run, "cell-check": cmd_cell_check, "opus-check": cmd_opus_check,
     "table": cmd_table}[a.cmd](a)


if __name__ == "__main__":
    main()
