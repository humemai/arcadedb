"""The PostgreSQL-dialect arm of the sql-evidence experiment: build requests, estimate cost, call the Batches API under a
spend ledger, score on the prototype engine, tabulate next to the original arms. Rules: PREREG.md of this directory.

  pgarm.py build   --run DIR --ddl schema.sql --phase 1|2          requests.jsonl + manifest.json (no API)
  pgarm.py estimate --run DIR                                       token and USD estimate, written to DIR/estimate.json
  pgarm.py fake    --run DIR [--gold-status gold_check.json]        canned generations at no cost (dry run only)
  pgarm.py submit  --run DIR --model M [--dry-run]                  ONE batch for model M; needs ANTHROPIC_API_KEY and the go
  pgarm.py collect --run DIR --model M                              results of that batch into generations.jsonl + ledger
  pgarm.py score   --run DIR --jars JARDIR                          executes every generation: pg arm on the prototype jars,
                                                                    sql_control on DuckDB 1.5.6; writes scored.jsonl
  pgarm.py table   --run DIR [--gold-status gold_check.json]        table.md / table.json with Wilson intervals and classes
  pgarm.py goldcheck --out DIR --jars JARDIR                        runs pg_golds.yaml on the engine, compares with reference rows

The API key is read by anthropic.Anthropic() from ANTHROPIC_API_KEY only; nothing here prints, logs or writes it.
"""
import argparse
import collections
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "vendor"))
import resultcmp  # noqa: E402  (vendored, byte-identical to commit ce4ed5e9327f)

VENDOR = os.path.join(HERE, "vendor")
MODELS = ["claude-haiku-5-5", "claude-sonnet-5-5"]  # Haiku first: its batch is the cheap one
SAMPLES = 3
PARAMS = {"max_tokens": 16000, "output_config": {"effort": "medium"}}  # identical to the original, README "Models and sampling"
ARMS = ("pg", "sql_control")
# USD per million tokens (input, output), standard prices; the Batches API halves both. Source: the claude-api skill model table
# of 2026-11-03 (platform pricing page) and the original generate.py PRICE. Haiku 5.5 prices hold for prompts up to 100K tokens.
PRICE = {"claude-sonnet-5-5": (2.0, 10.0), "claude-haiku-5-5": (0.10, 0.50)}
BATCH_FACTOR = 0.5
CAP_USD = float(os.environ.get("PGARM_CAP_USD", "25"))
STOP_FRACTION = 0.8
LEDGER = os.environ.get("PGARM_LEDGER", os.path.join(HERE, "ledger.json"))  # running total over every phase of this study
ORIG_SCORED = os.path.expanduser("~/build-scratch/sql-evidence/score-1/scored.jsonl")
CAT_ORDER = ["single", "join", "multi_join", "graph"]
CLASSES = ["correct", "wrong_answer", "syntax_error", "outside_subset", "runtime_error", "timeout", "not_a_query",
           "failed_generation", "engine_killed"]


def sha(path):
    return resultcmp.sha256_file(path)


def jdump(obj, path):
    with open(path, "w") as f:
        json.dump(obj, f, indent=1)


def load_questions():
    return yaml.safe_load(open(os.path.join(VENDOR, "questions.yaml")))["questions"]


GOLDS = {"1": "pg_golds.yaml", "2": "pg_golds_p2.yaml"}  # phase 2 runs on the engine of fork #38 (user `id` is `id`, the record id is `rid`)


def golds_file(phase):
    return GOLDS[str(phase or "1")]


def frozen_files(phase="1"):
    return {"vendor/questions.yaml": os.path.join(VENDOR, "questions.yaml"),
            "vendor/prompts/sql.txt": os.path.join(VENDOR, "prompts", "sql.txt"),
            "prompts/pg.txt": os.path.join(HERE, "prompts", "pg.txt"),
            golds_file(phase): os.path.join(HERE, golds_file(phase)),
            "vendor/gold_rows.json": os.path.join(VENDOR, "gold_rows.json")}


