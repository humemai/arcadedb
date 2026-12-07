"""Phase 3 of the PostgreSQL-dialect LLM arm: WRITE tasks and advanced constructs. Rules: PREREG-phase3.md of this directory.
Phases 1 and 2 (pgarm.py, unchanged) asked 40 read questions; this phase asks 40 tasks whose answer is the table state afterwards.

  pgarm3.py base      --run DIR --jars JARDIR                 load the sf1 graph and the memory store into the prototype, write ddl.sql and dump.json
  pgarm3.py goldcheck --run DIR --jars JARDIR [--pgport N]    every gold on PostgreSQL 18 (the reference), the prototype and DuckDB; ref.json
  pgarm3.py build     --run DIR                               requests.jsonl + manifest.json (no API)
  pgarm3.py estimate  --run DIR
  pgarm3.py fake      --run DIR                               canned generations at no cost (dry run of the scoring only)
  pgarm3.py submit|collect|wait --run DIR --model M           ONE batch per model, guarded by the phase 3 cap (6 USD) and the ledger
  pgarm3.py score     --run DIR --jars JARDIR [--pgport N]    run every generation: pg arm on the prototype (and on PostgreSQL 18 as a
                                                              diagnostic), control arm on DuckDB; scored.jsonl
  pgarm3.py table     --run DIR                               table.md / table.json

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
import time

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
VENDOR = os.path.join(HERE, "vendor")
sys.path.insert(0, HERE)
sys.path.insert(0, VENDOR)
import resultcmp  # noqa: E402
import seed3  # noqa: E402
import pgarm as A  # noqa: E402  (phases 1 and 2, unchanged: prices, request parameters, ledger helpers)

MODELS, SAMPLES, PARAMS, PRICE, BATCH_FACTOR = A.MODELS, A.SAMPLES, A.PARAMS, A.PRICE, A.BATCH_FACTOR
PHASE = os.environ.get("PGARM3_PHASE", "3")  # "3b": the pg arm only, on a head whose catalog reports the identity columns
ARMS = ("pg", "sql_control") if PHASE == "3" else ("pg",)
PHASE_NAME = "phase" + PHASE
PHASE_CAP = float(os.environ.get("PGARM3_CAP_USD", "6" if PHASE == "3" else "3"))  # the cap of this phase
STUDY_CAP = float(os.environ.get("PGARM3_STUDY_CAP_USD", "25" if PHASE == "3" else "175"))  # the working cap of the whole arm
IDENTITY = PHASE == "3b"
P3_SCORED = os.environ.get("PHASE3_SCORED", os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase3-cc8179ab49/scored.jsonl"))
PESSIMISTIC_OUT = 4000  # output tokens per request assumed by the guard (3000 in phases 1 and 2; transactions are longer)
CLASSES = ["correct", "wrong_state", "refused", "syntax_error", "runtime_error", "timeout", "not_a_query", "failed_generation",
           "engine_killed"]
CONSTRUCTS = ["upsert", "update_delete", "edge", "insert_select", "window_latest", "window_running", "dedup", "transaction",
              "join_aggregate"]
TOL = {"float_abs": 0.01, "float_rel": 1.0e-6}
MEM_RB = {"pg": ['SELECT id, agent, kind, content, importance, created, subject FROM "Memory"',
                 'SELECT id, agent, kind, content, importance, created, subject FROM "MemoryArchive"'],
          "sql": ["SELECT id, agent, kind, content, importance, created, subject FROM Memory",
                  "SELECT id, agent, kind, content, importance, created, subject FROM MemoryArchive"]}
PROTO_CPUS = "4,5"  # not 12-15 (other agents build there, coordinator message of 2026-11-24)
FEATURES = [  # what a generation contains (a lexical read of its text, secondary evidence next to the engine's own refusal message)
    ("on_conflict_do_update", r"on\s+conflict[^;]*do\s+update"), ("on_conflict_do_nothing", r"on\s+conflict[^;]*do\s+nothing"),
    ("insert_select", r"insert\s+into[^;]*?\bselect\b"), ("window_over", r"\bover\s*\("), ("row_number", r"\brow_number\s*\("),
    ("rank_dense_rank", r"\b(dense_)?rank\s*\("), ("lag_lead", r"\b(lag|lead)\s*\("), ("sum_over", r"\bsum\s*\([^)]*\)\s*over"),
    ("cte_with", r"(^|;)\s*with\b"), ("merge_into", r"\bmerge\s+into\b"), ("distinct_on", r"distinct\s+on\b"),
    ("returning", r"\breturning\b"), ("update_from", r"\bupdate\b[^;]*?\bset\b[^;]*?\bfrom\b"), ("delete_using", r"delete\s+from[^;]*?\busing\b"),
    ("exists_subquery", r"\bexists\s*\("), ("in_subquery", r"\bin\s*\(\s*select\b"), ("scalar_subquery_in_set_or_values", r"=\s*\(\s*select\b"),
    ("begin_commit", r"\b(begin|start\s+transaction)\b"), ("rollback", r"\brollback\b"), ("create_temp_table", r"create\s+(temp|temporary)\s+table"),
    ("cast_or_double_colon", r"::|\bcast\s*\("), ("least_greatest", r"\b(least|greatest)\s*\("), ("coalesce", r"\bcoalesce\s*\("),
    ("concat_bars", r"\|\|"), ("lateral", r"\blateral\b"), ("cross_join_or_comma_from", r"\bcross\s+join\b"), ("full_or_right_join", r"\b(full|right)\s+(outer\s+)?join\b"),
    ("ctid", r"\bctid\b"), ("not_in_subquery", r"\bnot\s+in\s*\(\s*select\b"), ("limit_in_delete_or_update_subquery", r"\bwhere\b[^;]*\(\s*select[^;]*\blimit\b"),
]


def jdump(obj, path):
    A.jdump(obj, path)


def load_questions():
    return yaml.safe_load(open(os.path.join(HERE, "p3_questions.yaml")))["questions"]


def stmts_of(q, arm):
    return list(q["pg" if arm == "pg" else "sql"])


def readbacks_of(q, arm):
    k = "pg" if arm == "pg" else "sql"
    return list(MEM_RB[k]) if q["rb"] == "mem" else list(q["rb_" + k])


def frozen_files():
    return {"p3_questions.yaml": os.path.join(HERE, "p3_questions.yaml"), "prompts/pg3.txt": os.path.join(HERE, "prompts", "pg3.txt"),
            "prompts/sql3.txt": os.path.join(HERE, "prompts", "sql3.txt"), "seed3.py": os.path.join(HERE, "seed3.py")}


def uv(*extra):
    return ["uv", "run", "--no-project", "--python", "3.13", *extra]


def refs_cmd(script, *args):
    return uv("--with", "pyyaml", "--with", "anthropic", "--with", "duckdb==1.5.6", "--with", "psycopg[binary]", "python", script, *args)


# ---------------------------------------------------------------- the engine side: base database and job runs
def run_proto(jobs, jars, run, tag, timeout=60, max_restarts=8):
    """Run jobs on the prototype; a JVM that dies or times out mid-run records the job in flight and the rest go on in a new JVM."""
    work = os.path.join(run, "work")
    os.makedirs(work, exist_ok=True)
    results, remaining, header, restarts = {}, list(jobs), None, 0
    while remaining:
        att = f"{tag}-a{restarts}"
        jf, of, pf = (os.path.join(work, f"{att}.{x}") for x in ("jobs.json", "out.json", "part.jsonl"))
        jdump({"jobs": remaining}, jf)
        r = subprocess.run(uv("--with", "jpype1==1.6.0", "--with", "pyyaml", "python", os.path.join(HERE, "pgengine3.py"), "--jars", jars,
                              "--data", "~/bench-data/ldbc/sf1", "--base-dir", os.path.join(run, "basedb"), "--ddl-out",
                              os.path.join(run, "ddl.sql"), "--reuse-base", "--jobs", jf, "--out", of, "--partial", pf, "--timeout",
                              str(timeout), "--cpus", PROTO_CPUS), stdout=open(os.path.join(work, att + ".log"), "w"),
                           stderr=subprocess.STDOUT, cwd=work)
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
            sys.exit(f"the engine died before it loaded ({att}); see work/{att}.log")
        restarts += 1
        if restarts > max_restarts:
            sys.exit("too many engine restarts")
        dead = remaining.pop(0)
        results[dead["key"]] = {"key": dead["key"], "status": "engine_killed", "failed_index": 0, "sqlstate": None, "exc_class": None,
                                "error": f"engine exited with {r.returncode} while this job ran", "n_statements": len(dead["statements"]),
                                "readbacks": None, "ms": 0}
    return results, header, restarts


def cmd_base(a):
    os.makedirs(a.run, exist_ok=True)
    r = subprocess.run(uv("--with", "jpype1==1.6.0", "--with", "pyyaml", "python", os.path.join(HERE, "pgengine3.py"), "--jars", a.jars,
                          "--data", "~/bench-data/ldbc/sf1", "--base-dir", os.path.join(a.run, "basedb"), "--ddl-out",
                          os.path.join(a.run, "ddl.sql"), "--dump", os.path.join(a.run, "dump.json"), "--cpus", PROTO_CPUS, *(["--identity-ddl"] if IDENTITY else [])),
                       stdout=open(os.path.join(a.run, "base.log"), "w"), stderr=subprocess.STDOUT, cwd=a.run)
    if r.returncode != 0 or not os.path.exists(os.path.join(a.run, "dump.json")):
        sys.exit(f"base failed; see {a.run}/base.log")
    txt = open(os.path.join(a.run, "base.log")).read()
    head = json.loads(txt[txt.rfind('{"engine"'):].strip().split("\n")[0])  # the header line follows a log line that has no newline
    jdump(head, os.path.join(a.run, "base_header.json"))
    ddl = open(os.path.join(a.run, "ddl.sql")).read()
    p2 = open(os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase2/ddl.sql")).read()
    blocks = lambda s: dict(re.findall(r'CREATE TABLE ("?\w+"?) \((.*?)\n\);', s, re.S))  # noqa: E731
    b3, b2 = blocks(ddl), blocks(p2)
    same = {t: b3.get(t) == b2[t] for t in b2}
    print(json.dumps(head))
    print("graph tables identical to the phase 2 DDL:", all(same.values()), "; tables of phase 3 only:", sorted(set(b3) - set(b2)))
    jdump({"graph_tables_identical_to_phase2": all(same.values()), "per_table": same, "new_tables": sorted(set(b3) - set(b2))},
          os.path.join(a.run, "ddl_vs_phase2.json"))


# ---------------------------------------------------------------- gold check and reference
def state_equal(ref, got):
    if got is None or ref is None or len(ref) != len(got):
        return False
    return all(resultcmp.rows_equal(r, g, False, TOL["float_abs"], TOL["float_rel"]) for r, g in zip(ref, got))


def cmd_goldcheck(a):
    import refs3
    qs = load_questions()
    out = os.path.join(a.run, "goldcheck")
    os.makedirs(out, exist_ok=True)
    ddl = open(os.path.join(a.run, "ddl.sql")).read()
    dump = json.load(open(os.path.join(a.run, "dump.json")))
    pg = refs3.PgRef(a.pgport)
    counts = pg.load(ddl, dump, IDENTITY)
    import ldbc_subset
    data = ldbc_subset.load(os.path.expanduser("~/bench-data/ldbc/sf1"), 0)
    duck = refs3.DuckRef(data, os.path.join(out, "base.duckdb"), os.path.join(out, "duckwork"))
    jobs = {"pg": [], "sql": []}
    for q in qs:
        for kind, st in (("gold", None), ("seed", [])):
            for arm in ("pg", "sql"):
                jobs[arm].append({"key": f"{kind}::{q['id']}::{arm}", "statements": stmts_of(q, arm) if kind == "gold" else [],
                                  "readbacks": readbacks_of(q, arm)})
    ref, verdict, duckv, detail, problems = {}, {}, {}, {}, []
    probes = {}
    if IDENTITY:  # the facts the schema text states: a supplied record id is 428C9, DEFAULT is accepted, on the prototype and on PostgreSQL 18
        jobs["pg"] += [
            {"key": "probe::supplied", "statements": ["INSERT INTO \"Memory\" (rid, id, agent) VALUES ('x', 990001, 'probe')"], "readbacks": []},
            {"key": "probe::default", "statements": ["INSERT INTO \"Memory\" (rid, id, agent) VALUES (DEFAULT, 990002, 'probe')"],
             "readbacks": ["SELECT count(*) FROM \"Memory\" WHERE agent = 'probe'"]},
            {"key": "probe::edge", "statements": ["INSERT INTO \"KNOWS\" (id, source_id, target_id) SELECT 'x', a.rid, b.rid FROM \"Person\" a, \"Person\" b WHERE a.id = 65 AND b.id = 933"],
             "readbacks": []}]
        if "GENERATED ALWAYS AS IDENTITY" not in ddl:
            problems.append("the schema text has no GENERATED ALWAYS AS IDENTITY column: the head lacks the identity flags")
    r18 = {j["key"]: pg.run(j) for j in jobs["pg"]}
    rd = {j["key"]: duck.run(j) for j in jobs["sql"]}
    rp, header, restarts = run_proto([dict(j) for j in jobs["pg"]], a.jars, a.run, "gold")
    for k, want in (("probe::supplied", ("runtime", "428C9")), ("probe::default", ("ok", None)), ("probe::edge", ("runtime", "428C9"))):
        if IDENTITY:
            probes[k] = {"prototype": [rp[k]["status"], rp[k]["sqlstate"], rp[k]["readbacks"]], "pg18": [r18[k]["status"], r18[k]["sqlstate"], r18[k]["readbacks"]]}
            for who, x in (("prototype", rp[k]), ("PostgreSQL 18", r18[k])):
                if (x["status"], x["sqlstate"]) != want or (k == "probe::default" and x["readbacks"] != [[[1]]]):
                    problems.append(f"identity probe {k} on {who}: {x['status']} {x['sqlstate']} {x['error']}, expected {want}")
    for q in qs:
        qid = q["id"]
        g18, s18 = r18[f"gold::{qid}::pg"], r18[f"seed::{qid}::pg"]
        gd, sd = rd[f"gold::{qid}::sql"], rd[f"seed::{qid}::sql"]
        gp, sp = rp[f"gold::{qid}::pg"], rp[f"seed::{qid}::pg"]
        if g18["status"] != "ok" or s18["status"] != "ok":
            problems.append(f"{qid}: PostgreSQL 18 did not run the gold or the seed read-back: {g18['error'] or s18['error']}")
            continue
        changed = not state_equal(s18["readbacks"], g18["readbacks"])
        if q.get("unchanged"):
            if changed:
                problems.append(f"{qid}: marked unchanged but the reference state differs from the seed")
        elif not changed:
            problems.append(f"{qid}: the gold does not change the read-back state (a vacuous task)")
        ref[qid] = {"readbacks": g18["readbacks"], "seed": s18["readbacks"], "changed": changed, "rows": [len(x) for x in g18["readbacks"]]}
        if gd["status"] != "ok" or not state_equal(g18["readbacks"], gd["readbacks"]):
            problems.append(f"{qid}: DuckDB gold is {gd['status']} or differs from PostgreSQL 18: {gd['error']}")
        duckv[qid] = "ok" if gd["status"] == "ok" and state_equal(g18["readbacks"], gd["readbacks"]) else gd["status"]
        if not state_equal(s18["readbacks"], sd["readbacks"]):
            problems.append(f"{qid}: DuckDB seed read-back differs from PostgreSQL 18")
        if sp["status"] != "ok" or not state_equal(s18["readbacks"], sp["readbacks"]):
            problems.append(f"{qid}: PROTOTYPE seed read-back is {sp['status']} or differs from PostgreSQL 18 (an instrument error): {sp['error']}")
        verdict[qid] = ("ok" if state_equal(g18["readbacks"], gp["readbacks"]) else "wrong") if gp["status"] == "ok" else gp["status"]
        detail[qid] = {"status": gp["status"], "sqlstate": gp["sqlstate"], "failed_index": gp["failed_index"], "error": (gp["error"] or "")[:300]}
    jdump(ref, os.path.join(out, "ref.json"))
    jdump(verdict, os.path.join(out, "gold_check.json"))
    jdump(duckv, os.path.join(out, "duck_check.json"))
    jdump({"engine": header["engine"], "ddl_sha256": header["ddl_sha256"], "pg_version": pg.version(), "duck_version": duck.version,
           "pg_counts": counts, "identity": IDENTITY, "probes": probes, "restarts": restarts, "verdict": verdict, "detail": detail, "problems": problems},
          os.path.join(out, "gold_check_detail.json"))
    print("PostgreSQL:", pg.version(), "|", duck.version)
    print("prototype gold check:", dict(collections.Counter(verdict.values())))
    for k, v in verdict.items():
        if v != "ok":
            print(" ", k, v, detail[k]["sqlstate"], detail[k]["error"][:140])
    if problems:
        print("PROBLEMS (instrument or gold errors, fix before any model call):")
        for p in problems:
            print("  ", p)
        sys.exit(1)
    print("gold check clean: references exist for", len(ref), "tasks; DuckDB equals PostgreSQL 18 for all")


# ---------------------------------------------------------------- build, estimate, ledger, API
def ldbc_col(ddl):
    if not re.search(r'CREATE TABLE "Person" \(.*?^  id bigint', ddl, re.S | re.M):
        sys.exit("the DDL has no `id bigint` column on Person")
    return "id"


def cmd_build(a):
    mpath = os.path.join(a.run, "manifest.json")
    if os.path.exists(mpath):
        sys.exit(f"{mpath} exists: a run directory holds one build")
    ddl = open(os.path.join(a.run, "ddl.sql")).read()
    qs = load_questions()
    tpl = {"pg": open(os.path.join(HERE, "prompts", "pg3.txt")).read(), "sql_control": open(os.path.join(HERE, "prompts", "sql3.txt")).read()}
    reqs = []
    for model in MODELS:
        for arm in ARMS:
            for q in qs:
                text = tpl[arm]
                if arm == "pg":
                    text = text.replace("{schema}", ddl).replace("{ldbc_id}", ldbc_col(ddl))
                prompt = text.replace("{question}", q["text"])
                for s in range(1, SAMPLES + 1):
                    reqs.append({"custom_id": f"r{len(reqs):04d}", "model": model, "arm": arm, "question_id": q["id"], "sample": s, "prompt": prompt})
    with open(os.path.join(a.run, "requests.jsonl"), "w") as f:
        for r in reqs:
            f.write(json.dumps(r) + "\n")
    gd = json.load(open(os.path.join(a.run, "goldcheck", "gold_check_detail.json")))
    jdump({"created_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "phase": PHASE, "models": MODELS, "arms": list(ARMS),
           "samples": SAMPLES, "params": PARAMS, "n_requests": len(reqs), "ddl_sha256": hashlib.sha256(ddl.encode()).hexdigest(),
           "engine": gd["engine"], "pg_version": gd["pg_version"], "duck_version": gd["duck_version"],
           "frozen_sha256": {k: A.sha(v) for k, v in frozen_files().items()},
           "ref_sha256": A.sha(os.path.join(a.run, "goldcheck", "ref.json")),
           "map": {r["custom_id"]: [r["model"], r["arm"], r["question_id"], r["sample"]] for r in reqs}, "batches": {}}, mpath)
    print(f"built {len(reqs)} requests in {a.run}")


def check_frozen(run):
    man = json.load(open(os.path.join(run, "manifest.json")))
    now = {k: A.sha(v) for k, v in frozen_files().items()}
    bad = [k for k, v in man["frozen_sha256"].items() if now.get(k) != v]
    if A.sha(os.path.join(run, "goldcheck", "ref.json")) != man["ref_sha256"]:
        bad.append("goldcheck/ref.json")
    if bad:
        sys.exit(f"frozen files changed since the build: {bad}. A change is a new run in a new directory.")
    return man


def cmd_estimate(a):
    reqs = [json.loads(line) for line in open(os.path.join(a.run, "requests.jsonl"))]
    obs = A.orig_usage()
    cpt = 2.0
    est = {"phase_cap_usd": PHASE_CAP, "study_cap_usd": STUDY_CAP, "chars_per_token": cpt, "pessimistic_output_tokens": PESSIMISTIC_OUT,
           "per_model": {}}
    tm = tp = 0.0
    for model in MODELS:
        rs = [r for r in reqs if r["model"] == model]
        tin = sum(len(r["prompt"]) / cpt for r in rs)
        o = obs[model]
        mean_out = sum(o) / len(o)
        pin, pout = PRICE[model]
        cost = lambda out: (tin * pin + out * len(rs) * pout) / 1e6 * BATCH_FACTOR  # noqa: E731
        est["per_model"][model] = {"requests": len(rs), "input_tokens_est": round(tin), "mean_output_tokens_observed_original": round(mean_out),
                                   "usd_at_observed_mean": round(cost(mean_out), 3), "usd_pessimistic": round(cost(PESSIMISTIC_OUT), 3)}
        tm += cost(mean_out)
        tp += cost(PESSIMISTIC_OUT)
    est["phase_usd_at_observed_mean"] = round(tm, 3)
    est["phase_usd_pessimistic"] = round(tp, 3)
    jdump(est, os.path.join(a.run, "estimate.json"))
    print(json.dumps(est, indent=1))


def phase_spent(led):
    return sum(e["usd_batch_price"] for e in led["entries"] if e["run"] == PHASE_NAME)


def guard(run, model):
    est = json.load(open(os.path.join(run, "estimate.json")))
    led = A.ledger()
    need = est["per_model"][model]["usd_pessimistic"]
    gp = os.path.join(run, "generations.jsonl")
    if model != MODELS[0] and os.path.exists(gp):  # the second batch is projected from the largest answer of the first
        mx = max((json.loads(line)["usage"]["output_tokens"] for line in open(gp) if json.loads(line)["usage"]), default=0)
        pin, pout = PRICE[model]
        tin = est["per_model"][model]["input_tokens_est"]
        need = max(need, (tin * pin + est["per_model"][model]["requests"] * max(PESSIMISTIC_OUT, mx) * pout) / 1e6 * BATCH_FACTOR)
    p3 = phase_spent(led)
    if p3 + need > PHASE_CAP:
        sys.exit(f"refuse: phase 3 spent {p3:.3f} + pessimistic {need:.3f} > phase cap {PHASE_CAP}")
    if led["spent_usd"] + need > STUDY_CAP:
        sys.exit(f"refuse: study spent {led['spent_usd']:.3f} + pessimistic {need:.3f} > study cap {STUDY_CAP}")
    return need, p3


def cmd_submit(a):
    man = check_frozen(a.run)
    if not os.path.exists(os.path.join(a.run, "estimate.json")):
        sys.exit("run `estimate` first")
    need, p3 = guard(a.run, a.model)
    if a.model in man["batches"]:
        sys.exit(f"a batch for {a.model} exists in this run: {man['batches'][a.model]}")
    reqs = [json.loads(line) for line in open(os.path.join(a.run, "requests.jsonl")) if f'"{a.model}"' in line]
    if a.dry_run:
        print(f"dry run: {len(reqs)} requests for {a.model} would be sent (guard: phase spent {p3:.3f}, pessimistic {need:.3f}, cap {PHASE_CAP}); nothing sent")
        return
    import anthropic
    from anthropic.types.message_create_params import MessageCreateParamsNonStreaming
    from anthropic.types.messages.batch_create_params import Request
    client = anthropic.Anthropic()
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
        return False
    if any(e["batch"] == bid for e in A.ledger()["entries"]):
        sys.exit(f"batch {bid} is already in the ledger: collect runs once per batch")
    cmap, tin, tout, n = man["map"], 0, 0, 0
    with open(os.path.join(a.run, "generations.jsonl"), "a") as f:
        for res in client.messages.batches.results(bid):
            model, arm, qid, sample = cmap[res.custom_id]
            rec = {"model": model, "arm": arm, "question_id": qid, "sample": sample, "query": "", "stop_reason": None, "usage": None,
                   "result_type": res.result.type, "error": None}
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
    led = A.ledger()
    led["spent_usd"] = round(led["spent_usd"] + usd, 4)
    led["entries"].append({"run": PHASE_NAME, "model": a.model, "batch": bid, "results": n, "input_tokens": tin, "output_tokens": tout,
                           "usd_batch_price": round(usd, 4)})
    led["cap_usd"] = STUDY_CAP
    jdump(led, A.LEDGER)
    print(f"{a.model}: {n} results, input {tin}, output {tout}, {usd:.4f} USD at batch prices; phase 3 total {phase_spent(led):.4f} of "
          f"{PHASE_CAP}; study total {led['spent_usd']:.4f} of {STUDY_CAP}")
    return True


def cmd_wait(a):
    """Block until the batch of the model has ended (deadline 4 h), then collect it: one background job, no polling by the caller."""
    deadline = time.time() + 4 * 3600
    while time.time() < deadline:
        try:
            if cmd_collect(a) is not False:
                return
        except SystemExit:
            raise
        except Exception as e:  # noqa: BLE001  (a flaky network: try again)
            print("retry after", type(e).__name__, str(e)[:100], flush=True)
        time.sleep(45)
    sys.exit("deadline: the batch did not end in 4 hours")


# ---------------------------------------------------------------- fake model (dry run of the scoring only)
def cmd_fake(a):
    man = check_frozen(a.run)
    qs = {q["id"]: q for q in load_questions()}
    status = json.load(open(os.path.join(a.run, "goldcheck", "gold_check.json")))
    out = os.path.join(a.run, "generations.jsonl")
    rows = []
    for cid, (model, arm, qid, sample) in man["map"].items():
        h = int(hashlib.sha256(f"{model}|{qid}|{sample}|{arm}".encode()).hexdigest(), 16)
        kind = ["gold", "gold_fenced", "noop", "syntax", "prose", "maxtok", "nodata", "gold"][h % 8]
        gold = ";\n".join(stmts_of(qs[qid], arm))
        query, stop, expect = gold, "end_turn", None
        if kind == "gold_fenced":
            query = "```sql\n" + gold + "\n```"
        elif kind == "noop":
            query = "SELECT 1"
            expect = "correct" if qs[qid].get("unchanged") else "wrong_state"
        elif kind == "syntax":
            query = "SELECT 1 FORM x"
            expect = "syntax_error"
        elif kind == "prose":
            query = "Here is the answer: " + gold
            expect = "not_a_query"
        elif kind == "maxtok":
            query, stop, expect = "", "max_tokens", "failed_generation"
        elif kind == "nodata":
            query = "DELETE FROM \"MemoryArchive\"" if arm == "pg" else "DELETE FROM MemoryArchive"
            expect = "wrong_state"
        if expect is None:  # the gold itself
            st = status.get(qid, "?") if arm == "pg" else "ok"
            expect = "correct" if st == "ok" else {"outside_subset": "refused", "syntax": "syntax_error", "runtime": "runtime_error",
                                                   "wrong": "wrong_state"}.get(st, "?")
        rows.append({"model": model, "arm": arm, "question_id": qid, "sample": sample, "query": query, "stop_reason": stop,
                     "usage": {"input_tokens": 1500, "output_tokens": 100 + h % 300}, "result_type": "succeeded", "error": None, "fake_expect": expect})
    with open(out, "w") as f:
        for r in rows:
            f.write(json.dumps(r) + "\n")
    print(f"wrote {len(rows)} fake generations")


# ---------------------------------------------------------------- scoring
def classify(rec):
    if rec["failed_generation"]:
        return "failed_generation"
    if rec["screen"]:
        return "not_a_query"
    st = rec["status"]
    if st == "ok":
        return "correct" if rec["correct"] else "wrong_state"
    return {"outside_subset": "refused", "syntax": "syntax_error", "timeout": "timeout", "engine_killed": "engine_killed"}.get(st, "runtime_error")


def cmd_score(a):
    import refs3
    man = check_frozen(a.run)
    qs = {q["id"]: q for q in load_questions()}
    ref = json.load(open(os.path.join(a.run, "goldcheck", "ref.json")))
    gens = [json.loads(line) for line in open(os.path.join(a.run, "generations.jsonl"))]
    recs, groups = [], {}
    for g in gens:
        q = qs[g["question_id"]]
        text = resultcmp.extract_query(g["query"])
        failed = A.failed_generation(g, text)
        stmts, why = ([], None) if failed else seed3.screen_script(text)
        r = {"key": f"{g['model']}::{g['arm']}::{g['question_id']}::{g['sample']}", "model": g["model"], "arm": g["arm"], "question_id": g["question_id"],
             "sample": g["sample"], "construct": q["construct"], "stop_reason": g["stop_reason"], "query": text, "statements": stmts,
             "failed_generation": failed, "screen": why, "usage": g["usage"], "fake_expect": g.get("fake_expect"), "status": None, "exec_ok": False,
             "correct": False, "sqlstate": None, "error": None, "failed_index": None, "pg18_status": None, "pg18_correct": None, "pg18_error": None}
        recs.append(r)
        if not failed and not why:
            sig = (g["arm"], g["question_id"], tuple(stmts))
            groups.setdefault(sig, []).append(r)
    pg_jobs, duck_jobs, pg18_jobs = [], [], []
    for n, ((arm, qid, stmts), rs) in enumerate(groups.items()):
        job = {"key": f"s{n}", "statements": list(stmts), "readbacks": readbacks_of(qs[qid], arm)}
        for r in rs:
            r["_sig"] = job["key"]
        (pg_jobs if arm == "pg" else duck_jobs).append(job)
        if arm == "pg":
            pg18_jobs.append(job)
    engines = {}
    res_pg, res_duck, res_18 = {}, {}, {}
    if pg_jobs:
        res_pg, header, restarts = run_proto(pg_jobs, a.jars, a.run, "score")
        gd = json.load(open(os.path.join(a.run, "goldcheck", "gold_check_detail.json")))
        if header["engine"]["engine_jar_sha256"] != gd["engine"]["engine_jar_sha256"] or header["ddl_sha256"] != man["ddl_sha256"]:
            sys.exit("scoring on a different engine jar or schema than the gold check and the prompts: not scoring")
        engines["pg"] = {"engine": header["engine"], "ddl_sha256": header["ddl_sha256"], "restarts": restarts}
        pgr = refs3.PgRef(a.pgport)
        pgr.ensure(open(os.path.join(a.run, "ddl.sql")).read(), json.load(open(os.path.join(a.run, "dump.json"))), IDENTITY)
        for j in pg18_jobs:
            res_18[j["key"]] = pgr.run(j)
        engines["pg18"] = {"version": pgr.version()}
    if duck_jobs:
        import ldbc_subset
        data = ldbc_subset.load(os.path.expanduser("~/bench-data/ldbc/sf1"), 0)
        duck = refs3.DuckRef(data, os.path.join(a.run, "work", "base.duckdb"), os.path.join(a.run, "work", "duckwork"))
        for j in duck_jobs:
            res_duck[j["key"]] = duck.run(j)
        engines["sql_control"] = {"version": duck.version}
    for r in recs:
        sig = r.pop("_sig", None)
        if sig is None:
            continue
        x = (res_pg if r["arm"] == "pg" else res_duck)[sig]
        want = ref[r["question_id"]]["readbacks"]
        r.update({"status": x["status"], "exec_ok": x["status"] == "ok", "sqlstate": x["sqlstate"], "error": x["error"], "failed_index": x["failed_index"],
                  "correct": x["status"] == "ok" and state_equal(want, x["readbacks"])})
        if r["arm"] == "pg":
            y = res_18[sig]
            r.update({"pg18_status": y["status"], "pg18_correct": y["status"] == "ok" and state_equal(want, y["readbacks"]), "pg18_error": y["error"]})
    for r in recs:
        r["class"] = classify(r)
    with open(os.path.join(a.run, "scored.jsonl"), "w") as f:
        for r in recs:
            f.write(json.dumps(r) + "\n")
    jdump({"engines": engines}, os.path.join(a.run, "engines.json"))
    mism = [r for r in recs if r["fake_expect"] and r["class"] != r["fake_expect"]]
    if any(r["fake_expect"] for r in recs):
        print(f"dry run check: {len(mism)} of {len(recs)} fake generations were classified differently from what the fake model meant")
        print("  meant -> got:", dict(collections.Counter((r["fake_expect"], r["class"]) for r in mism)))
        for r in mism[:12]:
            print("  ", r["key"], "meant", r["fake_expect"], "got", r["class"], "|", (r["error"] or "")[:110])
    print("classes:", dict(collections.Counter((r["arm"], r["class"]) for r in recs)))


# ---------------------------------------------------------------- table
def cell(rs):
    n = len(rs)
    k = sum(r["correct"] for r in rs)
    lo, hi = resultcmp.wilson(k, n)
    return {"n": n, "correct": k, "lo": lo, "hi": hi}


def fmt(c):
    return "-" if not c["n"] else f"{c['correct']}/{c['n']} = {100 * c['correct'] / c['n']:.1f}% [{100 * c['lo']:.1f}, {100 * c['hi']:.1f}]"


def stem(msg):
    m = re.split(r" \(|;| at position|\n", msg or "")[0].strip()
    return re.sub(r"\d+", "N", m)[:120]


def cmd_table(a):
    recs = [json.loads(line) for line in open(os.path.join(a.run, "scored.jsonl"))]
    gst = json.load(open(os.path.join(a.run, "goldcheck", "gold_check.json")))
    models = sorted({r["model"] for r in recs})
    pool = {arm: [r for r in recs if r["arm"] == arm] for arm in ARMS}
    L, T = [], {}
    L += ["## Correct final state (95% Wilson interval, generations)", "", "| arm | " + " | ".join(models) + " |", "|---|" + "---|" * len(models)]
    for arm in ARMS:
        row = []
        for m in models:
            c = cell([r for r in pool[arm] if r["model"] == m])
            T[f"{arm}|{m}|all"] = c
            row.append(fmt(c))
        L.append(f"| {arm} | " + " | ".join(row) + " |")
    L += ["", "## pass@3 (a task counts when any of its 3 samples is correct)", "", "| arm | " + " | ".join(models) + " |", "|---|" + "---|" * len(models)]
    for arm in ARMS:
        row = []
        for m in models:
            by = collections.defaultdict(list)
            for r in pool[arm]:
                if r["model"] == m:
                    by[r["question_id"]].append(r["correct"])
            row.append(f"{sum(any(v) for v in by.values())}/{len(by)}")
        L.append(f"| {arm} | " + " | ".join(row) + " |")
    L += ["", "## Per construct, pg arm: what the prototype did with the generations (counts)", "",
          "| model | construct | n | ran (correct + wrong_state) | correct | wrong_state | refused | syntax_error | runtime_error | other |", "|---|---|---|---|---|---|---|---|---|---|"]
    for m in models:
        for c in CONSTRUCTS + ["ALL"]:
            rs = [r for r in pool["pg"] if r["model"] == m and (c == "ALL" or r["construct"] == c)]
            k = collections.Counter(r["class"] for r in rs)
            other = sum(k[x] for x in ("timeout", "not_a_query", "failed_generation", "engine_killed"))
            L.append(f"| {m} | {c} | {len(rs)} | {k['correct'] + k['wrong_state']} | {k['correct']} | {k['wrong_state']} | {k['refused']} | {k['syntax_error']} | {k['runtime_error']} | {other} |")
    if "sql_control" in pool:
        L += ["", "## Per construct, control arm (ANSI SQL on DuckDB)", "", "| model | construct | n | correct | wrong_state | syntax_error | runtime_error | other |", "|---|---|---|---|---|---|---|---|"]
        for m in models:
            for c in CONSTRUCTS + ["ALL"]:
                rs = [r for r in pool["sql_control"] if r["model"] == m and (c == "ALL" or r["construct"] == c)]
                k = collections.Counter(r["class"] for r in rs)
                other = sum(k[x] for x in ("timeout", "not_a_query", "failed_generation", "engine_killed", "refused"))
                L.append(f"| {m} | {c} | {len(rs)} | {k['correct']} | {k['wrong_state']} | {k['syntax_error']} | {k['runtime_error']} | {other} |")
    if PHASE == "3b":
        old = [json.loads(line) for line in open(P3_SCORED)]
        old_pg, old_ctl = [r for r in old if r["arm"] == "pg"], [r for r in old if r["arm"] == "sql_control"]
        dis = lambda c0, c1: "yes" if (c0["hi"] < c1["lo"] or c1["hi"] < c0["lo"]) else "no"  # noqa: E731
        L += ["", "## Phase 3 against phase 3b, pg arm (95% Wilson interval over generations; the control arm of phase 3 stands, it was not rerun)", "",
              "| model | construct | phase 3 correct | phase 3b correct | intervals disjoint |", "|---|---|---|---|---|"]
        for m in models:
            for c in CONSTRUCTS + ["ALL"]:
                c0 = cell([r for r in old_pg if r["model"] == m and (c == "ALL" or r["construct"] == c)])
                c1 = cell([r for r in pool["pg"] if r["model"] == m and (c == "ALL" or r["construct"] == c)])
                L.append(f"| {m} | {c} | {fmt(c0)} | {fmt(c1)} | {dis(c0, c1)} |")
        L += ["", "Control arm of phase 3 (reference line, not rerun): " + "; ".join(f"{m} {fmt(cell([r for r in old_ctl if r['model'] == m]))}" for m in models), "",
              "## Classes of the pg arm, phase 3 against phase 3b (generations)", "", "| model | phase | " + " | ".join(CLASSES) + " |", "|---|---|" + "---|" * len(CLASSES)]
        for m in models:
            for name, rs in (("3", old_pg), ("3b", pool["pg"])):
                k = collections.Counter(r["class"] for r in rs if r["model"] == m)
                L.append(f"| {m} | {name} | " + " | ".join(str(k[c]) for c in CLASSES) + " |")
    non_ok = collections.Counter((r["model"], r["class"], r["sqlstate"] or "none") for r in pool["pg"] if r["class"] in ("refused", "syntax_error", "runtime_error"))
    L += ["", "## SQLSTATE of the pg arm's failed generations (model, class, SQLSTATE: count)", "",
          json.dumps({f"{m}|{c}|{s}": n for (m, c, s), n in sorted(non_ok.items())}), ""]
    ref = collections.defaultdict(lambda: [0, 0, 0, set()])
    for r in pool["pg"]:
        if r["class"] == "refused":
            e = ref[stem(r["error"])]
            e[0] += 1
            e[1] += bool(r["pg18_correct"])
            e[2] += 1 if r["pg18_status"] == "ok" else 0
            e[3].add(r["question_id"])
    L += ["## Refused by the prototype (0A000), ranked by count: the engine's own message", "",
          "| message stem | generations | of them correct on PostgreSQL 18 | ran on PostgreSQL 18 | tasks |", "|---|---|---|---|---|"]
    for k, (n, c18, ran18, tasks) in sorted(ref.items(), key=lambda kv: -kv[1][0]):
        L.append(f"| {k} | {n} | {c18} | {ran18} | {', '.join(sorted(tasks))} |")
    L += ["", "## What the pg-arm generations contain (a lexical read; outcome of the generations that contain it)", "",
          "| feature | generations | correct | wrong_state | refused | syntax_error | runtime_error |", "|---|---|---|---|---|---|---|"]
    for name, rx in FEATURES:
        hit = [r for r in pool["pg"] if r["query"] and re.search(rx, r["query"], re.I | re.S)]
        if hit:
            k = collections.Counter(r["class"] for r in hit)
            L.append(f"| {name} | {len(hit)} | {k['correct']} | {k['wrong_state']} | {k['refused']} | {k['syntax_error']} | {k['runtime_error']} |")
    wr = [r for r in pool["pg"] if r["class"] == "wrong_state"]
    L += ["", f"## Wrong states of the pg arm: {len(wr)}; of them the same statement gives the reference state on PostgreSQL 18 (an engine difference): "
          f"{sum(bool(r['pg18_correct']) for r in wr)}", ""]
    for r in wr[:30]:
        L.append(f"- {r['key']}: PostgreSQL 18 correct = {r['pg18_correct']}")
    ok_q = {q for q, s in gst.items() if s == "ok"}
    L += ["", f"## Sensitivity: only the {len(ok_q)} tasks whose gold runs on this prototype", "", "| arm | " + " | ".join(models) + " |", "|---|" + "---|" * len(models)]
    for arm in ARMS:
        L.append(f"| {arm} | " + " | ".join(fmt(cell([r for r in pool[arm] if r["model"] == m and r["question_id"] in ok_q])) for m in models) + " |")
    L += ["", "## Reading rule (pre-registered)", "", "Two arms differ when their Wilson intervals are disjoint; overlapping intervals are reported as not distinguishable.", ""]
    open(os.path.join(a.run, "table.md"), "w").write("\n".join(L) + "\n")
    jdump(T, os.path.join(a.run, "table.json"))
    print("\n".join(L))


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("base", "goldcheck", "build", "estimate", "fake", "submit", "collect", "wait", "score", "table"):
        p = sub.add_parser(name)
        p.add_argument("--run")
        p.add_argument("--jars")
        p.add_argument("--model")
        p.add_argument("--pgport", type=int, default=55443)
        p.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    {"base": cmd_base, "goldcheck": cmd_goldcheck, "build": cmd_build, "estimate": cmd_estimate, "fake": cmd_fake, "submit": cmd_submit,
     "collect": cmd_collect, "wait": cmd_wait, "score": cmd_score, "table": cmd_table}[a.cmd](a)


if __name__ == "__main__":
    main()
