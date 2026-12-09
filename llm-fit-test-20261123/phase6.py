"""Phase 6: the phase 5 task study on the CURRENT head of the postgresql prototype, three arms (pg, sql_script, cypher) x three models, same 28 tasks x 3 runs.
Rules: PREREG-phase6.md. Registered code is imported, not edited: phase5 (H) supplies base, goldcheck, dry, run_task, table and the ledger code (pointed at
ledger6.json by PGARM5_LEDGER, set before the import); phase5s supplies ScriptRun (the `sql_script` tool). This file adds estimate, run and cell-check.
  phase6.py estimate --run DIR        cell caps from the dry runs (scenario C) into ledger6.json
  phase6.py run --run DIR --model M --arm A [--dry-run] [--workers N] [--tasks ..]   one cell; needs ANTHROPIC_API_KEY in that command only
  phase6.py cell-check --run DIR --model M --arm A
"""
import argparse
import concurrent.futures
import json
import os
import random
import sys
import threading

HERE = os.path.dirname(os.path.abspath(__file__))
os.environ["PGARM5_LEDGER"] = os.path.join(HERE, "ledger6.json")
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import phase5 as H  # noqa: E402
import phase5s as SS  # noqa: E402

assert H.LEDGER5.endswith("ledger6.json")
PHASE_CAP = 20.0
ARMS6 = ("pg", "sql_script", "cypher")
RUNS_FILE = "runs6.jsonl"
H.MODELS_ALL = H.MODELS


def dry_recs(run):
    out = {}
    for arm, f in (("pg", "dry.jsonl"), ("cypher", "dry.jsonl"), ("sql_script", "dry-sql-script.jsonl")):
        rs = [json.loads(line) for line in open(os.path.join(run, f))]
        out[arm] = [r for r in rs if r["arm"] == arm]
        assert len(out[arm]) == 28, (arm, len(out[arm]))
    return out


def cmd_estimate(a):
    dry = dry_recs(a.run)
    est = {"phase_cap_usd": PHASE_CAP, "overrun": H.OVERRUN, "scenarios": H.SCEN, "per_model": {}}
    caps = {}
    for m in H.MODELS:
        pm = {}
        for arm in ARMS6:
            pm[arm] = {sc: round(H.scenario_cost(dry[arm], m, sp) * H.RUNS, 3) for sc, sp in H.SCEN.items()}
            caps[f"{m}|{arm}"] = pm[arm]["B"]
        est["per_model"][m] = pm
    est["sum_A"] = round(sum(est["per_model"][m][x]["A"] for m in H.MODELS for x in ARMS6), 3)
    est["sum_B"] = round(sum(est["per_model"][m][x]["B"] for m in H.MODELS for x in ARMS6), 3)
    est["sum_B_caps"] = round(sum(caps.values()), 3)
    H.jdump(est, os.path.join(a.run, "estimate6.json"))
    led = {"phase": 6, "cap_usd": PHASE_CAP, "spent_usd": 0.0, "cell_caps": caps, "entries": []}
    if not os.path.exists(H.LEDGER5):
        H.jdump(led, H.LEDGER5)
    print(json.dumps(est, indent=1))