# ---------------------------------------------------------------- build
def ldbc_column(ddl, phase="1"):
    """The column of the Person table that holds the LDBC id (the declared property `id`): shown as id_ on the engine of phase 1, as id from phase 2 (fork #38, the record id is rid)."""
    m = re.search(r'CREATE TABLE "Person" \((.*?)\n\);', ddl, re.S)
    col = "id_" if str(phase or "1") == "1" else "id"
    if not m or not re.search(r"^  " + col + r" bigint", m.group(1), re.M):
        sys.exit(f"the DDL has no `{col} bigint` column on Person: the data note of prompts/pg.txt needs revisiting (a new run)")
    return col


def build_requests(ddl, phase="1"):
    qs = load_questions()
    tpl = {"pg": open(os.path.join(HERE, "prompts", "pg.txt")).read(),
           "sql_control": open(os.path.join(VENDOR, "prompts", "sql.txt")).read()}
    ldbc = ldbc_column(ddl, phase)
    reqs = []
    for model in MODELS:
        for arm in ARMS:
            for q in qs:
                text = tpl[arm]
                if arm == "pg":
                    text = text.replace("{schema}", ddl).replace("{ldbc_id}", ldbc)
                prompt = text.replace("{question}", q["text"])
                for s in range(1, SAMPLES + 1):
                    reqs.append({"custom_id": f"r{len(reqs):04d}", "model": model, "arm": arm, "question_id": q["id"],
                                 "sample": s, "prompt": prompt})
    return reqs


def cmd_build(a):
    os.makedirs(a.run, exist_ok=True)
    mpath = os.path.join(a.run, "manifest.json")
    if os.path.exists(mpath):
        sys.exit(f"{mpath} exists: a run directory holds one build (a changed run is a new run)")
    ddl = open(a.ddl).read()
    reqs = build_requests(ddl, a.phase)
    with open(os.path.join(a.run, "requests.jsonl"), "w") as f:
        for r in reqs:
            f.write(json.dumps(r) + "\n")
    open(os.path.join(a.run, "schema.sql"), "w").write(ddl)
    jdump({"created_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "phase": a.phase, "models": MODELS,
           "arms": list(ARMS), "samples": SAMPLES, "params": PARAMS, "n_requests": len(reqs),
           "ddl_sha256": hashlib.sha256(ddl.encode()).hexdigest(),
           "frozen_sha256": {k: sha(v) for k, v in frozen_files(a.phase).items()},
           "map": {r["custom_id"]: [r["model"], r["arm"], r["question_id"], r["sample"]] for r in reqs},
           "batches": {}}, mpath)
    print(f"built {len(reqs)} requests in {a.run}")


def check_frozen(run):
    man = json.load(open(os.path.join(run, "manifest.json")))
    now = {k: sha(v) for k, v in frozen_files(man.get("phase")).items()}
    bad = [k for k, v in man["frozen_sha256"].items() if now.get(k) != v]
    if bad:
        sys.exit(f"frozen files changed since the build: {bad}. A change is a new run in a new directory.")
    return man


# ---------------------------------------------------------------- estimate and ledger
def orig_usage():
    """Observed output tokens per request of the original run, per model: the basis of the estimate (a measurement of
    the original arms, not of this one)."""
    path = os.path.expanduser("~/build-scratch/sql-evidence/gen-1/generations.jsonl")
    out = collections.defaultdict(list)
    for line in open(path):
        g = json.loads(line)
        if g["usage"]:
            out[g["model"]].append(g["usage"]["output_tokens"])
    return out


