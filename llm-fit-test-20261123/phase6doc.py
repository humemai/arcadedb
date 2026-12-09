"""Phase 6, amendment 7.3: the extra arm `sql_doc` = the `sql_script` arm (ArcadeDB native SQL, a multi-statement call runs as one script) with a short
cheat sheet from the ArcadeDB SQL documentation appended to the system prompt. Rules: PREREG-phase6.md section 7.3. New file: nothing the running phase 6 driver
reads is changed. Registered code is imported: phase5 (H: run_task, Stub, ledger code, table), phase5s (SS: ScriptRun).
  phase6doc.py dry --run DIR                      stub runs without the API (expect 27 of 28 like the other arms; K3 is built to fail); writes dry-sql-doc.jsonl
  phase6doc.py estimate --run DIR                 cell caps (scenario B) into ledger6-doc.json
  phase6doc.py run --run DIR --model M [--smoke] [--tasks ..] [--workers N] [--dry-run]    one cell; needs ANTHROPIC_API_KEY in that command only
  phase6doc.py cell-check --run DIR --model M
  phase6doc.py table --run DIR
"""
import argparse
import concurrent.futures
import hashlib
import json
import os
import random
import sys
import threading

HERE = os.path.dirname(os.path.abspath(__file__))
os.environ["PGARM5_LEDGER"] = os.path.join(HERE, "ledger6-doc.json")  # before the import: the ledger code reads it at import
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import phase5 as H  # noqa: E402
import phase5s as SS  # noqa: E402

assert H.LEDGER5.endswith("ledger6-doc.json")
ARM = "sql_doc"
ARM_CAP = 3.0
MODELS2 = H.MODELS[:2]  # Haiku and Sonnet only (7.1)
SHEET = os.path.join(HERE, "prompts", "p6_arcadedb_sql_cheatsheet.md")
SHEET_SHA256 = "4a078abf1c9b96fc11d413f1b1b3ef6f4163c18ffd5823b5c8a87fede9e12225"
HEADER = "ArcadeDB SQL quick reference (from the ArcadeDB documentation):"
RUNS_FILE, SMOKE_FILE, DRY_FILE = "runs6-doc.jsonl", "runs6-doc-smoke.jsonl", "dry-sql-doc.jsonl"


class DocRun(SS.ScriptRun):
    def __init__(self, base_dir, work, timeout=SS.E.CALL_TIMEOUT):
        super().__init__(base_dir, work, timeout)
        self.arm = ARM


def system_and_tool(ctx):
    sys_t, tool = SS.system_and_tool(ctx)  # the sql_script prompt, unchanged
    raw = open(SHEET, "rb").read()
    assert hashlib.sha256(raw).hexdigest() == SHEET_SHA256, "the cheat sheet changed after it was frozen"
    sheet = raw.decode().rstrip("\n")
    return sys_t.rstrip("\n") + "\n\n" + HEADER + "\n" + sheet + "\n", tool


def cmd_dry(a):
    H.apply_cpus(a.cpus)
    ctx = H.load_ctx(a.run)
    tasks = ctx["tasks"]
    out_path = os.path.join(a.run, DRY_FILE)
    open(out_path, "w").close()
    sys_t, tool = system_and_tool(ctx)

    def work(job):
        task, idx = job
        eng = DocRun(ctx["base_dir"], os.path.join(a.run, "work", f"dry-{ARM}-{task['id']}"))
        stub = H.Stub(SS.BASE_ARM, task, eng, sys_t, tool, chunk=1 if task["id"] == "K3" else 6, err_first=(idx % 4 == 0), fail_once=(idx == 5))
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
            print("   not success:", r["task"], "state_norm_ok", r["state_norm_ok"], "answers_ok", r["answers_ok"])
    print("system prompt chars", len(sys_t), "psys tokens (stub)", done[0]["psys_tokens"])
    sys.stdout.flush()
    os._exit(0)


def cmd_estimate(a):
    dry = [json.loads(line) for line in open(os.path.join(a.run, DRY_FILE))]
    assert len(dry) == 28
    est = {"arm": ARM, "arm_cap_usd": ARM_CAP, "overrun": H.OVERRUN, "scenarios": H.SCEN, "per_model": {}}
    caps = {}
    for m in MODELS2:
        est["per_model"][m] = {sc: round(H.scenario_cost(dry, m, sp) * H.RUNS, 3) for sc, sp in H.SCEN.items()}
        caps[f"{m}|{ARM}"] = est["per_model"][m]["B"]
    est["psys_tokens"] = round(dry[0]["psys_tokens"])
    H.jdump(est, os.path.join(a.run, "estimate6-doc.json"))
    if not os.path.exists(H.LEDGER5):
        H.jdump({"phase": "6-doc", "cap_usd": ARM_CAP, "spent_usd": 0.0, "cell_caps": caps, "entries": []}, H.LEDGER5)
    print(json.dumps(est, indent=1))


