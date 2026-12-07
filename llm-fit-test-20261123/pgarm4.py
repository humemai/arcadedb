"""Phase 4 of the PostgreSQL LLM arm: a repair loop (up to 3 attempts), four languages (the PostgreSQL language with three documentation
variants, ArcadeDB native SQL, openCypher, DuckDB as control), read questions of phases 1 and 2 and write tasks of phase 3, three models.
Rules: PREREG-phase4.md of this directory. No model call except `submit`, `wait`, `collect` and `chain` (the key comes from the
environment of that one command); `fake`, `dryrun`, `estimate`, `plan`, `score`, `table`, `goldcheck4` make none.

  prepare    --run R --jars J --from-run R3 | --pgport N    base database, DDL, dump, references (copied from a phase 3 run of the SAME jar, or computed)
  goldcheck4 --run R --jars J [--pgport N]                  every gold (and the three worked examples) on PostgreSQL 18 and on the prototype jar
  build      --run R --samples haiku=10,sonnet=10,opus=5     manifest (frozen hashes), episodes, caps, planning figures
  estimate   --run R                                         cost per sub-run, model and round, from token counts of earlier phases
  caps       --run R                                         the caps of the ledger from that estimate (part of the frozen manifest)
  plan       --run R --subrun S --model M --round N          the requests of one batch
  submit | wait --run R --subrun S --model M --round N       ONE batch (guarded by the ledger caps); wait = collect when it ended
  chain      --run R --subrun S --model M --jars J           plan, submit, wait, score for rounds 1 to 3 (the one command the key is given to)
  score      --run R --subrun S --round N --jars J           run every new attempt; classes, feedback for the next round
  fake       --run R --subrun S --model M --round N          canned attempts (dry run only), ledger of the dry run
  dryrun     --run R --jars J --samples ...                  every round of every sub-run and model with the fake model, nothing sent
  table      --run R                                         the report tables
  opus_gate  --run R                                         the registered condition for running Opus
"""
import argparse
import collections
import datetime
import hashlib
import json
import os
import random
import shutil
import sys
import time


HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import armlib as L  # noqa: E402
import p4data as D  # noqa: E402
import pgarm3 as A3  # noqa: E402
import resultcmp  # noqa: E402
import seed3  # noqa: E402

MODELS = ["claude-haiku-5-5", "claude-sonnet-5-5", "claude-opus-5-5"]  # run order: the cheap ones first; Opus is gated
SHORT = {"claude-haiku-5-5": "haiku", "claude-sonnet-5-5": "sonnet", "claude-opus-5-5": "opus"}
SUBRUNS = {"reads": "read", "writes": "write"}
MAX_ATTEMPTS = 3
STUDY_CAP, PHASE_CAP, RESERVE_3B = 175.0, 70.0, 3.0
OVERSHOOT = 1.25  # the registered rule: a sub-run that costs more than 25 percent above its estimate ends the use of Opus
OPUS_MARGIN = 1.25  # addendum 2: 25 percent (was 15)
HARD_STOP = 3.0  # addendum 2: one batch above this multiple of its PLANNING estimate stops the run
OPUS_TOKENIZER = 1.35  # pessimistic factor on the input tokens of Opus 5.5 (its tokenizer is not measured here)
LEDGER_REAL = os.path.join(HERE, "ledger.json")
CLASSES = ["correct", "wrong", "refused", "syntax_error", "runtime_error", "timeout", "not_a_query", "failed_generation", "engine_killed"]
FAIL_OPEN = {"not_a_query", "refused", "syntax_error", "runtime_error", "timeout", "engine_killed"}  # the agent sees an error and may try again
SEED = 20261124
PLAN_OPEN = {  # planning shares of episodes still open after attempt 1 (a guess from phases 1 to 3, never a result), and of those after 2
    ("read", "pg0"): 0.20, ("read", "pg1"): 0.15, ("read", "pg2"): 0.15, ("read", "sqln"): 0.10, ("read", "cyph"): 0.10, ("read", "duck"): 0.03,
    ("write", "pg0"): 0.70, ("write", "pg1"): 0.55, ("write", "pg2"): 0.50, ("write", "sqln"): 0.45, ("write", "cyph"): 0.45,
    ("write", "duck"): 0.10}
PLAN_OPEN_2 = 0.6  # round 3 requests = this share of round 2 requests


def P(run, *a):
    return os.path.join(run, *a)


def jload(path):
    return json.load(open(path))


def jsonl(path):
    return [json.loads(x) for x in open(path)] if os.path.exists(path) else []


def append(path, rows):
    with open(path, "a") as f:
        for r in rows:
            f.write(json.dumps(r) + "\n")


def ledger_path(run):
    return P(run, "ledger-dry.json") if os.path.exists(P(run, "DRYRUN")) else LEDGER_REAL


def parse_samples(s):
    d = dict(x.split("=") for x in s.split(","))
    return {m: int(d[SHORT[m]]) for m in MODELS}


# ---------------------------------------------------------------- prepare, gold check
def cmd_prepare(a):
    os.makedirs(a.run, exist_ok=True)
    if a.from_run:  # the same jar as the phase 3 run: its base database, DDL, dump and references are reused byte for byte
        src = a.from_run
        for f in ("ddl.sql", "dump.json", "base_header.json"):
            shutil.copy(P(src, f), P(a.run, f))
        shutil.rmtree(P(a.run, "basedb"), ignore_errors=True)
        shutil.copytree(P(src, "basedb"), P(a.run, "basedb"))
        shutil.rmtree(P(a.run, "goldcheck"), ignore_errors=True)
        shutil.copytree(P(src, "goldcheck"), P(a.run, "goldcheck"))
    else:
        A3.PROTO_CPUS = a.cpus
        A3.cmd_base(argparse.Namespace(run=a.run, jars=a.jars))
        A3.cmd_goldcheck(argparse.Namespace(run=a.run, jars=a.jars, pgport=a.pgport))
    make_ctx(a)


def cmd_ctx(a):
    make_ctx(a)