def cmd_estimate(a):
    reqs = [json.loads(line) for line in open(os.path.join(a.run, "requests.jsonl"))]
    obs = orig_usage()
    # chars per input token: 2.07 measured on the original sql arm (prompts of DDL-like text), 2.0 used here (conservative)
    cpt = 2.0
    est = {"cap_usd": CAP_USD, "stop_at_usd": CAP_USD * STOP_FRACTION, "chars_per_token": cpt, "per_model": {}}
    total_mean = total_pess = 0.0
    for model in MODELS:
        rs = [r for r in reqs if r["model"] == model]
        tin = sum(len(r["prompt"]) / cpt for r in rs)
        o = obs[model]
        mean_out = sum(o) / len(o)
        pess_out = 3000  # README of the original: 1,500 to 3,000 output tokens per request; the observed maximum is 1,988
        pin, pout = PRICE[model]
        cost = lambda out_per_req: (tin * pin + out_per_req * len(rs) * pout) / 1e6 * BATCH_FACTOR  # noqa: E731
        est["per_model"][model] = {"requests": len(rs), "input_tokens_est": round(tin), "mean_output_tokens_observed": round(mean_out),
                                   "max_output_tokens_observed": max(o), "usd_at_observed_mean": round(cost(mean_out), 3),
                                   "usd_pessimistic_3000_out": round(cost(pess_out), 3)}
        total_mean += cost(mean_out)
        total_pess += cost(pess_out)
    est["phase_usd_at_observed_mean"] = round(total_mean, 3)
    est["phase_usd_pessimistic"] = round(total_pess, 3)
    jdump(est, os.path.join(a.run, "estimate.json"))
    print(json.dumps(est, indent=1))


def ledger():
    return json.load(open(LEDGER)) if os.path.exists(LEDGER) else {"cap_usd": CAP_USD, "spent_usd": 0.0, "entries": []}


def guard(run, model):
    """Refuse a batch whose pessimistic estimate would cross the cap, or when 80 percent of the cap is already spent."""
    est = json.load(open(os.path.join(run, "estimate.json")))
    led = ledger()
    need = est["per_model"][model]["usd_pessimistic_3000_out"]
    if led["spent_usd"] >= CAP_USD * STOP_FRACTION:
        sys.exit(f"stop: {led['spent_usd']:.2f} USD spent, the stop line is {CAP_USD * STOP_FRACTION:.2f} (80 percent of {CAP_USD})")
    if led["spent_usd"] + need > CAP_USD:
        sys.exit(f"refuse: spent {led['spent_usd']:.2f} + pessimistic {need:.2f} > cap {CAP_USD}")
    return est, led


# ---------------------------------------------------------------- API
def cmd_submit(a):
    man = check_frozen(a.run)
    if not os.path.exists(os.path.join(a.run, "estimate.json")):
        sys.exit("run `estimate` first")
    guard(a.run, a.model)
    if a.model in man["batches"]:
        sys.exit(f"a batch for {a.model} exists in this run: {man['batches'][a.model]}")
    reqs = [json.loads(line) for line in open(os.path.join(a.run, "requests.jsonl")) if f'"{a.model}"' in line]
    if a.dry_run:
        print(f"dry run: {len(reqs)} requests for {a.model} would be sent; nothing sent")
        return
    import anthropic
    from anthropic.types.message_create_params import MessageCreateParamsNonStreaming
    from anthropic.types.messages.batch_create_params import Request
    client = anthropic.Anthropic()  # ANTHROPIC_API_KEY from the environment only
    batch = client.messages.batches.create(requests=[
        Request(custom_id=r["custom_id"], params=MessageCreateParamsNonStreaming(
            model=r["model"], messages=[{"role": "user", "content": r["prompt"]}], **PARAMS)) for r in reqs])
    man["batches"][a.model] = batch.id
    man["anthropic_sdk"] = anthropic.__version__
    jdump(man, os.path.join(a.run, "manifest.json"))
    print(f"batch {batch.id} submitted for {a.model}: {len(reqs)} requests, status {batch.processing_status}")