def cmd_run(a):
    ctx = H.load_ctx(a.run)
    led = H.load_l5()
    cap = led["cell_caps"][f"{a.model}|{a.arm}"]
    cell_spent = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{a.model}|{a.arm}")
    need = max(0.0, cap - cell_spent)
    if led["spent_usd"] + need > PHASE_CAP:
        raise SystemExit(f"refuse: spent {led['spent_usd']:.2f} + cell cap remainder {need:.2f} > phase cap {PHASE_CAP}")
    tasks = [t for t in ctx["tasks"] if not a.tasks or t["id"] in a.tasks.split(",")]
    path = os.path.join(a.run, "runs6-smoke.jsonl" if a.smoke else RUNS_FILE)  # --smoke: one run per task, own file, same ledger
    have = {json.loads(line)["key"] for line in open(path)} if os.path.exists(path) else set()
    todo = [(t, i) for i in range(1, 2 if a.smoke else H.RUNS + 1) for t in tasks if f"{a.model}|{a.arm}|{t['id']}|{i}" not in have]
    random.Random(6).shuffle(todo)
    per_run = cap / (len(ctx["tasks"]) * H.RUNS)
    print(f"cell {a.model}|{a.arm}: {len(todo)} runs, cell cap {cap}, stop at {cap * H.OVERRUN:.4f}, phase spent {led['spent_usd']:.3f} of {PHASE_CAP}", flush=True)
    if a.dry_run:
        print("dry run of the guard: nothing sent")
        return
    import anthropic
    client = anthropic.Anthropic(max_retries=4, timeout=300.0)
    if a.arm == "sql_script":
        sys_t, tool = SS.system_and_tool(ctx)
    else:
        sys_t, tool = H.system_text(a.arm, ctx), H.tool_def(a.arm)
    stop = threading.Event()

    def work(job):
        task, idx = job
        if stop.is_set():
            return None
        led = H.load_l5()
        cs = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{a.model}|{a.arm}")
        if led["spent_usd"] + per_run > PHASE_CAP or cs + per_run > cap * H.OVERRUN:
            stop.set()
            return None
        work_dir = os.path.join(a.run, "work", f"{a.model}-{a.arm}-{task['id']}-{idx}")
        eng = SS.ScriptRun(ctx["base_dir"], work_dir) if a.arm == "sql_script" else None
        try:
            rec = H.run_task(client, a.model, a.arm, task, ctx, work_dir, sys_t, tool, idx, eng=eng)
        except H.HarnessError as e:
            if eng:
                eng.close()
            print(f"HARNESS ERROR {task['id']} run {idx}: {e}", flush=True)
            stop.set()
            return None
        with H.LOCK:
            with open(path, "a") as f:
                f.write(json.dumps(rec) + "\n")
        H.ledger_add(a.model, a.arm, rec)
        print(f"{rec['key']} success={rec['success']} calls={rec['calls_n']} errors={rec['error_calls']} usd={rec['usd']:.4f}", flush=True)
        return rec

    with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
        list(ex.map(work, todo))
    print("stopped early by a cap or an error" if stop.is_set() else "cell complete", flush=True)
    os._exit(1 if stop.is_set() else 0)


def cmd_cell_check(a):
    rs = [json.loads(line) for line in open(os.path.join(a.run, RUNS_FILE))]
    rs = [r for r in rs if r["model"] == a.model and r["arm"] == a.arm]
    led = H.load_l5()
    cap = led["cell_caps"][f"{a.model}|{a.arm}"]
    spent = sum(r["usd"] for r in rs)
    print(f"{a.model}|{a.arm}: {len(rs)} of 84 runs, success {sum(r['success'] for r in rs)}, spent {spent:.4f}, cap {cap}, ratio {spent / cap:.2f}; phase spent {led['spent_usd']:.4f} of {PHASE_CAP}")
    sys.exit(0 if len(rs) == 84 and spent <= cap * H.OVERRUN else 1)


def cmd_table(a):
    recs = [json.loads(line) for line in open(os.path.join(a.run, RUNS_FILE))]
    txt = H.table(recs)
    open(os.path.join(a.run, "table6.md"), "w").write(txt + "\n")
    print(txt)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("estimate", "run", "cell-check", "table"):
        p = sub.add_parser(name)
        p.add_argument("--run", default=os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase6"))
        p.add_argument("--model")
        p.add_argument("--arm")
        p.add_argument("--tasks")
        p.add_argument("--workers", type=int, default=3)
        p.add_argument("--cpus", default="0-3")
        p.add_argument("--dry-run", action="store_true")
        p.add_argument("--smoke", action="store_true")
    a = ap.parse_args()
    if a.cmd == "run":
        H.apply_cpus(a.cpus)
    {"estimate": cmd_estimate, "run": cmd_run, "cell-check": cmd_cell_check, "table": cmd_table}[a.cmd](a)


if __name__ == "__main__":
    main()