def make_ctx(a):
    """ctx.json of a run: schema texts, cheat sheet, examples, jar and head; needs the base database and the references of the run."""
    eng = jload(P(a.run, "goldcheck", "gold_check_detail.json"))["engine"]["engine_jar_sha256"]
    jar = L.sha(os.path.join(a.jars, "arcadedb-engine-26.12.1-SNAPSHOT.jar"))
    if eng != jar:
        sys.exit(f"the reference was made on a different jar ({eng[:8]}) than {a.jars} ({jar[:8]})")
    ddl = open(P(a.run, "ddl.sql")).read()
    doc = open(a.syntax_doc).read()
    if ("GENERATED ALWAYS AS IDENTITY" in ddl) != A3.IDENTITY:
        sys.exit("the schema text and the identity mode disagree: run with PGARM3_PHASE=3b exactly when the head reports identity columns")
    ctx = {"identity": A3.IDENTITY, "ddl_graph": D.graph_ddl(ddl), "ddl_full": ddl, "cheat": D.cheatsheet(doc, ddl), "examples": D.examples_block(),
           "syntax_doc_sha256": hashlib.sha256(doc.encode()).hexdigest(), "head": a.head, "jar_sha256": jar,
           "ddl_sha256": hashlib.sha256(ddl.encode()).hexdigest(), "ddl_graph_sha256": hashlib.sha256(D.graph_ddl(ddl).encode()).hexdigest()}
    p2 = open(os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase2/ddl.sql")).read()
    ctx["graph_ddl_equals_phase2"] = D.graph_ddl(ddl).strip() == p2.strip()
    ctx["full_ddl_equals_phase3"] = hashlib.sha256(ddl.encode()).hexdigest() == "de9ed50841b6c6fc81024c9d6963e05fb4468038e27eb6f98cc0714c3d374a84"
    L.jdump(ctx, P(a.run, "ctx.json"))
    print(json.dumps({k: v for k, v in ctx.items() if k not in ("ddl_graph", "ddl_full", "cheat", "examples")}, indent=1))
    print(f"cheat sheet: {len(ctx['cheat'])} characters")


def proto_job(key, q, cell, stmts):
    return {"key": key, "kind": q["kind"], "lang": D.LANG[cell], "statements": list(stmts),
            "readbacks": D.readbacks(q, cell) if q["kind"] == "write" else []}


def state_ok(want, got):
    return A3.state_equal(want, got)


def judge(q, res, ref):
    """correct: the result of a read equals the reference rows, or the state after a write equals the PostgreSQL 18 reference state."""
    if res["status"] != "ok":
        return False
    if q["kind"] == "read":
        return resultcmp.rows_equal(q["ref_rows"], res.get("rows") or [], q["ordered"], D.READ_TOL["float_abs"], D.READ_TOL["float_rel"],
                                    bool(res.get("truncated")))
    return state_ok(ref[q["id"]]["readbacks"], res.get("readbacks"))


class Backends:
    """The three kinds of engine a scoring pass needs: the prototype jar (jobs), PostgreSQL 18 (reference and diagnostic), DuckDB (control)."""

    def __init__(self, run, jars, pgport, cpus):
        self.run, self.jars, self.pgport, self.cpus = run, jars, pgport, cpus
        self._pg = self._duck = self._dread = None

    def proto(self, jobs, tag):
        if not jobs:
            return {}
        res, header, restarts = L.run_jobs(jobs, self.jars, P(self.run, "basedb"), P(self.run, "ddl.sql"), P(self.run, "work"), tag, cpus=self.cpus)
        ctx = jload(P(self.run, "ctx.json"))
        if header["engine"]["engine_jar_sha256"] != ctx["jar_sha256"] or header["ddl_sha256"] != ctx["ddl_sha256"]:
            sys.exit("scoring on a different jar or schema than the references and the prompts: not scoring")
        return res

    def pg(self):
        if self._pg is None:
            import refs3
            self._pg = refs3.PgRef(self.pgport)
            self._pg.ensure(open(P(self.run, "ddl.sql")).read(), jload(P(self.run, "dump.json")), A3.IDENTITY)
        return self._pg

    def pg_run(self, job, kind):
        pg = self.pg()
        if kind == "write":
            return pg.run(job)
        res = {"key": job["key"], "status": "ok", "failed_index": None, "sqlstate": None, "exc_class": None, "error": None,
               "n_statements": 1, "rows": [], "truncated": False, "ms": 0}
        try:
            cx = pg.psycopg.connect(f"host=127.0.0.1 port={self.pgport} user=postgres password=CHANGE_ME dbname=base", autocommit=True)
            try:
                cx.execute("SET statement_timeout = '60s'")
                rows = [[seed3.canon(v) for v in r] for r in cx.execute(job["statements"][0]).fetchmany(201)]
                res.update(rows=rows[:200], truncated=len(rows) > 200)
            finally:
                cx.close()
        except pg.psycopg.Error as e:
            st = e.sqlstate
            res.update(status="syntax" if st == "42601" else "timeout" if st == "57014" else "outside_subset" if st == "0A000" else "runtime",
                       sqlstate=st, error=str(e).strip()[:600], failed_index=0)
        return res

    def duck_run(self, job, kind):
        import refs3
        import ldbc_subset
        if self._duck is None:
            data = ldbc_subset.load(os.path.expanduser("~/bench-data/ldbc/sf1"), 0)
            self._duck = refs3.DuckRef(data, P(self.run, "work", "base.duckdb"), P(self.run, "work", "duckwork"))
        if kind == "write":
            return self._duck.run(job)
        import threading
        res = {"key": job["key"], "status": "ok", "failed_index": None, "sqlstate": None, "exc_class": None, "error": None,
               "n_statements": 1, "rows": [], "truncated": False, "ms": 0}
        cx = self._duck.duckdb.connect(self._duck.base, read_only=True)
        timer = threading.Timer(60, cx.interrupt)
        timer.start()
        try:
            rows = [[seed3.canon(v) for v in r] for r in cx.execute(job["statements"][0]).fetchmany(201)]
            res.update(rows=rows[:200], truncated=len(rows) > 200)
        except Exception as e:  # noqa: BLE001
            msg = f"{type(e).__name__}: {e}"
            res.update(status="timeout" if "interrupt" in msg.lower() else "syntax" if "ParserException" in msg else "runtime",
                       exc_class=type(e).__name__, error=msg[:600], failed_index=0)
        finally:
            timer.cancel()
            cx.close()
        return res


def status_class(cell, status):
    return {"outside_subset": "refused", "syntax": "syntax_error", "timeout": "timeout", "engine_killed": "engine_killed"}.get(status, "runtime_error")


def sigkey(prefix, sig):
    return prefix + "|" + hashlib.sha256(json.dumps([sig[0], sig[1], list(sig[2])]).encode()).hexdigest()


class SigCache:
    """Results of statements already run in this run directory (same jar, same data, same references: a statement gives the same result
    again), so a statement that many samples, models and rounds write is executed once. Appended as JSON lines."""

    def __init__(self, run):
        self.path = P(run, "sigcache.jsonl")
        self.d = {x["k"]: x["v"] for x in jsonl(self.path)}

    def put(self, k, v):
        self.d[k] = v
        append(self.path, [{"k": k, "v": v}])


def run_signatures(be, sigs, Q, ref, tag):
    cache = SigCache(be.run)
    todo = {s: None for s in sigs if sigkey("p", s) not in cache.d}
    if todo:
        got = _run_signatures(be, todo, Q, ref, tag)
        for s, (res, ok) in got.items():
            cache.put(sigkey("p", s), [res, ok])
    return {s: tuple(cache.d[sigkey("p", s)]) for s in sigs if sigkey("p", s) in cache.d}


def _run_signatures(be, sigs, Q, ref, tag):
    """sigs: {(cell, qid, stmts tuple): None}. Returns {sig: (result, correct)} running each unique signature once."""
    protos, ducks, keys = [], [], {}
    for n, sig in enumerate(sigs):
        cell, qid, stmts = sig
        q = Q[qid]
        key = f"k{n}"
        keys[sig] = key
        if cell == "duck":
            ducks.append((key, sig, {"key": key, "statements": list(stmts),
                                     "readbacks": D.readbacks(q, "duck") if q["kind"] == "write" else []}))
        else:
            protos.append(proto_job(key, q, cell, stmts))
    out = {}
    res = be.proto(protos, tag)
    for sig, key in keys.items():
        if key in res:
            out[sig] = (res[key], judge(Q[sig[1]], res[key], ref))
    for key, sig, job in ducks:
        r = be.duck_run(job, Q[sig[1]]["kind"])
        out[sig] = (r, judge(Q[sig[1]], r, ref))
    return out


def goldcheck_sigs(Q, cells_kinds):
    sigs = {}
    for q in Q.values():
        for cell in D.CELLS:
            g = q["golds"].get(D.family(cell) if cell in D.PG_CELLS else cell)
            if g:
                sigs[(cell, q["id"], tuple(g))] = None
    return sigs


def cmd_goldcheck4(a):
    Q = {q["id"]: q for q in D.read_questions() + D.write_questions()}
    ref = jload(P(a.run, "goldcheck", "ref.json"))
    be = Backends(a.run, a.jars, a.pgport, a.cpus)
    sigs = {}
    for q in Q.values():
        for cell in ("pg0", "sqln", "cyph", "duck"):
            g = q["golds"]["pg" if cell == "pg0" else cell]
            if g:
                sigs[(cell, q["id"], tuple(g))] = None
    got = run_signatures(be, sigs, Q, ref, "gold4")
    verdict = {c: {} for c in ("pg", "sqln", "cyph", "duck", "pg18")}
    detail = {}
    for (cell, qid, stmts), (res, ok) in got.items():
        key = "pg" if cell == "pg0" else cell
        verdict[key][qid] = "ok" if ok else ("wrong" if res["status"] == "ok" else res["status"])
        if not ok:
            detail[f"{key}:{qid}"] = {"status": res["status"], "sqlstate": res.get("sqlstate"), "error": (res.get("error") or "")[:200]}
    for q in Q.values():  # the PostgreSQL gold on PostgreSQL 18: the reference of the reads; the writes' reference IS this run
        if q["kind"] == "read":
            r = be.pg_run({"key": "g", "statements": q["golds"]["pg"]}, "read")
            verdict["pg18"][q["id"]] = "ok" if judge(q, r, ref) else ("wrong" if r["status"] == "ok" else r["status"])
        else:
            verdict["pg18"][q["id"]] = "ok"
    # the worked examples: statements 1 and 2 as a write job, statement 3 as a read, on both engines, equal results
    ex_ok = True
    pj = {"key": "ex", "kind": "write", "lang": "postgresql", "statements": D.EXAMPLE_SETUP, "readbacks": D.EXAMPLE_CHECK}
    rp = be.proto([pj, {"key": "exr", "kind": "read", "lang": "postgresql", "statements": [D.EXAMPLE_READ], "readbacks": []}], "ex")
    r18 = be.pg_run({"key": "ex", "statements": D.EXAMPLE_SETUP, "readbacks": D.EXAMPLE_CHECK}, "write")
    r18r = be.pg_run({"key": "exr", "statements": [D.EXAMPLE_READ]}, "read")
    ex = {"prototype_setup": rp["ex"]["status"], "pg18_setup": r18["status"], "prototype_read": rp["exr"]["status"], "pg18_read": r18r["status"]}
    if not (rp["ex"]["status"] == "ok" and r18["status"] == "ok" and state_ok(r18["readbacks"], rp["ex"]["readbacks"])
            and r18["readbacks"][0] == [[1]] and rp["exr"]["status"] == "ok" and r18r["status"] == "ok"
            and sorted(map(str, rp["exr"]["rows"])) == sorted(map(str, r18r["rows"])) and r18r["rows"]):
        ex_ok = False
    ex["ok"] = ex_ok
    ex["detail"] = {"setup_readbacks_prototype": rp["ex"].get("readbacks"), "setup_readbacks_pg18": r18.get("readbacks"),
                    "read_rows_prototype": rp["exr"].get("rows"), "read_rows_pg18": r18r.get("rows")}
    ex["errors"] = [x.get("error") for x in (rp["ex"], rp["exr"], r18, r18r) if x.get("error")]
    L.jdump({"verdict": verdict, "detail": detail, "examples": ex, "engine": jload(P(a.run, "ctx.json"))["jar_sha256"],
             "pg_version": be.pg().version()}, P(a.run, "gold4.json"))
    for fam, v in verdict.items():
        print(fam, dict(collections.Counter(v.values())))
    print("examples:", ex)
    bad = [k for k in ("pg18",) for q, s in verdict[k].items() if s != "ok"] + [("duck", q) for q, s in verdict["duck"].items() if s != "ok"]
    if bad:
        sys.exit(f"INSTRUMENT PROBLEM: PostgreSQL 18 or DuckDB gold not ok: {bad[:10]}")
    if not ex_ok:
        sys.exit("the worked examples do not run identically on the prototype and PostgreSQL 18: fix the examples before any call")


# ---------------------------------------------------------------- build
def frozen_files(run):
    names = ["armlib.py", "p4data.py", "pgarm4.py", "pgengine4.py", "pgengine.py", "p3_questions.yaml", "p4_golds_native.yaml", "pg_golds_p2.yaml",
             "seed3.py", "refs3.py", "pgarm3.py", "vendor/questions.yaml", "vendor/gold_rows.json", "vendor/resultcmp.py"]
    out = {n: P(HERE, n) for n in names}
    for f in sorted(os.listdir(P(HERE, "prompts", "p4"))):
        out["prompts/p4/" + f] = P(HERE, "prompts", "p4", f)
    for f in RUN_FILES:
        out[f] = P(run, f)
    return out


def cmd_caps(a):
    """Caps from the design estimate: a (sub-run, model) cap is 1.35 times its expected cost, rounded up to 0.5 USD; the phase cap and the
    study cap are the owner's; Opus's share is the sum of its two caps, so the owner can see and drop it."""
    est = jload(P(a.run, "estimate.json"))
    caps, tot = {"phase4/*": PHASE_CAP, "phase4/canary/*": 0.5}, collections.defaultdict(float)
    for k, rounds in est["estimate"].items():
        sub, m = k.split("|")
        exp = sum(r["usd_expected"] for r in rounds)
        cap = float(int(exp * 1.35 * 2 + 0.999)) / 2
        caps[f"phase4/{sub}/{m}/*"] = cap
        tot[m] += cap
        tot[sub] += cap
    for m in MODELS:
        caps[f"phase4/*/{m}/*"] = round(tot[m], 1)
    for sub in SUBRUNS:
        caps[f"phase4/{sub}/*"] = round(tot[sub], 1)
    L.jdump(caps, P(a.run, "caps.json"))
    print("caps:", json.dumps(caps, indent=1), "\nsum of the model caps:", round(sum(tot[m] for m in MODELS), 1), "against the phase cap", PHASE_CAP)


def cmd_build(a):
    if os.path.exists(P(a.run, "manifest.json")):
        sys.exit("manifest.json exists: a run directory holds one build (a changed run is a new run)")
    samples = parse_samples(a.samples)
    qs = D.read_questions() + D.write_questions()
    eps = []
    for sub, kind in SUBRUNS.items():
        for m in MODELS:
            for cell in D.CELLS:
                for q in [x for x in qs if x["kind"] == kind]:
                    for s in range(1, samples[m] + 1):
                        eps.append({"eid": f"{SHORT[m]}|{cell}|{q['id']}|{s}", "subrun": sub, "model": m, "cell": cell, "qid": q["id"], "sample": s})
    with open(P(a.run, "episodes.jsonl"), "w") as f:
        for e in eps:
            f.write(json.dumps(e) + "\n")
    ctx = jload(P(a.run, "ctx.json"))
    if not os.path.exists(P(a.run, "caps.json")):
        sys.exit("run `estimate` and `caps` first: the caps are part of the frozen manifest")
    caps = jload(P(a.run, "caps.json"))
    man = {"created_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "models": MODELS, "samples": samples, "cells": D.CELLS,
           "subruns": list(SUBRUNS), "max_attempts": MAX_ATTEMPTS, "params": L.PARAMS, "price": L.PRICE, "caps": caps, "study_cap": STUDY_CAP,
           "phase_cap": PHASE_CAP, "reserve_3b": RESERVE_3B, "n_episodes": len(eps), "jar_sha256": ctx["jar_sha256"], "head": ctx["head"],
           "ddl_sha256": ctx["ddl_sha256"], "frozen_sha256": {k: L.sha(v) for k, v in frozen_files(a.run).items()}, "batches": {}}
    L.jdump(man, P(a.run, "manifest.json"))
    print(f"built {len(eps)} episodes; first-attempt requests per model:", {SHORT[m]: sum(1 for e in eps if e['model'] == m) for m in MODELS})


RUN_FILES = ("ctx.json", "ddl.sql", "goldcheck/ref.json", "gold4.json")


def check_frozen(run):
    man = jload(P(run, "manifest.json"))
    bad = []
    for k, v in man["frozen_sha256"].items():
        path = P(run, k) if k in RUN_FILES else P(HERE, k)
        if not os.path.exists(path) or L.sha(path) != v:
            bad.append(k)
    if bad:
        sys.exit(f"frozen files changed since the build: {bad}. A change is a new run in a new directory.")
    return man


# ---------------------------------------------------------------- state of the episodes
def load_all(run):
    man = jload(P(run, "manifest.json"))
    eps = {e["eid"]: e for e in jsonl(P(run, "episodes.jsonl"))}
    att = jsonl(P(run, "attempts.jsonl"))
    scored = {(r["eid"], r["attempt"]): r for r in jsonl(P(run, "scored.jsonl"))}
    Q = {q["id"]: q for q in D.read_questions() + D.write_questions()}
    return man, eps, att, scored, Q


def episode_state(eps, att, scored):
    """eid -> {"attempts": n scored, "status": open|closed|new|awaiting_score, "history": [(reply, feedback)]}"""
    byeid = collections.defaultdict(dict)
    for x in att:
        byeid[x["eid"]][x["attempt"]] = x
    st = {}
    for eid in eps:
        n, hist, closed, awaiting = 0, [], False, 0
        for k in range(1, MAX_ATTEMPTS + 1):
            if k not in byeid[eid]:
                break
            s = scored.get((eid, k))
            if s is None:
                awaiting = k
                break
            n = k
            hist.append((byeid[eid][k]["reply"], s.get("feedback")))
            if s["closed"]:
                closed = True
                break
        status = "closed" if closed or n >= MAX_ATTEMPTS else "awaiting_score" if awaiting else "new" if n == 0 else "open"
        st[eid] = {"attempts": n, "status": status, "history": hist, "awaiting_k": awaiting}
    return st


def build_ctx(run):
    ctx = jload(P(run, "ctx.json"))
    return ctx


def request_for(e, state, Q, ctx):
    q = Q[e["qid"]]
    msgs = [{"role": "user", "content": D.render_prompt(e["cell"], q, ctx)}]
    for reply, fb in state["history"]:
        msgs.append({"role": "assistant", "content": reply})
        msgs.append({"role": "user", "content": fb})
    return msgs


# ---------------------------------------------------------------- estimates
def calib():
    """Characters per input token of the prompts of phase 3 (measured: prompt length against the input tokens the API billed), per family."""
    out = {"ddl": 2.0, "plain": 2.0, "source": "default 2.0"}
    r3 = os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase3-cc8179ab49")
    try:
        reqs = {(r["model"], r["arm"], r["question_id"], r["sample"]): len(r["prompt"]) for r in jsonl(P(r3, "requests.jsonl"))}
        tot = {"pg": [0, 0], "sql_control": [0, 0]}
        for g in jsonl(P(r3, "generations.jsonl")):
            k = (g["model"], g["arm"], g["question_id"], g["sample"])
            if g.get("usage") and k in reqs:
                tot[g["arm"]][0] += reqs[k]
                tot[g["arm"]][1] += g["usage"]["input_tokens"]
        out.update(ddl=round(tot["pg"][0] / tot["pg"][1], 3), plain=round(tot["sql_control"][0] / tot["sql_control"][1], 3),
                   source="phase 3 requests against billed input tokens (haiku and sonnet)")
    except (OSError, KeyError, ZeroDivisionError):
        pass
    return out


def out_means():
    """Mean output tokens per request observed in earlier phases: reads from phase 2 (pg and control), writes from phase 3; Opus has no
    observation and takes the larger of the two other models' means (planning figure, never a result)."""
    base = os.path.expanduser("~/build-scratch/pg-llm-arm/runs")
    acc = collections.defaultdict(lambda: [0, 0])
    for run, kind in (("phase2", "read"), ("phase3-cc8179ab49", "write")):
        for g in jsonl(P(base, run, "generations.jsonl")):
            if g.get("usage"):
                acc[(g["model"], kind)][0] += g["usage"]["output_tokens"]
                acc[(g["model"], kind)][1] += 1
    mean = {k: v[0] / v[1] for k, v in acc.items() if v[1]}
    for kind in ("read", "write"):
        for m in MODELS[:2]:
            mean.setdefault((m, kind), 600.0)
        mean[("claude-opus-5-5", kind)] = max(mean[(MODELS[0], kind)], mean[(MODELS[1], kind)])
    return {f"{m}|{k}": round(v, 1) for (m, k), v in mean.items()}


def fam_of(cell):
    return "ddl" if cell in D.PG_CELLS else "plain"


def plan_figures():
    return {"calibration": calib(), "out_mean": out_means(), "plan_open": {f"{k[0]}|{k[1]}": v for k, v in PLAN_OPEN.items()},
            "plan_open_2": PLAN_OPEN_2, "feedback_tokens": 120, "opus_tokenizer_factor": OPUS_TOKENIZER}


def prompt_chars(run, Q, ctx, subrun_kind):
    """chars of the first prompt per (cell, qid) of one sub-run."""
    return {(c, q["id"]): len(D.render_prompt(c, q, ctx)) for q in Q.values() if q["kind"] == subrun_kind for c in D.CELLS}


def estimate_design(run, samples, fig, Q, ctx):
    """Expected and pessimistic USD per (sub-run, model, round) at the planning figures (a design table: no result is read here)."""
    est = {}
    for sub, kind in SUBRUNS.items():
        chars = prompt_chars(run, Q, ctx, kind)
        for m in MODELS:
            n_s = samples[m]
            om = fig["out_mean"][f"{m}|{kind}"]
            tf = OPUS_TOKENIZER if m == "claude-opus-5-5" else 1.0
            rounds = []
            for rnd in (1, 2, 3):
                n_out_req = 0.0
                tin = 0.0
                for (c, qid), ch in chars.items():
                    frac = 1.0 if rnd == 1 else PLAN_OPEN[(kind, c)] * (PLAN_OPEN_2 if rnd == 3 else 1.0)
                    cnt = n_s * frac
                    base = ch / fig["calibration"][fam_of(c)]
                    tin += cnt * (base + (rnd - 1) * (om + fig["feedback_tokens"]))
                    n_out_req += cnt
                exp = L.usd(m, tin, n_out_req * om)
                pess = L.usd(m, tin * tf, n_out_req * om * 3)
                rounds.append({"round": rnd, "requests": round(n_out_req), "input_tokens": round(tin), "output_tokens": round(n_out_req * om),
                               "usd_expected": round(exp, 3), "usd_pessimistic_x3_out_and_tokenizer": round(pess, 3),
                               "usd_expected_x125": round(exp * OVERSHOOT, 3)})
            est[f"{sub}|{m}"] = rounds
    return est


def worst_case(run, samples, fig, Q, ctx):
    """Every episode open through all three rounds, outputs at 3 times the planning mean, Opus tokenizer at the pessimistic factor."""
    tot = {}
    for sub, kind in SUBRUNS.items():
        chars = prompt_chars(run, Q, ctx, kind)
        for m in MODELS:
            om = fig["out_mean"][f"{m}|{kind}"] * 3
            tf = OPUS_TOKENIZER if m == "claude-opus-5-5" else 1.0
            usd = 0.0
            for rnd in (1, 2, 3):
                tin = sum(samples[m] * (ch / fig["calibration"][fam_of(c)] + (rnd - 1) * (om + fig["feedback_tokens"])) for (c, _), ch in chars.items())
                usd += L.usd(m, tin * tf, len(chars) * samples[m] * om)
            tot[f"{sub}|{m}"] = round(usd, 2)
    return tot


def cmd_estimate(a):
    man = jload(P(a.run, "manifest.json")) if os.path.exists(P(a.run, "manifest.json")) else None
    samples = man["samples"] if man else parse_samples(a.samples)
    ctx = jload(P(a.run, "ctx.json"))
    Q = {q["id"]: q for q in D.read_questions() + D.write_questions()}
    fig = plan_figures()
    est = estimate_design(a.run, samples, fig, Q, ctx)
    out = {"samples": samples, "figures": fig, "estimate": est, "worst_case_usd": worst_case(a.run, samples, fig, Q, ctx)}
    tot = collections.defaultdict(float)
    for k, rounds in est.items():
        sub, m = k.split("|")
        tot[m] += sum(r["usd_expected"] for r in rounds)
        tot["ALL"] += sum(r["usd_expected"] for r in rounds)
    out["expected_total_usd_by_model"] = {k: round(v, 2) for k, v in tot.items()}
    L.jdump(out, P(a.run, "estimate.json"))
    print(json.dumps(out["expected_total_usd_by_model"]), "worst case:", out["worst_case_usd"])
    for k, rounds in est.items():
        for r in rounds:
            print(f"  {k:36s} r{r['round']} requests {r['requests']:6d} in {r['input_tokens']:9d} out {r['output_tokens']:8d} "
                  f"expected {r['usd_expected']:7.3f} pessimistic {r['usd_pessimistic_x3_out_and_tokenizer']:7.3f}")


# ---------------------------------------------------------------- plan, submit, collect
def batch_scope(sub, m, rnd):
    return f"phase4/{sub}/{m}/r{rnd}"


def batch_estimate(reqs, m, kind_of, fig):
    """expected USD of one batch from the characters of its messages and the planning output mean."""
    tin = 0.0
    for r in reqs:
        ch = sum(len(x["content"]) for x in r["messages"])
        tin += ch / fig["calibration"][fam_of(r["cell"])]
    om = fig["out_mean"][f"{m}|{kind_of}"]
    return L.usd(m, tin, len(reqs) * om), tin, len(reqs) * om


def messages_upto(eid, upto, eps, by, scored, Q, ctx):
    """The messages of attempt `upto` of an episode, rebuilt from the prompt, the replies and the feedback of the attempts before it."""
    e = eps[eid]
    m = [{"role": "user", "content": D.render_prompt(e["cell"], Q[e["qid"]], ctx)}]
    for k in range(1, upto):
        m.append({"role": "assistant", "content": by[eid][k]["reply"]})
        m.append({"role": "user", "content": scored[(eid, k)]["feedback"]})
    return m


def measured_estimate(run, sub, model, rnd, reqs):
    """Addendum 2. Expected cost of a round >= 2 from the MEASURED tokens of the previous round of the same cell: characters per billed input
    token of that cell's attempts of round rnd-1 applied to the exact characters of the messages about to be sent (they carry the previous
    statement and the engine's error text), and as output the measured output tokens of each episode's own previous attempt. Round 1 keeps
    the planning estimate (batch_estimate)."""
    _m, eps, att, scored, Q = load_all(run)
    ctx = jload(P(run, "ctx.json"))
    by = collections.defaultdict(dict)
    for x in att:
        by[x["eid"]][x["attempt"]] = x
    ch, tk, outs = collections.Counter(), collections.Counter(), collections.defaultdict(list)
    for eid, e in eps.items():
        p = by[eid].get(rnd - 1)
        if e["subrun"] == sub and e["model"] == model and p and p["usage"]:
            ch[e["cell"]] += sum(len(m["content"]) for m in messages_upto(eid, rnd - 1, eps, by, scored, Q, ctx))
            tk[e["cell"]] += p["usage"]["input_tokens"]
            outs[e["cell"]].append(p["usage"]["output_tokens"])
    allcpt = sum(ch.values()) / max(1, sum(tk.values())) or 2.0
    tin = tout = 0.0
    for r in reqs:
        c = r["cell"]
        tin += sum(len(m["content"]) for m in r["messages"]) / (ch[c] / tk[c] if tk[c] else allcpt)
        prev = by[r["eid"]].get(rnd - 1)
        tout += prev["usage"]["output_tokens"] if prev and prev["usage"] else (sum(outs[c]) / len(outs[c]) if outs[c] else 600.0)
    return L.usd(model, tin, tout), tin, tout


def cmd_plan(a, quiet=False):
    check_frozen(a.run)
    ctx = jload(P(a.run, "ctx.json"))
    _, eps, att, scored, Q = load_all(a.run)
    st = episode_state(eps, att, scored)
    bad = [eid for eid, e in eps.items() if e["subrun"] == a.subrun and e["model"] == a.model and st[eid]["status"] == "awaiting_score" and st[eid]["awaiting_k"] < a.round]
    if bad:
        sys.exit(f"{len(bad)} attempts are not scored yet: run `score` first")
    reqs = []
    for eid, e in eps.items():
        if e["subrun"] != a.subrun or e["model"] != a.model or st[eid]["attempts"] != a.round - 1 or st[eid]["status"] not in ("new", "open"):
            continue
        if e["sample"] > (getattr(a, "max_sample", None) or 99):  # Opus runs at the largest sample count the gate admits (5, 3 or 2)
            continue
        reqs.append({"custom_id": f"r{a.round}-{len(reqs):05d}", "eid": eid, "cell": e["cell"], "model": e["model"],
                     "messages": request_for(e, st[eid], Q, ctx)})
    fig = jload(P(a.run, "estimate.json"))["figures"] if os.path.exists(P(a.run, "estimate.json")) else plan_figures()
    with open(P(a.run, f"requests-{a.subrun}-{SHORT[a.model]}-r{a.round}.jsonl"), "w") as f:
        for r in reqs:
            f.write(json.dumps(r) + "\n")
    exp_plan, tin, tout = batch_estimate(reqs, a.model, SUBRUNS[a.subrun], fig)
    exp, basis = exp_plan, "planning figures"
    if a.round >= 2 and reqs:
        exp, tin, tout = measured_estimate(a.run, a.subrun, a.model, a.round, reqs)
        basis = f"measured tokens of round {a.round - 1} (planning estimate {exp_plan:.4f})"
    L.jdump({"exp": exp, "exp_plan": exp_plan, "basis": basis, "requests": len(reqs)},
            P(a.run, f"requests-{a.subrun}-{SHORT[a.model]}-r{a.round}.meta.json"))
    if not quiet:
        print(f"plan {a.subrun} {SHORT[a.model]} round {a.round}: {len(reqs)} requests, input about {tin:,.0f} tokens, output about {tout:,.0f}, "
              f"expected {exp:.4f} USD at batch prices from the {basis} (guard need {exp * OVERSHOOT:.4f})")
    return reqs, exp, exp_plan


def guard(run, man, sub, m, rnd, reqs, exp, max_sample=None):
    led = L.Ledger(ledger_path(run))
    if m == "claude-opus-5-5":
        opus_gate(run, man, led, max_sample)
    need = exp * OVERSHOOT
    return led.check(batch_scope(sub, m, rnd), need, man["caps"], man["study_cap"], reserve={"phase3b*": man["reserve_3b"]}), need


def cmd_submit(a):
    man = check_frozen(a.run)
    reqs, exp, exp_plan = cmd_plan(a)
    if not reqs:
        print("nothing to submit")
        return
    if exp_plan > 0 and exp > HARD_STOP * exp_plan:
        sys.exit(f"refuse: the expected cost {exp:.4f} of this batch is over {HARD_STOP:.0f} times its planning estimate {exp_plan:.4f}")
    key = f"{a.subrun}/{SHORT[a.model]}/r{a.round}"
    pending = man["batches"].get(key)
    if pending and not pending.get("collected"):
        sys.exit(f"a batch for {key} exists and is not collected: {pending['id']}")
    if os.path.exists(P(a.run, "DRYRUN")) and not a.dry_run:
        sys.exit("this run directory is a dry run: nothing is sent from it")
    info, need = guard(a.run, man, a.subrun, a.model, a.round, reqs, exp, getattr(a, "max_sample", None))
    print(f"guard ok: need {need:.3f}, study spent {info['study_spent']:.3f}, reserved elsewhere {info['reserved_elsewhere']:.3f}")
    if a.dry_run:
        print(f"dry run: {len(reqs)} requests would be sent; nothing sent")
        return
    bid, ver = L.submit_batch([{"custom_id": r["custom_id"], "model": r["model"], "messages": r["messages"]} for r in reqs])
    man["batches"][key] = {"id": bid, "n": len(reqs), "est_expected_usd": round(exp, 4), "est_planning_usd": round(exp_plan, 4), "created": time.time(), "collected": False,
                           "custom": {r["custom_id"]: r["eid"] for r in reqs}}
    man["anthropic_sdk"] = ver
    L.jdump(man, P(a.run, "manifest.json"))
    print(f"batch {bid} submitted for {key}: {len(reqs)} requests")


def ingest(a, man, key, results):
    """Write the attempts of a collected batch and the ledger entry. A request that errored is redone by the next `plan` (at most twice)."""
    b = man["batches"][key]
    errs = jsonl(P(a.run, "api-errors.jsonl"))
    cnt = collections.Counter((x["eid"], x["round"]) for x in errs)
    rows, tin, tout, n_ok = [], 0, 0, 0
    for r in results:
        eid = b["custom"][r["custom_id"]]
        if r["result_type"] != "succeeded" and cnt[(eid, a.round)] < 2:
            append(P(a.run, "api-errors.jsonl"), [{"eid": eid, "round": a.round, "result_type": r["result_type"], "error": r["error"], "batch": b["id"]}])
            continue
        if r["usage"]:
            tin += r["usage"]["input_tokens"]
            tout += r["usage"]["output_tokens"]
        n_ok += r["result_type"] == "succeeded"
        rows.append({"eid": eid, "attempt": a.round, "reply": r["text"], "stop_reason": r["stop_reason"], "usage": r["usage"],
                     "result_type": r["result_type"], "error": r["error"], "batch": b["id"]})
    append(P(a.run, "attempts.jsonl"), rows)
    usd = L.usd(a.model, tin, tout)
    led = L.Ledger(ledger_path(a.run))
    led.record(batch_scope(a.subrun, a.model, a.round), a.model, b["id"], len(results), tin, tout, usd, est_expected_usd=b["est_expected_usd"],
               n_requests=b["n"], subrun=a.subrun, round=a.round, est_planning_usd=b.get("est_planning_usd", b["est_expected_usd"]))
    b["collected"] = True
    b["measured_usd"] = round(usd, 4)
    L.jdump(man, P(a.run, "manifest.json"))
    ratio = usd / b["est_expected_usd"] if b["est_expected_usd"] else 0
    print(f"{key}: {len(results)} results ({n_ok} succeeded), input {tin}, output {tout}, {usd:.4f} USD vs expected {b['est_expected_usd']:.4f} "
          f"(ratio {ratio:.2f}); phase 4 total {led.spent('phase4/*'):.4f} of {man['phase_cap']}")
    plan_ratio = usd / b.get("est_planning_usd", b["est_expected_usd"]) if b.get("est_planning_usd", b["est_expected_usd"]) else 0
    if plan_ratio > HARD_STOP:
        print(f"STOP: this batch cost {plan_ratio:.2f} times its planning estimate (hard stop {HARD_STOP:.0f}); nothing further is submitted until the owner reads this")
        return False
    if ratio > OVERSHOOT:
        print(f"STOP: this batch cost more than {OVERSHOOT:.2f} times its estimate (ratio {ratio:.2f}, planning ratio {plan_ratio:.2f}); nothing further is "
              f"submitted until the owner reads this")
        return False
    return True


def cmd_wait(a):
    man = jload(P(a.run, "manifest.json"))
    key = f"{a.subrun}/{SHORT[a.model]}/r{a.round}"
    if key not in man["batches"]:
        sys.exit(f"no batch for {key}")
    deadline = time.time() + 4 * 3600
    while time.time() < deadline:
        try:
            res = L.collect_batch(man["batches"][key]["id"])
            if res is not None:
                return ingest(a, man, key, res)
        except SystemExit:
            raise
        except Exception as e:  # noqa: BLE001  (a flaky network: try again)
            print("retry after", type(e).__name__, str(e)[:100], flush=True)
        time.sleep(45)
    sys.exit("deadline: the batch did not end in 4 hours")


# ---------------------------------------------------------------- scoring
def cmd_score(a):
    check_frozen(a.run)
    _, eps, att, scored, Q = load_all(a.run)
    ref = jload(P(a.run, "goldcheck", "ref.json"))
    new = [x for x in att if x["attempt"] == a.round and eps[x["eid"]]["subrun"] == a.subrun and (x["eid"], x["attempt"]) not in scored]
    if not new:
        print("nothing new to score")
        return
    recs, sigs = [], {}
    for x in new:
        e, q = eps[x["eid"]], Q[eps[x["eid"]]["qid"]]
        failed = x["result_type"] != "succeeded" or x["stop_reason"] in ("refusal", "max_tokens") or not (x["reply"] or "").strip()
        tb, tf = L.extract_B(x["reply"] or ""), L.extract_F(x["reply"] or "")
        r = {"eid": x["eid"], "attempt": x["attempt"], "model": e["model"], "cell": e["cell"], "qid": e["qid"], "sample": e["sample"],
             "subrun": e["subrun"], "kind": q["kind"], "group": q["group"], "stop_reason": x["stop_reason"], "usage": x["usage"],
             "failed_generation": failed, "stmt_text": tb, "prose_wrap": tb != tf, "screen": None, "statements": [], "class": None,
             "class_F": None, "sqlstate": None, "error": None, "failed_index": None, "n_statements": 0, "pg18_status": None, "pg18_correct": None,
             "pg18_error": None, "fake_expect": x.get("fake_expect"), "fake_expect_F": x.get("fake_expect_F")}
        recs.append(r)
        if failed:
            continue
        stmts, why = D.screen(e["cell"], q["kind"], tb)
        r["statements"], r["screen"], r["n_statements"] = stmts, why, len(stmts)
        if not why:
            sigs[(e["cell"], e["qid"], tuple(stmts))] = None
        if x["attempt"] == 1 and tf != tb:  # the frozen rule of phases 1 to 3, scored on the first attempt for comparison
            sf, wf = D.screen(e["cell"], q["kind"], tf)
            r["F"] = {"statements": sf, "screen": wf}
            if not wf:
                sigs[(e["cell"], e["qid"], tuple(sf))] = None
    be = Backends(a.run, a.jars, a.pgport, a.cpus)
    got = run_signatures(be, sigs, Q, ref, f"score-{a.subrun}-r{a.round}")
    diag, dcache = {}, SigCache(a.run)
    for sig, (res, ok) in got.items():  # PostgreSQL 18 on every pg-cell statement the prototype did not get right (diagnostic, never a class)
        if sig[0] in D.PG_CELLS and not ok:
            q = Q[sig[1]]
            k = sigkey("d", sig)
            if k not in dcache.d:
                dcache.put(k, be.pg_run({"key": "d", "statements": list(sig[2]), "readbacks": D.readbacks(q, "pg0") if q["kind"] == "write" else []}, q["kind"]))
            diag[sig] = dcache.d[k]
    for r in recs:
        cell, q = r["cell"], Q[r["qid"]]
        if r["failed_generation"]:
            r["class"] = "failed_generation"
        elif r["screen"]:
            r["class"] = "not_a_query"
        else:
            res, ok = got[(cell, r["qid"], tuple(r["statements"]))]
            r.update(status=res["status"], sqlstate=res.get("sqlstate"), error=res.get("error"), failed_index=res.get("failed_index"))
            r["class"] = "correct" if ok else "wrong" if res["status"] == "ok" else status_class(cell, res["status"])
            d = diag.get((cell, r["qid"], tuple(r["statements"])))
            if d is not None:
                r["pg18_status"], r["pg18_error"] = d["status"], (d.get("error") or "")[:300]
                r["pg18_correct"] = judge(q, d, ref)
        if "F" in r:
            f = r.pop("F")
            if f["screen"]:
                r["class_F"] = "not_a_query"
            else:
                res, ok = got[(cell, r["qid"], tuple(f["statements"]))]
                r["class_F"] = "correct" if ok else "wrong" if res["status"] == "ok" else status_class(cell, res["status"])
        elif r["attempt"] == 1:
            r["class_F"] = r["class"]
        r["closed"] = r["class"] not in FAIL_OPEN or r["attempt"] >= MAX_ATTEMPTS
        r["feedback"] = None
        if not r["closed"]:
            r["feedback"] = D.feedback_text(cell, q["kind"], r["class"], {"screen": r["screen"], "sqlstate": r["sqlstate"], "error": r["error"],
                                                                        "failed_index": r["failed_index"], "n_statements": r["n_statements"]})
    append(P(a.run, "scored.jsonl"), recs)
    mism = [r for r in recs if r["fake_expect"] and r["class"] != r["fake_expect"]]
    mism_f = [r for r in recs if r["fake_expect_F"] and r["class_F"] != r["fake_expect_F"]]
    print(f"scored {len(recs)} attempts of {a.subrun} round {a.round}:", dict(collections.Counter(r["class"] for r in recs)))
    if any(r["fake_expect"] for r in recs):
        print(f"  dry run check: {len(mism)} classified differently from what the fake model meant; rule F: {len(mism_f)}")
        for r in (mism + mism_f)[:12]:
            print("   ", r["eid"], "meant", r["fake_expect"], r["fake_expect_F"], "got", r["class"], r["class_F"], "|", (r["error"] or r["screen"] or "")[:100])
    return recs


# ---------------------------------------------------------------- the fake model (dry run only)
def cmd_fake(a):
    if not os.path.exists(P(a.run, "DRYRUN")):
        sys.exit("the fake model runs only in a dry-run directory")
    check_frozen(a.run)
    gold4 = jload(P(a.run, "gold4.json"))["verdict"]
    _, eps, att, scored, Q = load_all(a.run)
    reqs = jsonl(P(a.run, f"requests-{a.subrun}-{SHORT[a.model]}-r{a.round}.jsonl"))
    rows = []
    for r in reqs:
        e = eps[r["eid"]]
        q = Q[e["qid"]]
        cell, kind = e["cell"], q["kind"]
        h = int(hashlib.sha256((r["eid"] + "|fake").encode()).hexdigest(), 16)
        key = "pg" if cell in D.PG_CELLS else cell
        g = q["golds"].get(key)
        gold = ";\n".join(g) if g else None
        gok = gold4[key].get(e["qid"]) == "ok"
        lang_cy = cell == "cyph"
        broken = "MATCH (n RETURN n" if lang_cy else "SELECT 1 FORM x"
        kinds = ["gold", "gold", "gold_fenced_prose", "wrong", "syntax", "prose", "maxtok", "gold", "gold", "wrong_ran_prose"]
        k = kinds[h % 10]
        stop, expect, expect_f = "end_turn", None, None
        noop = "RETURN 1" if lang_cy else "SELECT 1"
        if a.round > 1:  # a repair: three of five attempts that saw an error now give the gold, the rest repeat the failure
            k = "gold" if h % 5 < 3 else "syntax"
        if k == "gold" or k == "gold_fenced_prose":
            text = gold if gold else broken
            if gold is None:
                expect = "syntax_error"
            elif gok:
                expect = "correct"
            if k == "gold_fenced_prose" and gold:
                text = "Here is the statement you asked for:\n\n```sql\n" + gold + "\n```\n\nIt does what the task says."
                expect_f = "not_a_query"
        elif k == "wrong":
            text = ("RETURN 424242 AS n" if lang_cy else "SELECT 424242 AS n") if kind == "read" else noop
            expect = "correct" if q.get("unchanged") else "wrong"
        elif k == "wrong_ran_prose":
            text = "Sure.\n```sql\n" + (("RETURN 424242 AS n" if lang_cy else "SELECT 424242 AS n") if kind == "read" else noop) + "\n```"
            expect = "correct" if q.get("unchanged") else "wrong"
            expect_f = "not_a_query"
        elif k == "syntax":
            text, expect = broken, "syntax_error"
        elif k == "prose":
            text, expect = "I would first look at the schema and then answer.", "not_a_query"
        else:
            text, stop, expect = "", "max_tokens", "failed_generation"
        if a.round == 1 and expect_f is None:
            expect_f = expect if expect in ("not_a_query", "failed_generation") or not expect else None
        n_in = sum(len(x["content"]) for x in r["messages"]) // 2
        rows.append({"eid": r["eid"], "attempt": a.round, "reply": text, "stop_reason": stop, "usage": {"input_tokens": n_in, "output_tokens": 50 + h % 300},
                     "result_type": "succeeded", "error": None, "batch": "fake", "fake_expect": expect, "fake_expect_F": expect_f if a.round == 1 else None})
    append(P(a.run, "attempts.jsonl"), rows)
    meta = jload(P(a.run, f"requests-{a.subrun}-{SHORT[a.model]}-r{a.round}.meta.json"))
    exp = meta["exp"]
    led = L.Ledger(ledger_path(a.run))
    usd = L.usd(a.model, sum(x["usage"]["input_tokens"] for x in rows), sum(x["usage"]["output_tokens"] for x in rows))
    led.record(batch_scope(a.subrun, a.model, a.round), a.model, f"fake-{a.subrun}-{a.model}-r{a.round}", len(rows), sum(x["usage"]["input_tokens"] for x in rows),
               sum(x["usage"]["output_tokens"] for x in rows), usd, est_expected_usd=exp, est_planning_usd=meta["exp_plan"], n_requests=len(reqs),
               subrun=a.subrun, round=a.round)
    print(f"fake model: {len(rows)} attempts for {a.subrun} {SHORT[a.model]} round {a.round}")


# ---------------------------------------------------------------- the canary: six tiny requests, the only thing sent before the real rounds
def cmd_canary(a):
    """Two requests per model, with the request parameters of the study: a round 1 prompt (a read question, baseline cell) and a round 2 shape
    (prompt, an assistant turn, a feedback turn). It proves that the three models take the parameters and the multi-turn history before the
    big batches go; its cost (well under 0.05 USD) is a ledger entry under phase4/canary/ with a cap of 0.5 USD."""
    man = check_frozen(a.run)
    ctx = jload(P(a.run, "ctx.json"))
    Q = {q["id"]: q for q in D.read_questions()}
    q = Q["A01"]
    p1 = D.render_prompt("pg0", q, ctx)
    reqs = []
    for m in MODELS:
        fb = D.feedback_text("pg0", "read", "runtime_error", {"sqlstate": "42P01", "error": 'relation "person" does not exist', "failed_index": 0, "n_statements": 1})
        reqs.append({"custom_id": f"c1-{SHORT[m]}", "model": m, "messages": [{"role": "user", "content": p1}]})
        reqs.append({"custom_id": f"c2-{SHORT[m]}", "model": m, "messages": [{"role": "user", "content": p1}, {"role": "assistant", "content": "SELECT count(*) FROM person"},
                                                                             {"role": "user", "content": fb}]})
    if os.path.exists(P(a.run, "DRYRUN")) and not a.dry_run:
        sys.exit("this run directory is a dry run: nothing is sent from it")
    led = L.Ledger(ledger_path(a.run))
    led.check("phase4/canary/all", 0.05, man["caps"], man["study_cap"], reserve={"phase3b*": man["reserve_3b"]})
    if a.dry_run:
        print(f"dry run: {len(reqs)} canary requests would be sent; nothing sent")
        return
    bid, _ver = L.submit_batch(reqs)
    print("canary batch", bid)
    while True:
        res = L.collect_batch(bid)
        if res is not None:
            break
        time.sleep(30)
    tin = sum(r["usage"]["input_tokens"] for r in res if r["usage"])
    tout = sum(r["usage"]["output_tokens"] for r in res if r["usage"])
    usd = sum(L.usd(next(m for m in MODELS if SHORT[m] == r["custom_id"].split("-")[1]), r["usage"]["input_tokens"], r["usage"]["output_tokens"]) for r in res if r["usage"])
    led.record("phase4/canary/all", "all", bid, len(res), tin, tout, usd)
    for r in sorted(res, key=lambda x: x["custom_id"]):
        print(r["custom_id"], r["result_type"], r["stop_reason"], r["usage"] and (r["usage"]["input_tokens"], r["usage"]["output_tokens"]), repr(r["text"][:80]), r["error"])
    if any(r["result_type"] != "succeeded" for r in res):
        sys.exit("the canary did not succeed for every request: nothing further is submitted")


# ---------------------------------------------------------------- the Opus condition
def opus_gate(run, man, led, max_sample=None):
    """Registered rule: Opus runs only after Haiku and Sonnet have finished every round of every sub-run, no (sub-run, model) of those two
    cost more than 1.25 times its estimate, and the ledger total plus the Opus projection (from the measured tokens of the others, the
    Opus tokenizer factor and a 25 percent margin, addendum 2) stays under the phase cap and under the Opus share. The test \"a sub-run cost more
    than 1.25 times its estimate\" of the prereg is replaced (addendum 2) by that measured projection and by the hard stop of 3 times the planning estimate."""
    ent = [e for e in led.d["entries"] if e.get("scope", "").startswith("phase4/") and "subrun" in e]  # the canary has no sub-run
    lines, ok = [], True
    for sub in SUBRUNS:
        for m in MODELS[:2]:
            es = [e for e in ent if e["subrun"] == sub and e["model"] == m]
            rounds = {e["round"] for e in es}
            _m, eps, att, scored, _Q = load_all(run)
            st = episode_state(eps, att, scored)
            unfinished = [1 for k, e in eps.items() if e["subrun"] == sub and e["model"] == m and st[k]["status"] != "closed"]
            if unfinished or not rounds:
                ok = False
                lines.append(f"{sub}/{SHORT[m]}: rounds collected {sorted(rounds)}, episodes not finished {len(unfinished)}: not finished")
            meas, est = sum(e["usd_batch_price"] for e in es), sum(e["est_expected_usd"] for e in es)
            plan = sum(e.get("est_planning_usd", e["est_expected_usd"]) for e in es)
            lines.append(f"{sub}/{SHORT[m]}: measured {meas:.3f} USD; against the estimate of each round (round 1 planning, later rounds from the measured tokens "
                         f"of the previous round) {est:.3f} = ratio {meas / est if est else 0:.2f}; against the planning estimate alone {plan:.3f} = ratio {meas / plan if plan else 0:.2f}")
            if plan and meas / plan > HARD_STOP:
                ok = False
                lines.append(f"  -> over {HARD_STOP:.0f} times its planning estimate: Opus is dropped")
    # the projection: Opus rounds not yet collected, sized from the measured requests and tokens of Sonnet, per sample count k of Opus
    done = {(e["subrun"], e["round"]) for e in ent if e["model"] == MODELS[2]}
    base = {}
    for sub in SUBRUNS:
        tot = 0.0
        for e in [x for x in ent if x["subrun"] == sub and x["model"] == MODELS[1] and (sub, x["round"]) not in done]:
            out_per = max(x["output_tokens"] / max(1, x["results"]) for x in ent if x["subrun"] == sub and x["round"] == e["round"] and x["model"] in MODELS[:2])
            n = e["results"] / man["samples"][MODELS[1]]  # requests per sample of one model
            tot += L.usd("claude-opus-5-5", n * e["input_tokens"] / max(1, e["results"]) * man["samples"][MODELS[1]] * OPUS_TOKENIZER, n * out_per * man["samples"][MODELS[1]])
        base[sub] = tot * OPUS_MARGIN / man["samples"][MODELS[1]]  # USD per Opus sample, with the margin
    spent = led.spent("phase4/*")
    cap_o = man["caps"].get("phase4/*/claude-opus-5-5/*")
    spent_o = led.spent("phase4/*/claude-opus-5-5/*")
    fits = []
    for k in (man["samples"][MODELS[2]], 3, 2):
        proj = {s: v * k for s, v in base.items()}
        left = sum(proj.values())
        ok_k = spent + left <= man["phase_cap"] and (cap_o is None or spent_o + left <= cap_o)
        lines.append(f"Opus at {k} samples per question and cell: projection of the rounds still to run {json.dumps({s: round(v, 2) for s, v in proj.items()})} "
                     f"(margin {OPUS_MARGIN:.2f}); phase 4 spent {spent:.3f} + {left:.2f} = {spent + left:.2f} of {man['phase_cap']}, Opus {spent_o:.2f} + {left:.2f} of {cap_o}: "
                     f"{'fits' if ok_k else 'does not fit'}")
        if ok_k:
            fits.append(k)
    want = max_sample or man["samples"][MODELS[2]]
    if ok and fits and want > max(fits):
        ok = False
        lines.append(f"  -> Opus at {want} samples does not fit; the largest that fits is {max(fits)}: run with --max-sample {max(fits)}")
    if not fits:
        ok = False
        lines.append("  -> no sample count (5, 3, 2) fits")
    print("\n".join(lines))
    if not ok:
        sys.exit("OPUS GATE CLOSED for this request: Opus is not run at that size (not a failure of the plan)")
    print(f"opus gate open: the largest sample count that fits is {max(fits)} (asked: {want})")


def cmd_opus_gate(a):
    man = jload(P(a.run, "manifest.json"))
    opus_gate(a.run, man, L.Ledger(ledger_path(a.run)), getattr(a, "max_sample", None))


# ---------------------------------------------------------------- chain: the one command the key is given to
def cmd_chain(a):
    ok = True
    for rnd in (1, 2, 3):
        a.round, a.dry_run = rnd, False
        for _try in range(3):  # the first submission and at most two redos of requests that errored at the API
            reqs = cmd_plan(a, quiet=True)[0]
            if not reqs:
                break
            cmd_submit(a)
            ok = cmd_wait(a)
            if ok is False:
                cmd_score(a)  # the batch is paid for and ingested: score it before stopping
                sys.exit("stopped by a cost stop rule")
        cmd_score(a)


# ---------------------------------------------------------------- the dry run
def cmd_dryrun(a):
    if os.path.exists(P(a.run, "manifest.json")):
        sys.exit("dry-run directory already has a manifest")
    open(P(a.run, "DRYRUN"), "w").write("the ledger of this run directory is a copy: nothing here is real\n")
    led0 = jload(LEDGER_REAL)  # the ledger of the dry run: the spend of the other phases, none of phase 4 (real batches of the run must not count here)
    led0["entries"] = [e for e in led0["entries"] if not e.get("scope", "").startswith("phase4")]
    led0["spent_usd"] = round(sum(e["usd_batch_price"] for e in led0["entries"]), 4)
    L.jdump(led0, P(a.run, "ledger-dry.json"))
    cmd_estimate(argparse.Namespace(run=a.run, samples=a.samples))
    cmd_caps(argparse.Namespace(run=a.run))
    cmd_build(argparse.Namespace(run=a.run, samples=a.samples))
    cmd_canary(argparse.Namespace(run=a.run, dry_run=True))
    for m in MODELS:
        for sub in SUBRUNS:
            for rnd in (1, 2, 3):
                ns = argparse.Namespace(run=a.run, subrun=sub, model=m, round=rnd, jars=a.jars, pgport=a.pgport, cpus=a.cpus, dry_run=True)
                reqs, exp, _exp_plan = cmd_plan(ns)
                if not reqs:
                    continue
                man = jload(P(a.run, "manifest.json"))
                try:
                    print("  guard:", guard(a.run, man, sub, m, rnd, reqs, exp)[0])
                except SystemExit as e:
                    print("  GUARD REFUSED (the dry run goes on):", e)
                cmd_fake(ns)
                cmd_score(ns)
    print("\nDRY RUN EPISODE STATES")
    man, eps, att, scored, Q = load_all(a.run)
    st = episode_state(eps, att, scored)
    print(dict(collections.Counter((eps[k]["model"], s["status"], s["attempts"]) for k, s in st.items())))
    print("opus gate at the end of the dry run:")
    try:
        opus_gate(a.run, jload(P(a.run, "manifest.json")), L.Ledger(ledger_path(a.run)))
    except SystemExit as e:
        print("  ->", e)
    print("sample request (last message of a round 2 request):")
    r2 = jsonl(P(a.run, "requests-writes-haiku-r2.jsonl"))
    if r2:
        print(json.dumps(r2[0]["messages"][-1]["content"])[:700])
    cmd_table(argparse.Namespace(run=a.run))


# ---------------------------------------------------------------- the report
def cluster_diff(rows_a, rows_b, n_boot=2000):
    """Difference of two per-question mean outcomes (paired by question), 95 percent percentile interval of a bootstrap over questions."""
    qa, qb = collections.defaultdict(list), collections.defaultdict(list)
    for q, v in rows_a:
        qa[q].append(v)
    for q, v in rows_b:
        qb[q].append(v)
    qs = sorted(set(qa) & set(qb))
    if not qs:
        return None
    d = [sum(qa[q]) / len(qa[q]) - sum(qb[q]) / len(qb[q]) for q in qs]
    rng = random.Random(SEED)
    boots = sorted(sum(rng.choice(d) for _ in d) / len(d) for _ in range(n_boot))
    return sum(d) / len(d), boots[int(0.025 * n_boot)], boots[int(0.975 * n_boot)]


def fmtp(k, n):
    if not n:
        return "-"
    lo, hi = L.wilson(k, n)
    return f"{k}/{n} = {100 * k / n:.1f}% [{100 * lo:.1f}, {100 * hi:.1f}]"


def cmd_table(a):
    _man, eps, att, scored, Q = load_all(a.run)
    by = collections.defaultdict(list)  # (model, cell, subrun) -> list of episode summaries
    first = collections.defaultdict(dict)
    for (eid, k), r in scored.items():
        first[eid][k] = r
    for eid, e in eps.items():
        if not first.get(eid) or 1 not in first[eid]:
            continue
        rs = [first[eid][k] for k in sorted(first[eid])]
        last = rs[-1]
        by[(e["model"], e["cell"], e["subrun"])].append({"eid": eid, "qid": e["qid"], "n": len(rs), "t1": rs[0]["class"] == "correct", "t3": any(x["class"] == "correct" for x in rs),
                                                         "c1": rs[0]["class"], "cF": rs[0]["class_F"], "final": last["class"], "wrap": rs[0]["prose_wrap"],
                                                         "rs": rs})
    models = [m for m in MODELS if any(k[0] == m for k in by)]
    Lx, T = [], {}
    for sub in SUBRUNS:
        Lx += [f"## {sub}: first try, correct within 3 attempts, mean attempts (95% Wilson, over episodes)", "",
               "| model | cell | episodes | first try correct | correct within 3 | first try, frozen rule F | mean attempts |", "|---|---|---|---|---|---|---|"]
        for m in models:
            for c in D.CELLS:
                es = by.get((m, c, sub), [])
                if not es:
                    continue
                n = len(es)
                T[f"{sub}|{m}|{c}"] = {"n": n, "t1": sum(x["t1"] for x in es), "t3": sum(x["t3"] for x in es)}
                Lx.append(f"| {SHORT[m]} | {c} | {n} | {fmtp(sum(x['t1'] for x in es), n)} | {fmtp(sum(x['t3'] for x in es), n)} | "
                          f"{fmtp(sum(x['cF'] == 'correct' for x in es), n)} | {sum(x['n'] for x in es) / n:.2f} |")
        Lx += ["", f"## {sub}: how the episodes ended (class of the last attempt; wrong = ran, answer or state differs, never repaired)", "",
               "| model | cell | " + " | ".join(CLASSES) + " |", "|---|---|" + "---|" * len(CLASSES)]
        for m in models:
            for c in D.CELLS:
                es = by.get((m, c, sub), [])
                if es:
                    cnt = collections.Counter(x["final"] for x in es)
                    Lx.append(f"| {SHORT[m]} | {c} | " + " | ".join(str(cnt.get(k, 0)) for k in CLASSES) + " |")
        Lx += ["", f"## {sub}: first attempt, what failed (syntax refused 0A000, syntax 42601, other runtime, wrong, prose or extraction)", "",
               "| model | cell | 0A000 | 42601 or parse error | other runtime | wrong | not_a_query (prose, extraction) | failed_generation | prose around the statement |", "|---|---|---|---|---|---|---|---|---|"]
        for m in models:
            for c in D.CELLS:
                es = by.get((m, c, sub), [])
                if not es:
                    continue
                r1 = [x["rs"][0] for x in es]
                n = len(r1)
                a0 = sum(1 for r in r1 if r["class"] == "refused")
                s4 = sum(1 for r in r1 if r["class"] == "syntax_error")
                rt = sum(1 for r in r1 if r["class"] in ("runtime_error", "timeout", "engine_killed"))
                wr = sum(1 for r in r1 if r["class"] == "wrong")
                nq = sum(1 for r in r1 if r["class"] == "not_a_query")
                fg = sum(1 for r in r1 if r["class"] == "failed_generation")
                wp = sum(1 for r in r1 if r["prose_wrap"])
                Lx.append(f"| {SHORT[m]} | {c} | {a0} | {s4} | {rt} | {wr} | {nq} | {fg} | {wp} of {n} |")
    g4p = P(a.run, "gold4.json")
    g4 = jload(g4p)["verdict"] if os.path.exists(g4p) else {}
    Lx += ["", "## Sensitivity: only the questions whose gold runs on this jar in the cell's language (the gold check of the run)", "",
           "| sub-run | model | cell | questions with a running gold | first try correct | correct within 3 |", "|---|---|---|---|---|---|"]
    for sub in SUBRUNS:
        for m in models:
            for c in D.CELLS:
                okq = {q for q, s in g4.get("pg" if c in D.PG_CELLS else c, {}).items() if s == "ok"}
                es = [x for x in by.get((m, c, sub), []) if x["qid"] in okq]
                if es:
                    Lx.append(f"| {sub} | {SHORT[m]} | {c} | {len({x['qid'] for x in es})} | {fmtp(sum(x['t1'] for x in es), len(es))} | {fmtp(sum(x['t3'] for x in es), len(es))} |")
    Lx += ["", "## Documentation ablation (pg arm): difference of cheat sheet variants against the baseline, per model, paired by question",
           "", "| sub-run | model | metric | variant | variant vs pg0 (mean per-question difference, 95% bootstrap over questions) |", "|---|---|---|---|---|"]
    for sub in SUBRUNS:
        for m in models:
            for metric in ("t1", "t3"):
                base = [(x["qid"], float(x[metric])) for x in by.get((m, "pg0", sub), [])]
                for v in ("pg1", "pg2"):
                    var = [(x["qid"], float(x[metric])) for x in by.get((m, v, sub), [])]
                    d = cluster_diff(var, base) if base and var else None
                    if d:
                        Lx.append(f"| {sub} | {SHORT[m]} | {'first try' if metric == 't1' else 'within 3'} | {v} | {100 * d[0]:+.1f} points [{100 * d[1]:+.1f}, {100 * d[2]:+.1f}] |")
    Lx += ["", "## Failed attempts of the pg cells: what the prototype refused or errored on (first attempts; message stem, count, how many ran on PostgreSQL 18 and were correct there)", "",
           "| class | SQLSTATE | message stem | attempts | correct on PostgreSQL 18 |", "|---|---|---|---|---|"]
    stems = collections.defaultdict(lambda: [0, 0])
    for (m, c, s), es in by.items():
        if c in D.PG_CELLS:
            for x in es:
                r = x["rs"][0]
                if r["class"] in ("refused", "syntax_error", "runtime_error"):
                    key = (r["class"], r["sqlstate"] or "none", A3.stem(r["error"]))
                    stems[key][0] += 1
                    stems[key][1] += bool(r["pg18_correct"])
    for (cl, ss, sm), (n, c18) in sorted(stems.items(), key=lambda kv: -kv[1][0])[:25]:
        Lx.append(f"| {cl} | {ss} | {sm} | {n} | {c18} |")
    led = L.Ledger(ledger_path(a.run))
    Lx += ["", "## Cost (ledger, batch prices) and cost per correct episode", "", "| model | USD | episodes | correct within 3 | USD per correct episode |", "|---|---|---|---|---|"]
    for m in models:
        usd = led.spent(f"phase4/*/{m}/*")
        n = sum(len(v) for k, v in by.items() if k[0] == m)
        c3 = sum(sum(x["t3"] for x in v) for k, v in by.items() if k[0] == m)
        Lx.append(f"| {SHORT[m]} | {usd:.3f} | {n} | {c3} | {usd / c3 if c3 else float('nan'):.4f} |")
    Lx += ["", "## Reading rule (pre-registered)", "", "Two cells differ when their Wilson intervals are disjoint; overlapping intervals are reported as not distinguishable. "
           "A doc-variant difference is reported when its bootstrap interval excludes 0.", ""]
    open(P(a.run, "table.md"), "w").write("\n".join(Lx) + "\n")
    L.jdump(T, P(a.run, "table.json"))
    print("\n".join(Lx))


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("prepare", "ctx", "goldcheck4", "build", "estimate", "canary", "caps", "plan", "submit", "wait", "chain", "score", "fake", "dryrun", "table", "opus_gate"):
        p = sub.add_parser(name)
        p.add_argument("--run", required=True)
        p.add_argument("--jars")
        p.add_argument("--from-run")
        p.add_argument("--syntax-doc")
        p.add_argument("--head", default="")
        p.add_argument("--samples", default="haiku=10,sonnet=10,opus=5")
        p.add_argument("--subrun")
        p.add_argument("--model")
        p.add_argument("--round", type=int)
        p.add_argument("--max-sample", type=int, default=None)
        p.add_argument("--pgport", type=int, default=55433)
        p.add_argument("--cpus", default="12,13")
        p.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    fn = {"prepare": cmd_prepare, "ctx": cmd_ctx, "goldcheck4": cmd_goldcheck4, "build": cmd_build, "estimate": cmd_estimate, "canary": cmd_canary, "caps": cmd_caps, "plan": cmd_plan, "submit": cmd_submit,
          "wait": cmd_wait, "chain": cmd_chain, "score": cmd_score, "fake": cmd_fake, "dryrun": cmd_dryrun, "table": cmd_table,
          "opus_gate": cmd_opus_gate}[a.cmd]
    fn(a)


if __name__ == "__main__":
    main()