def cmd_collect(a):
    import anthropic
    man = json.load(open(os.path.join(a.run, "manifest.json")))
    bid = man["batches"].get(a.model)
    if not bid:
        sys.exit(f"no batch for {a.model}")
    client = anthropic.Anthropic()
    batch = client.messages.batches.retrieve(bid)
    if batch.processing_status != "ended":
        c = batch.request_counts
        print(f"not ended: processing {c.processing}, succeeded {c.succeeded}, errored {c.errored}")
        return
    if any(e["batch"] == bid for e in ledger()["entries"]):
        sys.exit(f"batch {bid} is already in the ledger: collect runs once per batch")
    cmap, tin, tout, n = man["map"], 0, 0, 0
    out = os.path.join(a.run, "generations.jsonl")
    with open(out, "a") as f:
        for res in client.messages.batches.results(bid):
            model, arm, qid, sample = cmap[res.custom_id]
            rec = {"model": model, "arm": arm, "question_id": qid, "sample": sample, "query": "", "stop_reason": None,
                   "usage": None, "result_type": res.result.type, "error": None}
            if res.result.type == "succeeded":
                msg = res.result.message
                rec["query"] = "".join(b.text for b in msg.content if b.type == "text")
                rec["stop_reason"] = msg.stop_reason
                rec["usage"] = msg.usage.model_dump()
                tin += msg.usage.input_tokens
                tout += msg.usage.output_tokens
            elif res.result.type == "errored":
                rec["error"] = res.result.error.type
            f.write(json.dumps(rec) + "\n")
            n += 1
    pin, pout = PRICE[a.model]
    usd = (tin * pin + tout * pout) / 1e6 * BATCH_FACTOR
    led = ledger()
    led["spent_usd"] = round(led["spent_usd"] + usd, 4)
    led["entries"].append({"run": os.path.basename(a.run), "model": a.model, "batch": bid, "results": n, "input_tokens": tin,
                           "output_tokens": tout, "usd_batch_price": round(usd, 4)})
    jdump(led, LEDGER)
    print(f"{a.model}: {n} results, input {tin}, output {tout}, {usd:.3f} USD at batch prices; running total {led['spent_usd']:.3f} of {CAP_USD}")
    if led["spent_usd"] >= CAP_USD * STOP_FRACTION:
        print(f"STOP: the running total passed {STOP_FRACTION:.0%} of the cap; no further batch")


# ---------------------------------------------------------------- fake model (dry run only)
def cmd_fake(a):
    """Canned answers, deterministic from (model, question, sample): correct, wrong, refused and broken ones, no API."""
    man = check_frozen(a.run)
    golds = yaml.safe_load(open(os.path.join(HERE, golds_file(man.get("phase"))))) ["golds"]
    qs = {q["id"]: q for q in load_questions()}
    status = json.load(open(a.gold_status)) if a.gold_status else {}
    out = os.path.join(a.run, "generations.jsonl")
    open(out, "w").close()
    rows = []
    for cid, (model, arm, qid, sample) in man["map"].items():
        h = int(hashlib.sha256(f"{model}|{qid}|{sample}|{arm}".encode()).hexdigest(), 16)
        kind = ["gold", "gold_fenced", "wrong", "syntax", "outside", "name", "prose", "multi", "maxtok", "refusal"][h % 10]
        gold = " ".join((golds[qid] if arm == "pg" else qs[qid]["gold"]["sql"]).split())
        expect, query, stop, rtype = None, gold, "end_turn", "succeeded"
        if kind == "gold_fenced":
            query = "```sql\n" + gold + "\n```"
        elif kind == "wrong":
            query = "SELECT 424242 AS n"  # runs everywhere, equals no reference answer (asserted in the dry run)
            expect = "wrong_answer"
        elif kind == "syntax":
            query = gold.replace("FROM", "FORM", 1)
            expect = "syntax_error"
        elif kind == "outside":
            query = "SELECT row_number() OVER (ORDER BY 1) AS rn FROM \"Person\"" if arm == "pg" else "SELECT 1 +"
            expect = "outside_subset" if arm == "pg" else "syntax_error"
        elif kind == "name":
            query = 'SELECT first_name FROM "Person"' if arm == "pg" else "SELECT nope FROM Person"
            expect = "runtime_error"
        elif kind == "prose":
            query = "Option 1: " + gold + "; Option 2: SELECT 1"
            expect = "not_a_query"
        elif kind == "multi":
            query = gold + "; SELECT 1"
            expect = "not_a_query"
        elif kind == "maxtok":
            query, stop, expect = "", "max_tokens", "failed_generation"
        elif kind == "refusal":
            query, stop, expect = "", "refusal", "failed_generation"
        refused = arm == "pg" and gold.startswith("WITH") and status.get(qid) not in (None, "ok") and kind == "syntax"
        if refused:  # the engine refuses the first word (WITH) before it reads the typo further on
            expect = {"outside_subset": "outside_subset", "syntax": "syntax_error", "runtime": "runtime_error",
                      "wrong": "wrong_answer"}[status[qid]]
        if expect is None and arm == "pg":
            st = status.get(qid)
            expect = "correct" if st == "ok" else {"outside_subset": "outside_subset", "syntax": "syntax_error",
                                                   "runtime": "runtime_error", "wrong": "wrong_answer"}.get(st, "?")
        elif expect is None:
            expect = "correct"
        usage = {"input_tokens": int(len(rows) % 7 + 1500), "output_tokens": int(h % 400 + 50)}
        rows.append({"model": model, "arm": arm, "question_id": qid, "sample": sample, "query": query, "stop_reason": stop,
                     "usage": usage, "result_type": rtype, "error": None, "fake_expect": expect})
    with open(out, "w") as f:
        for r in rows:
            f.write(json.dumps(r) + "\n")
    print(f"wrote {len(rows)} fake generations to {out}")