def cmd_run(a):
    assert a.model in MODELS2, "Haiku and Sonnet only (7.1)"
    ctx = H.load_ctx(a.run)
    led = H.load_l5()
    cell = f"{a.model}|{ARM}"
    cap = led["cell_caps"][cell]
    tasks = [t for t in ctx["tasks"] if not a.tasks or t["id"] in a.tasks.split(",")]
    path = os.path.join(a.run, SMOKE_FILE if a.smoke else RUNS_FILE)
    have = {json.loads(line)["key"] for line in open(path)} if os.path.exists(path) else set()
    todo = [(t, i) for i in range(1, 2 if a.smoke else H.RUNS + 1) for t in tasks if f"{a.model}|{ARM}|{t['id']}|{i}" not in have]
    random.Random(6).shuffle(todo)
    per_run = cap / (len(ctx["tasks"]) * H.RUNS)
    if led["spent_usd"] + per_run > ARM_CAP:
        raise SystemExit(f"refuse: arm spent {led['spent_usd']:.3f} + one pessimistic run {per_run:.4f} > arm cap {ARM_CAP}")
    print(f"cell {cell}: {len(todo)} runs, estimate B {cap}, stop at {cap * H.OVERRUN:.4f}, arm spent {led['spent_usd']:.3f} of {ARM_CAP}", flush=True)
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
        cs = sum(e["usd"] for e in led["entries"] if e["cell"] == cell)
        if led["spent_usd"] + per_run > ARM_CAP or cs + per_run > cap * H.OVERRUN:
            stop.set()
            return None
        work_dir = os.path.join(a.run, "work", f"{a.model}-{ARM}-{task['id']}-{idx}")
        eng = DocRun(ctx["base_dir"], work_dir)
        try:
            rec = H.run_task(client, a.model, ARM, task, ctx, work_dir, sys_t, tool, idx, eng=eng)
        except H.HarnessError as e:
            eng.close()
            print(f"HARNESS ERROR {task['id']} run {idx}: {e}", flush=True)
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
    print("stopped early by a cap or an error" if stop.is_set() else "cell complete", flush=True)
    os._exit(1 if stop.is_set() else 0)


def cmd_cell_check(a):
    rs = [json.loads(line) for line in open(os.path.join(a.run, RUNS_FILE))]
    rs = [r for r in rs if r["model"] == a.model and r["arm"] == ARM]
    led = H.load_l5()
    cap = led["cell_caps"][f"{a.model}|{ARM}"]
    spent = sum(r["usd"] for r in rs)
    print(f"{a.model}|{ARM}: {len(rs)} of 84 runs, success {sum(r['success'] for r in rs)}, spent {spent:.4f}, estimate B {cap}, ratio {spent / cap:.2f}; arm spent {led['spent_usd']:.4f} of {ARM_CAP}")
    sys.exit(0 if len(rs) == 84 and spent <= cap * H.OVERRUN else 1)


def cmd_table(a):
    recs = [json.loads(line) for line in open(os.path.join(a.run, RUNS_FILE))]
    txt = H.table(recs)
    open(os.path.join(a.run, "table6-doc.md"), "w").write(txt + "\n")
    print(txt)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("dry", "estimate", "run", "cell-check", "table"):
        p = sub.add_parser(name)
        p.add_argument("--run", default=os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase6"))
        p.add_argument("--model")
        p.add_argument("--tasks")
        p.add_argument("--workers", type=int, default=3)
        p.add_argument("--cpus", default="0-3")
        p.add_argument("--dry-run", action="store_true")
        p.add_argument("--smoke", action="store_true")
    a = ap.parse_args()
    if a.cmd in ("run", "dry"):
        H.apply_cpus(a.cpus)
    {"dry": cmd_dry, "estimate": cmd_estimate, "run": cmd_run, "cell-check": cmd_cell_check, "table": cmd_table}[a.cmd](a)


if __name__ == "__main__":
    main()
