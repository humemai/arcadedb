"""Phase 7: one-shot hard-question benchmark. Rules: PREREG-phase7.md. Registered code imported: phase5_engine, armlib (extract_B, PRICE, wilson), vendor/resultcmp.
  phase7_run.py dry   --run DIR                     the reference queries stand in for the model (no API): every arm must score 108/108, pg also on PG 18.7
  phase7_run.py smoke --run DIR --model M           4 questions per arm (E01 M07 H07 W01), own file; needs ANTHROPIC_API_KEY in that command only
  phase7_run.py estimate --run DIR                  cell caps (1.25 x estimate B) into ledger7.json from the smoke token counts
  phase7_run.py run   --run DIR --model M --arm A   one cell (all questions); needs the key; guarded by ledger7.json
  phase7_run.py table --run DIR                     tables from runs7.jsonl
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
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import armlib as AL  # noqa: E402
import phase5_engine as E  # noqa: E402
import phase7 as P7  # noqa: E402
import phase7_lib as L  # noqa: E402

ARMS = L.ARMS7
MODELS = ["claude-haiku-5-5", "claude-sonnet-5-5"]
PHASE_CAP = float(os.environ.get("PHASE7_CAP", "21.0"))
OVERRUN = 1.25
LEDGER = os.path.join(HERE, os.environ.get("PHASE7_LEDGER", "ledger7.json"))
SHEET = os.path.join(HERE, "prompts", "p6_arcadedb_sql_cheatsheet.md")
SHEET_SHA256 = "4a078abf1c9b96fc11d413f1b1b3ef6f4163c18ffd5823b5c8a87fede9e12225"
HEADER = "ArcadeDB SQL quick reference (from the ArcadeDB documentation):"
QFILE_SHA256 = "a6e560496a935098de32c30aacceb4e7581626e22321f28fc16a96ef8f92f928"  # questions7.json, frozen before any model call
LOCK = threading.Lock()
SMOKE_IDS = ["E01", "M07", "H07", "W01"]
PARAMS = json.load(open(os.path.join(HERE, "prompts", "p7_params.json")))
SAMPLES = int(PARAMS["samples"])


def finish(code):
    L.pg_stop()
    sys.stdout.flush()
    os._exit(code)


def jdump(o, p):
    with open(p + ".new", "w") as f:
        json.dump(o, f, indent=1, default=str)
    os.replace(p + ".new", p)


def system_for(arm, cats):
    lang = json.load(open(os.path.join(HERE, "prompts", "p5_language.json")))[L.ENGINE_ARM[arm]]
    tpl = open(os.path.join(HERE, "prompts", "p7_system.txt")).read()
    txt = tpl.replace("{language}", lang).replace("{catalog}", cats[L.ENGINE_ARM[arm]])
    if arm == "sql_doc":
        raw = open(SHEET, "rb").read()
        assert hashlib.sha256(raw).hexdigest() == SHEET_SHA256, "the cheat sheet changed"
        txt = txt.rstrip("\n") + "\n\n" + HEADER + "\n" + raw.decode().rstrip("\n") + "\n"
    return txt


def load(run):
    qp = os.path.join(HERE, "questions7.json")
    qs = json.load(open(qp))
    if QFILE_SHA256 and hashlib.sha256(open(qp, "rb").read()).hexdigest() != QFILE_SHA256:
        raise SystemExit("refuse: questions7.json differs from the frozen file")
    return {"qs": qs, "cats": json.load(open(os.path.join(run, "catalogs.json"))), "gold": json.load(open(os.path.join(run, "gold7.json"))),
            "base": os.path.join(run, "base")}


def usd_of(model, u):
    """Uncached input and output at list price; cache reads at 0.1 x and cache writes at 1.25 x the input price (as phase 5 and 6)."""
    pin = AL.PRICE[model][0]
    return AL.usd(model, u["in"], u["out"], batch=False) + (u.get("read", 0) * 0.1 + u.get("write", 0) * 1.25) * pin / 1e6


_pg = {}


def pg18():
    with LOCK:
        if "c" not in _pg:
            _pg["c"] = L.pg_start()
            import phase7_store as ST
            L.pg_load(_pg["c"], ST.build_seed7())
            _pg["lock"] = threading.Lock()
    return _pg["c"], _pg["lock"]


def score_text(arm, q, text, ctx, work):
    """Execute the extracted text once on the engine (and, for pg, once on PG 18.7). Returns the record part."""
    gold = ctx["gold"][q["id"]]
    r = L.run_arm(arm, ctx["base"], text, work, want_state=q["kind"] == "write")
    status = P7.judge(q, r, gold)
    rec = {"status": status, "sqlstate": r["sqlstate"], "error": r["msg"], "n_rows": len(r["rows"])}
    if arm == "pg":
        c, lk = pg18()
        with lk:
            try:
                g = L.pg_gold(c, text, q["kind"] == "write")
                if q["kind"] == "write":
                    ok = L.compare_state(gold["state"], g["state"])
                else:
                    ok = L.compare_rows(gold["rows"], g["rows"], q["ordered"])
                rec.update({"pg18": "ok" if ok else "wrong", "pg18_error": None})
            except Exception as e:  # noqa: BLE001
                try:
                    c.rollback()
                    c.autocommit = True
                except Exception:  # noqa: BLE001
                    pass
                rec.update({"pg18": "error", "pg18_error": str(e)[:300]})
    return rec


def api_call(client, model, system, question):
    import anthropic
    # the system prompt (language, catalog, cheat sheet) is the same for every question of a cell: cached as in phases 5 and 6; billing only, the model sees the same text
    kw = dict(model=model, max_tokens=PARAMS["max_tokens"], system=[{"type": "text", "text": system, "cache_control": {"type": "ephemeral"}}], messages=[{"role": "user", "content": question}],
              output_config={"effort": PARAMS["effort"]})
    if PARAMS.get("temperature") is not None:
        kw["temperature"] = PARAMS["temperature"]
    for attempt in range(5):
        try:
            return client.messages.create(**kw)
        except anthropic.BadRequestError as e:
            raise RuntimeError(f"400 from the API: {str(e)[:300]}")
        except (anthropic.RateLimitError, anthropic.InternalServerError, anthropic.APIConnectionError, anthropic.APITimeoutError):
            import time
            time.sleep(15 * (attempt + 1))
    raise RuntimeError("infrastructure error after retries")


def one(client, model, arm, q, ctx, run, ref_texts=None, sample=0):
    """One question, one shot (one sample of SAMPLES). client None = dry run with the reference query as the reply."""
    sysmsg = system_for(arm, ctx["cats"])
    if client is None:
        reply, usage, stop = "```\n" + ref_texts[L.ENGINE_ARM[arm]][q["id"]] + "\n```", {"in": 0, "out": 0}, "dry"
    else:
        resp = api_call(client, model, sysmsg, q["text"])
        reply = "".join(b.text for b in resp.content if b.type == "text")
        usage = {"in": int(resp.usage.input_tokens or 0), "out": int(resp.usage.output_tokens or 0),
                 "read": int(getattr(resp.usage, "cache_read_input_tokens", 0) or 0), "write": int(getattr(resp.usage, "cache_creation_input_tokens", 0) or 0)}
        stop = resp.stop_reason
    text = AL.extract_B(reply)
    work = os.path.join(run, "work", f"{model}-{arm}-{q['id']}-s{sample}")
    rec = {"key": f"{model}|{arm}|{q['id']}|s{sample}", "model": model, "arm": arm, "q": q["id"], "sample": sample, "tier": q["tier"], "family": q["family"], "kind": q["kind"],
           "reply": reply, "text": text, "usage": usage, "stop": stop, "usd": usd_of(model, usage) if client else 0.0}
    if stop == "refusal" or not text.strip():
        rec.update({"status": "refused_model", "sqlstate": None, "error": None, "n_rows": 0})
    else:
        rec.update(score_text(arm, q, text, ctx, work))
    return rec


# ---------------------------------------------------------------- ledger
def load_ledger():
    if os.path.exists(LEDGER):
        return json.load(open(LEDGER))
    return {"phase": 7, "cap_usd": PHASE_CAP, "spent_usd": 0.0, "cell_caps": {}, "entries": []}


def ledger_add(cell, rec):
    with LOCK:
        led = load_ledger()
        e = next((x for x in led["entries"] if x["cell"] == cell), None)
        if e is None:
            e = {"cell": cell, "runs": 0, "in": 0, "out": 0, "usd": 0.0}
            led["entries"].append(e)
        e["runs"] += 1
        e["in"] += rec["usage"]["in"]
        e["out"] += rec["usage"]["out"]
        e["usd"] = round(e["usd"] + rec["usd"], 6)
        led["spent_usd"] = round(sum(x["usd"] for x in led["entries"]), 6)
        jdump(led, LEDGER)


def cell_spent(led, cell):
    return sum(e["usd"] for e in led["entries"] if e["cell"] == cell)


def run_cell(a, ctx, qs, cell, path, arm, model, smoke):
    import anthropic
    client = anthropic.Anthropic(max_retries=4, timeout=300.0)
    have = {json.loads(line)["key"] for line in open(path)} if os.path.exists(path) else set()
    todo = [(q, s) for s in range(SAMPLES) for q in qs if f"{model}|{arm}|{q['id']}|s{s}" not in have]
    random.Random(7).shuffle(todo)
    led = load_ledger()
    cap = led["cell_caps"].get(f"{model}|{arm}")
    if not smoke and cap is None:
        raise SystemExit(f"refuse: no cap for {model}|{arm} in {LEDGER} (run estimate)")
    per_q = (cap or 0) / (len(ctx["qs"]) * SAMPLES)
    stop = threading.Event()
    print(f"cell {model}|{arm}: {len(todo)} calls ({SAMPLES} samples per question), cap {cap}, stop at {None if cap is None else round(cap * OVERRUN, 4)}, phase spent {led['spent_usd']:.4f} of {PHASE_CAP}", flush=True)
    if a.dry_run:
        print("guard check only, nothing sent")
        return

    def work(job):
        q, s = job
        if stop.is_set():
            return None
        led = load_ledger()
        if led["spent_usd"] + max(per_q, 0.002) > PHASE_CAP or (not smoke and cell_spent(led, cell) + per_q > cap * OVERRUN):
            stop.set()
            return None
        try:
            rec = one(client, model, arm, q, ctx, a.run, sample=s)
        except RuntimeError as e:
            print("HARNESS ERROR", q["id"], s, e, flush=True)
            stop.set()
            return None
        with LOCK:
            with open(path, "a") as f:
                f.write(json.dumps(rec) + "\n")
        ledger_add(cell, rec)
        print(rec["key"], rec["status"], rec.get("pg18", ""), f"usd={rec['usd']:.5f}", flush=True)
        return rec

    with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
        list(ex.map(work, todo))
    print("stopped early by a cap or an error" if stop.is_set() else "cell complete", flush=True)
    sys.stdout.flush()
    finish(1 if stop.is_set() else 0)


def cmd_run(a):
    E.start(L.JARS)
    ctx = load(a.run)
    run_cell(a, ctx, ctx["qs"], f"{a.model}|{a.arm}", os.path.join(a.run, "runs7.jsonl"), a.arm, a.model, False)


def cmd_smoke(a):
    E.start(L.JARS)
    ctx = load(a.run)
    qs = [q for q in ctx["qs"] if q["id"] in SMOKE_IDS]
    # one command per arm, same process: the arms run one after the other
    path = os.path.join(a.run, "runs7-smoke.jsonl")
    import anthropic
    client = anthropic.Anthropic(max_retries=4, timeout=300.0)
    for arm in ARMS:
        for q in qs:
            led = load_ledger()
            if led["spent_usd"] > 0.10:
                raise SystemExit("smoke stops: 0.10 USD")
            rec = one(client, a.model, arm, q, ctx, a.run)
            open(path, "a").write(json.dumps(rec) + "\n")
            ledger_add(f"smoke|{a.model}|{arm}", rec)
            print(rec["key"], rec["status"], rec.get("pg18", ""), rec["usage"], f"usd={rec['usd']:.5f}", flush=True)
    sys.stdout.flush()
    finish(0)


def cmd_dry(a):
    E.start(L.JARS)
    ctx = load(a.run)
    refs = P7.ref_texts()
    out = os.path.join(a.run, "dry7.jsonl")
    open(out, "w").close()
    jobs = [(arm, q) for arm in ARMS for q in ctx["qs"]]

    def w(j):
        rec = one(None, "dry", j[0], j[1], ctx, a.run, refs)
        with LOCK:
            open(out, "a").write(json.dumps(rec) + "\n")
        return rec
    with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
        recs = list(ex.map(w, jobs))
    import collections
    c = collections.Counter((r["arm"], r["tier"], r["status"]) for r in recs)
    for k in sorted(c):
        print(k, c[k])
    bad = [r for r in recs if r["status"] != "ok" or (r["arm"] == "pg" and r.get("pg18") != "ok")]
    print("dry: scripted references not correct:", len(bad), [(r["arm"], r["q"], r["status"], r.get("pg18")) for r in bad][:10])
    sys.stdout.flush()
    finish(1 if bad else 0)


def cmd_estimate(a):
    sm = [json.loads(line) for line in open(os.path.join(a.run, "runs7-smoke.jsonl"))]
    ctx = load(a.run)
    nq = len(ctx["qs"])
    inp = {}
    for arm in ARMS:
        rs = [r for r in sm if r["arm"] == arm]
        inp[arm] = sum(r["usage"]["in"] for r in rs) / len(rs)
    outs = {"A": 450, "B": 1200}  # output tokens per call: A = the Haiku mean measured in the smoke (answer plus reasoning at effort low); B = 2.7 times that
    est = {"samples": SAMPLES, "calls_per_cell": nq * SAMPLES, "mean_input_tokens": {k: round(v) for k, v in inp.items()}, "output_tokens_per_call": outs, "cells": {}}
    caps = {}
    for m in MODELS:
        for arm in ARMS:
            cell = {sc: round(nq * SAMPLES * AL.usd(m, inp[arm], o, batch=False), 4) for sc, o in outs.items()}
            est["cells"][f"{m}|{arm}"] = cell
            caps[f"{m}|{arm}"] = cell["B"]
    est["sum_A"] = round(sum(v["A"] for v in est["cells"].values()), 3)
    est["sum_B"] = round(sum(v["B"] for v in est["cells"].values()), 3)
    jdump(est, os.path.join(a.run, "estimate7.json"))
    led = load_ledger()
    led["cell_caps"] = caps
    jdump(led, LEDGER)
    print(json.dumps(est, indent=1))


def rate(sub):
    """Share correct over all samples, with a 95% interval from a bootstrap over questions (the samples of one question are not independent)."""
    byq = {}
    for r in sub:
        byq.setdefault(r["q"], []).append(r["status"] == "ok")
    if not byq:
        return "-"
    m = [sum(v) / len(v) for v in byq.values()]
    rng = random.Random(7)
    boots = sorted(sum(rng.choice(m) for _ in m) / len(m) for _ in range(2000))
    return f"{100 * sum(m) / len(m):.0f}% [{100 * boots[49]:.0f}, {100 * boots[1949]:.0f}]"


def cmd_table(a):
    rs = [json.loads(line) for line in open(os.path.join(a.run, "runs7.jsonl"))]
    rc = json.load(open(os.path.join(a.run, "refcheck7.json")))
    common = {q for q, v in rc.items() if all(v[x]["status"] == "ok" for x in ("pg", "sql", "cypher"))}
    lines = []
    for set_name, keep in (("COMMON set", lambda r: r["q"] in common), ("FULL set", lambda r: True)):
        lines.append(f"### Correct in one shot, {set_name} (share of all samples; 95% bootstrap over questions)\n\n| model | arm | easy | medium | hard | all |\n|---|---|---|---|---|---|")
        for m in MODELS:
            for arm in ARMS:
                sub = [r for r in rs if r["model"] == m and r["arm"] == arm and keep(r)]
                cells = [rate([r for r in sub if r["tier"] == t]) for t in ("easy", "medium", "hard")]
                lines.append(f"| {m} | {arm} | " + " | ".join(cells) + f" | {rate(sub)} |")
        lines.append("")
    lines.append("### Outcome classes (all questions)\n\n| model | arm | ok | wrong | syntax | runtime | refused 0A000 | timeout | no query |\n|---|---|---|---|---|---|---|---|---|")
    for m in MODELS:
        for arm in ARMS:
            sub = [r for r in rs if r["model"] == m and r["arm"] == arm]
            cnt = lambda s: sum(r["status"] == s for r in sub)  # noqa: E731
            lines.append(f"| {m} | {arm} | {cnt('ok')} | {cnt('wrong')} | {cnt('syntax')} | {cnt('runtime')} | {cnt('refused')} | {cnt('timeout')} | {cnt('refused_model')} |")
    lines.append("\n### pg arm capability: the same query on PostgreSQL 18.7 and on the engine\n\n| model | tier | correct on both | correct on PG18 only (gap of our language) | wrong on both | correct on ours only |\n|---|---|---|---|---|---|")
    for m in MODELS:
        for t in ("easy", "medium", "hard"):
            sub = [r for r in rs if r["model"] == m and r["arm"] == "pg" and r["tier"] == t]
            both = sum(r["status"] == "ok" and r.get("pg18") == "ok" for r in sub)
            pgo = sum(r["status"] != "ok" and r.get("pg18") == "ok" for r in sub)
            neither = sum(r["status"] != "ok" and r.get("pg18") != "ok" for r in sub)
            ours = sum(r["status"] == "ok" and r.get("pg18") != "ok" for r in sub)
            lines.append(f"| {m} | {t} | {both} | {pgo} | {neither} | {ours} |")
    txt = "\n".join(lines) + "\n"
    open(os.path.join(a.run, "table7.md"), "w").write(txt)
    print(txt)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd")
    ap.add_argument("--run", default=L.RUN)
    ap.add_argument("--model")
    ap.add_argument("--arm")
    ap.add_argument("--workers", type=int, default=3)
    ap.add_argument("--cpus", default="0-3")
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    if a.cmd in ("run", "smoke", "dry"):
        import phase5
        phase5.apply_cpus(a.cpus)
    {"dry": cmd_dry, "smoke": cmd_smoke, "estimate": cmd_estimate, "run": cmd_run, "table": cmd_table}[a.cmd](a)


if __name__ == "__main__":
    main()