# ---------------------------------------------------------------- scoring
def run_pg(jobs, jars, work, tag, timeout=60, max_restarts=5):
    """Run jobs on the prototype engine; a JVM that dies mid-run records the job in flight as engine_killed and goes on."""
    results, remaining, header, restarts = {}, list(jobs), None, 0
    while remaining:
        att = f"{tag}-a{restarts}"
        jf, of, pf = (os.path.join(work, f"{att}.{x}") for x in ("jobs.json", "out.json", "part.jsonl"))
        jdump({"jobs": remaining}, jf)
        db = os.path.join(work, "db-" + att)
        if os.path.exists(db):
            subprocess.run(["rm", "-rf", db], check=True)
        env = dict(os.environ)
        r = subprocess.run(["uv", "run", "--no-project", "--python", "3.13", "--with", "jpype1==1.6.0", "--with", "pyyaml", "python",
                            os.path.join(HERE, "pgengine.py"), "--jars", jars, "--data", "~/bench-data/ldbc/sf1", "--db-dir", db,
                            "--ddl-out", os.path.join(work, att + ".schema.sql"), "--jobs", jf, "--out", of, "--partial", pf,
                            "--timeout", str(timeout)] + (["--no-ddl"] if os.environ.get("PGARM_NO_DDL") else []), stdout=open(os.path.join(work, att + ".log"), "w"),
                           stderr=subprocess.STDOUT, env=env, cwd=work)  # the engine writes ./log/ into its working directory
        got = {}
        if os.path.exists(pf):
            for line in open(pf):
                line = line.strip()
                if line.startswith("{"):
                    o = json.loads(line)
                    if "header" in o:
                        header = header or o["header"]
                    else:
                        got[o["key"]] = o
        results.update(got)
        remaining = [j for j in remaining if j["key"] not in got]
        if not remaining:
            break
        if header is None:
            sys.exit(f"the engine died before it loaded ({att}); see {att}.log")
        restarts += 1
        if restarts > max_restarts:
            sys.exit("too many engine restarts; the run stops instead of scoring queries that never ran")
        dead = remaining.pop(0)
        results[dead["key"]] = {"key": dead["key"], "status": "engine_killed", "parse_ok": True, "exec_ok": False, "sqlstate": None,
                                "exc_class": None, "error": f"engine exited with {r.returncode} while this query ran", "rows": [],
                                "n_rows": 0, "truncated": False, "ms": 0}
    return results, header, restarts


def run_duck(jobs, work, tag):
    jf, of = os.path.join(work, tag + ".jobs.json"), os.path.join(work, tag + ".out.json")
    jdump({"jobs": [{"key": j["key"], "arm": "sql", "query": j["query"]} for j in jobs]}, jf)
    extdir = os.path.join(work, "noext")
    os.makedirs(extdir, exist_ok=True)
    env = dict(os.environ, SQLEV_DUCKDB_EXT_DIR=extdir)
    r = subprocess.run(["uv", "run", "--no-project", "--python", "3.13", "--with", "duckdb==1.5.6", "--with", "pyyaml", "python",
                        os.path.join(VENDOR, "engine_runner.py"), "--engine", "duckdb", "--data", os.path.expanduser("~/bench-data/ldbc/sf1"),
                        "--jobs", jf, "--out", of, "--timeout", "60"], stdout=open(os.path.join(work, tag + ".log"), "w"),
                       stderr=subprocess.STDOUT, env=env)
    if r.returncode != 0 or not os.path.exists(of):
        sys.exit(f"the DuckDB control run failed; see {tag}.log")
    out = json.load(open(of))
    return {x["key"]: x for x in out["results"]}, {"engine_version": out["engine_version"]}


def failed_generation(g, query):
    return g["result_type"] != "succeeded" or g["stop_reason"] in ("refusal", "max_tokens") or not query


def classify(rec):
    if rec["failed_generation"]:
        return "failed_generation"
    st = rec.get("status")
    if st == "ok":
        return "correct" if rec["correct"] else "wrong_answer"
    return {"screened": "not_a_query", "syntax": "syntax_error", "outside_subset": "outside_subset", "timeout": "timeout",
            "engine_killed": "engine_killed"}.get(st, "runtime_error")


def cmd_score(a):
    man = check_frozen(a.run)
    gold = json.load(open(os.path.join(VENDOR, "gold_rows.json")))
    gq, tol = gold["questions"], gold["tolerance"]
    scorable = {q for q, g in gq.items() if all(g["arm_verified"].values())}
    gens = [json.loads(line) for line in open(os.path.join(a.run, "generations.jsonl"))]
    work = os.path.join(a.run, "work")
    os.makedirs(work, exist_ok=True)
    recs, pg_jobs, duck_jobs = [], [], []
    for g in gens:
        key = f"{g['model']}::{g['arm']}::{g['question_id']}::{g['sample']}"
        q = resultcmp.extract_query(g["query"])
        r = {"key": key, "model": g["model"], "arm": g["arm"], "question_id": g["question_id"], "sample": g["sample"],
             "category": gq[g["question_id"]]["category"], "scored": g["question_id"] in scorable, "stop_reason": g["stop_reason"],
             "query": q, "failed_generation": failed_generation(g, q), "usage": g["usage"], "fake_expect": g.get("fake_expect"),
             "status": None, "parse_ok": False, "exec_ok": False, "correct": False, "sqlstate": None, "exc_class": None,
             "error": None}
        if r["scored"] and not r["failed_generation"]:
            (pg_jobs if g["arm"] == "pg" else duck_jobs).append({"key": key, "query": q})
        recs.append(r)
    by = {r["key"]: r for r in recs}
    engines = {}
    if pg_jobs:
        res, header, restarts = run_pg(pg_jobs, a.jars, work, "pg")
        if not os.environ.get("PGARM_NO_DDL"):
            if header["ddl_sha256"] != man["ddl_sha256"]:
                sys.exit("the schema the scoring database exposes differs from the one the prompts showed (ddl sha256): not scoring")
            gdet = os.path.join(a.run, "goldcheck", "gold_check_detail.json")
            if os.path.exists(gdet) and json.load(open(gdet))["engine"]["engine_jar_sha256"] != header["engine"]["engine_jar_sha256"]:
                sys.exit("scoring on a different engine jar than the one the PG golds ran on: not scoring")
        engines["pg"] = {"engine": header["engine"], "ddl_sha256": header["ddl_sha256"], "load_s": header["load_s"], "restarts": restarts}
        for k, x in res.items():
            r = by[k]
            r.update({"status": x["status"], "parse_ok": x["parse_ok"], "exec_ok": x["exec_ok"], "sqlstate": x["sqlstate"],
                      "exc_class": x["exc_class"], "error": x["error"], "n_rows": x["n_rows"]})
            g = gq[r["question_id"]]
            r["correct"] = bool(x["exec_ok"] and resultcmp.rows_equal(g["rows"], x["rows"], g["ordered"], tol["float_abs"],
                                                                      tol["float_rel"], x["truncated"]))
    if duck_jobs:
        res, info = run_duck(duck_jobs, work, "duck")
        engines["sql_control"] = info
        for k, x in res.items():
            r = by[k]
            g = gq[r["question_id"]]
            screened = bool(x["error"]) and re.match(r"(not a single statement|empty query|not a read-only)", x["error"])
            r.update({"status": "ok" if x["exec_ok"] else "screened" if screened else ("syntax" if not x["parse_ok"] else "runtime"),
                      "parse_ok": x["parse_ok"],
                      "exec_ok": x["exec_ok"], "error": x["error"]})
            r["correct"] = bool(x["exec_ok"] and resultcmp.rows_equal(g["rows"], x["rows"], g["ordered"], tol["float_abs"],
                                                                      tol["float_rel"], x["truncated"]))
    for r in recs:
        r["class"] = classify(r) if r["scored"] or r["failed_generation"] else "unscored"
    with open(os.path.join(a.run, "scored.jsonl"), "w") as f:
        for r in recs:
            f.write(json.dumps(r) + "\n")
    jdump({"engines": engines}, os.path.join(a.run, "engines.json"))
    mism = [r for r in recs if r["fake_expect"] and r["scored"] and r["class"] != r["fake_expect"]]
    if any(r["fake_expect"] for r in recs):
        print(f"dry run check: {len(mism)} of {sum(1 for r in recs if r['fake_expect'] and r['scored'])} fake generations "
              f"were classified differently from what the fake model meant")
        for r in mism[:10]:
            print("  ", r["key"], "meant", r["fake_expect"], "got", r["class"], "|", (r["error"] or "")[:100])


# ---------------------------------------------------------------- table
def cell(rs):
    n = len(rs)
    k = sum(r["correct"] for r in rs)
    lo, hi = resultcmp.wilson(k, n)
    qs = collections.defaultdict(list)
    for r in rs:
        qs[r["question_id"]].append(r["correct"])
    kq = sum(any(v) for v in qs.values())
    plo, phi = resultcmp.wilson(kq, len(qs))
    return {"n": n, "correct": k, "lo": lo, "hi": hi, "questions": len(qs), "pass3": kq, "pass3_lo": plo, "pass3_hi": phi,
            "parse_ok": sum(r["parse_ok"] for r in rs), "exec_ok": sum(r["exec_ok"] for r in rs)}


def fmt(c):
    if not c["n"]:
        return "-"
    return f"{c['correct']}/{c['n']} = {100 * c['correct'] / c['n']:.1f}% [{100 * c['lo']:.1f}, {100 * c['hi']:.1f}]"


def cmd_table(a):
    recs = [json.loads(line) for line in open(os.path.join(a.run, "scored.jsonl"))]
    orig = [json.loads(line) for line in open(ORIG_SCORED)]
    pool = {"pg": [r for r in recs if r["arm"] == "pg" and r["scored"]],
            "sql_control": [r for r in recs if r["arm"] == "sql_control" and r["scored"]],
            "sql_original": [dict(r) for r in orig if r["arm"] == "sql" and r["scored"]],
            "cypher_original": [dict(r) for r in orig if r["arm"] == "cypher" and r["scored"]]}
    gst = json.load(open(a.gold_status)) if a.gold_status else {}
    ok_q = {q for q, s in gst.items() if s == "ok"}
    models = sorted({r["model"] for r in recs})
    L, T = [], {}
    L += ["## Correct answers (95% Wilson interval)", "", "| arm | " + " | ".join(models) + " |", "|---|" + "---|" * len(models)]
    for arm, rs in pool.items():
        row = []
        for m in models:
            c = cell([r for r in rs if r["model"] == m])
            T[f"{arm}|{m}|all"] = c
            row.append(fmt(c))
        L.append(f"| {arm} | " + " | ".join(row) + " |")
    L += ["", "## By question group", "", "| arm | model | " + " | ".join(CAT_ORDER) + " |", "|---|---|" + "---|" * len(CAT_ORDER)]
    for arm, rs in pool.items():
        for m in models:
            row = []
            for cat in CAT_ORDER:
                c = cell([r for r in rs if r["model"] == m and r["category"] == cat])
                T[f"{arm}|{m}|{cat}"] = c
                row.append(fmt(c))
            L.append(f"| {arm} | {m} | " + " | ".join(row) + " |")
    L += ["", "## pass@3 (a question counts when any of its 3 samples is correct)", "", "| arm | " + " | ".join(models) + " |",
          "|---|" + "---|" * len(models)]
    for arm, rs in pool.items():
        row = []
        for m in models:
            c = cell([r for r in rs if r["model"] == m])
            row.append(f"{c['pass3']}/{c['questions']}" if c["n"] else "-")
        L.append(f"| {arm} | " + " | ".join(row) + " |")
    L += ["", "## Where the pg arm loses its answers: classes per model and group (generations)", "",
          "| model | group | n | " + " | ".join(CLASSES) + " |", "|---|---|---|" + "---|" * len(CLASSES)]
    for m in models:
        for cat in CAT_ORDER + ["all"]:
            rs = [r for r in pool["pg"] if r["model"] == m and (cat == "all" or r["category"] == cat)]
            cnt = collections.Counter(r["class"] for r in rs)
            L.append(f"| {m} | {cat} | {len(rs)} | " + " | ".join(str(cnt.get(c, 0)) for c in CLASSES) + " |")
    kinds = collections.Counter((r["model"], r["sqlstate"] or r["exc_class"] or "none") for r in pool["pg"] if r["class"] == "runtime_error")
    L += ["", "runtime errors of the pg arm by SQLSTATE (or exception class when none): " + json.dumps({f"{m}:{k}": v for (m, k), v in sorted(kinds.items())}), ""]
    if ok_q:
        L += ["## Sensitivity: only the questions whose PG gold runs on this engine", "", f"questions: {sorted(ok_q)}", "",
              "| arm | " + " | ".join(models) + " |", "|---|" + "---|" * len(models)]
        for arm in ("pg", "sql_control", "sql_original", "cypher_original"):
            row = [fmt(cell([r for r in pool[arm] if r["model"] == m and r["question_id"] in ok_q])) for m in models]
            L.append(f"| {arm} | " + " | ".join(row) + " |")
    L += ["", "## Reading rule (pre-registered)", "", "Two arms differ when their Wilson intervals are disjoint; overlapping intervals are reported as not distinguishable."]
    open(os.path.join(a.run, "table.md"), "w").write("\n".join(L) + "\n")
    jdump(T, os.path.join(a.run, "table.json"))
    print("\n".join(L))


# ---------------------------------------------------------------- gold check
def cmd_goldcheck(a):
    gold = json.load(open(os.path.join(VENDOR, "gold_rows.json")))
    gq, tol = gold["questions"], gold["tolerance"]
    golds = yaml.safe_load(open(os.path.join(HERE, golds_file(a.phase))))["golds"]
    os.makedirs(a.out, exist_ok=True)
    res, header, restarts = run_pg([{"key": k, "query": " ".join(v.split())} for k, v in golds.items()], a.jars, a.out, "gold")
    verdict, detail = {}, {}
    for k, x in res.items():
        g = gq[k]
        if x["status"] == "ok":
            same = resultcmp.rows_equal(g["rows"], x["rows"], g["ordered"], tol["float_abs"], tol["float_rel"], x["truncated"])
            verdict[k] = "ok" if same else "wrong"
        else:
            verdict[k] = x["status"]
        detail[k] = {"status": x["status"], "sqlstate": x["sqlstate"], "error": (x["error"] or "")[:200]}
    jdump(verdict, os.path.join(a.out, "gold_check.json"))
    jdump({"engine": header["engine"], "header": header, "ddl_sha256": header["ddl_sha256"], "restarts": restarts, "verdict": verdict, "detail": detail},
          os.path.join(a.out, "gold_check_detail.json"))
    cnt = collections.Counter(verdict.values())
    print("gold check:", dict(cnt))
    for k, v in verdict.items():
        if v != "ok":
            print(" ", k, v, detail[k]["sqlstate"], detail[k]["error"][:110])


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("build", "estimate", "fake", "submit", "collect", "score", "table", "goldcheck"):
        p = sub.add_parser(name)
        p.add_argument("--run")
        p.add_argument("--out")
        p.add_argument("--ddl")
        p.add_argument("--phase")
        p.add_argument("--model")
        p.add_argument("--jars")
        p.add_argument("--gold-status")
        p.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    {"build": cmd_build, "estimate": cmd_estimate, "fake": cmd_fake, "submit": cmd_submit, "collect": cmd_collect,
     "score": cmd_score, "table": cmd_table, "goldcheck": cmd_goldcheck}[a.cmd](a)


if __name__ == "__main__":
    main()
