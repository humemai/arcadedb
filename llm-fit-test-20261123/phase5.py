"""Phase 5 of the PostgreSQL LLM arm: an AGENTIC long-term-memory benchmark. Rules: PREREG-phase5.md (frozen before any model call).
A tool-use agent works over one to three sessions on one memory store with ONE database tool; the arm is the language the tool speaks
(pg = the postgresql language of the prototype, sql = ArcadeDB native SQL, cypher = openCypher, duck = the DuckDB control).

  phase5.py base     --run DIR --jars JARDIR      build the base store, the catalogs, the engine record
  phase5.py goldcheck --run DIR                   the gold operations of every task, rendered per arm, run on a fresh store: state equals the reference
  phase5.py dry      --run DIR [--tasks ..]       the WHOLE harness against a stub model (httpx mock transport under the real SDK client), no network
  phase5.py estimate --run DIR                    cost estimate per model and arm from the dry run; writes estimate.json and the caps in ledger5.json
  phase5.py run      --run DIR --model M --arm A [--dry-run]   one cell (28 tasks x 3 runs), guarded by the ledger; needs ANTHROPIC_API_KEY
  phase5.py opus-check --run DIR                  the stop rule for claude-opus-5-5 (reads the ledger and the measured runs)
  phase5.py table    --run DIR [--file runs.jsonl]

The API key is read by anthropic.Anthropic() from ANTHROPIC_API_KEY only; nothing here prints, logs or writes it.
"""
import argparse
import collections
import concurrent.futures
import hashlib
import json
import math
import os
import random
import re
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import phase5_engine as E  # noqa: E402
import phase5_store as S  # noqa: E402
import phase5_tasks as T  # noqa: E402

MODELS = ["claude-haiku-5-5", "claude-sonnet-5-5", "claude-opus-5-5"]  # the order of the runs; Opus last and droppable
ARMS = E.ARMS
# USD per million tokens: input, output, cache read, cache write (5 minute). Standard (not batch) prices: the loop is sequential.
# Source: the claude-api skill model table of 2026-11-03 and its prompt-caching economics (reads 0.1x Haiku, 0.05x Sonnet 5.5 and Opus 5.5;
# writes 1.25x). Haiku 5.5 prices hold for prompts up to 100K tokens; a prompt here is under 20K.
PRICE = {"claude-haiku-5-5": dict(inp=0.10, out=0.50, read=0.01, write=0.125),
         "claude-sonnet-5-5": dict(inp=2.00, out=10.00, read=0.10, write=2.50),
         "claude-opus-5-5": dict(inp=4.00, out=20.00, read=0.20, write=5.00)}
RUNS, BUDGET, MAX_TOKENS, EFFORT = 3, 12, 8000, "medium"
PHASE_CAP, STUDY_CAP, OPUS_MARGIN, OVERRUN = 85.0, 175.0, 1.25, 1.25
RUN_CAP_USD = 1.5  # one task run that costs more than this is stopped (a loop gone wrong)
SCEN = {"A": dict(m=1.0, T=150), "B": dict(m=2.0, T=500), "C": dict(m=3.0, T=1200)}  # calls multiplier over the stub, output tokens per turn
RESULT_ALLOW = 300  # tokens added to the history per call besides what the stub measured
LEDGER5 = os.environ.get("PGARM5_LEDGER", os.path.join(HERE, "ledger5.json"))
LEDGER_STUDY = os.path.join(HERE, "ledger.json")
LOCK = threading.Lock()


class HarnessError(Exception):
    pass


def jdump(obj, path):
    with open(path + ".new", "w") as f:
        json.dump(obj, f, indent=1, default=str)
    os.replace(path + ".new", path)


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def wilson(k, n, z=1.959964):
    if n == 0:
        return (0.0, 0.0)
    p = k / n
    d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d
    h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return (max(0.0, c - h), min(1.0, c + h))


def pct(k, n):
    lo, hi = wilson(k, n)
    return f"{k}/{n} = {100 * k / n:.1f}% [{100 * lo:.1f}, {100 * hi:.1f}]" if n else "0/0"


def usd_of(model, u):
    p = PRICE[model]
    return (u["in"] * p["inp"] + u["write"] * p["write"] + u["read"] * p["read"] + u["out"] * p["out"]) / 1e6


# ---------------------------------------------------------------- the frozen prompt pieces
def frozen_files():
    names = ["phase5_store.py", "phase5_tasks.py", "phase5_engine.py", "phase5.py", "prompts/p5_system.txt", "prompts/p5_tool.json",
             "prompts/p5_language.json"]
    return {n: os.path.join(HERE, n) for n in names}


def system_text(arm, ctx):
    lang = json.load(open(os.path.join(HERE, "prompts", "p5_language.json")))[arm]
    tpl = open(os.path.join(HERE, "prompts", "p5_system.txt")).read()
    return tpl.replace("{language}", lang).replace("{catalog}", ctx["catalogs"][arm]).replace("{budget}", str(BUDGET))


def tool_def(arm):
    lang = json.load(open(os.path.join(HERE, "prompts", "p5_language.json")))[arm]
    t = json.load(open(os.path.join(HERE, "prompts", "p5_tool.json")))
    t["description"] = t["description"].replace("{language}", lang)
    return t


def load_ctx(run, start_jvm=True, heap="3g"):
    eng = json.load(open(os.path.join(run, "engine.json")))
    if start_jvm:
        E.start(eng["jars"], heap)
    seed, tasks = T.build_tasks()
    cats = json.load(open(os.path.join(run, "catalogs.json")))
    return {"run": run, "base_dir": os.path.join(run, "base"), "seed": seed, "tasks": tasks, "catalogs": cats, "engine": eng}


def apply_cpus(spec):
    cpus = set()
    for part in spec.split(","):
        if "-" in part:
            lo, hi = part.split("-")
            cpus.update(range(int(lo), int(hi) + 1))
        else:
            cpus.add(int(part))
    os.sched_setaffinity(0, cpus)
    os.nice(19 - os.nice(0))


# ---------------------------------------------------------------- base, gold check
def cmd_base(a):
    os.makedirs(a.run, exist_ok=True)
    seed = S.build_seed()
    base = os.path.join(a.run, "base")
    stamp, counts = E.build_base(a.jars, base, seed)
    cats, source = E.catalogs(a.jars, base, project=a.project_identity)
    cats["duck"] = E.duck_catalog()
    jdump(cats, os.path.join(a.run, "catalogs.json"))
    jdump({"jars": a.jars, "stamp": stamp, "counts": counts, "catalog_source": source,
           "catalog_sha256": {k: hashlib.sha256(v.encode()).hexdigest() for k, v in cats.items()}},
          os.path.join(a.run, "engine.json"))
    print(json.dumps({"stamp": stamp, "counts": counts}))
    for k, v in cats.items():
        print(f"--- catalog {k}\n{v}")


def resolve(stmt, eng):
    return re.sub(r"\{rid:(\w+):(\d+)\}", lambda m: eng.lookup_rid(m.group(1), int(m.group(2))), stmt)


def dialect_of(arm):
    return "pg" if arm in ("pg", "duck") else arm


def state_diff(want, got):
    out = {}
    for t in want:
        w, g = collections.Counter(map(tuple, want[t])), collections.Counter(map(tuple, got.get(t, [])))
        miss, extra = list((w - g).elements()), list((g - w).elements())
        if miss or extra:
            out[t] = {"missing": len(miss), "extra": len(extra), "missing_sample": miss[:3], "extra_sample": extra[:3]}
    return out


def cmd_goldcheck(a):
    ctx = load_ctx(a.run)
    res = {}
    for arm in ARMS:
        res[arm] = {}
        for task in ctx["tasks"]:
            eng = E.open_run(arm, ctx, os.path.join(a.run, "work", f"gold-{arm}-{task['id']}"))
            verdict = {"ok": False, "error": None, "diff": None, "statements": 0}
            try:
                for sess in task["sessions"]:
                    for stmt in S.render_session(sess["ops"], dialect_of(arm)):
                        r = eng.tool(resolve(stmt, eng))
                        verdict["statements"] += 1
                        if not r["ok"]:
                            verdict["error"] = f"{stmt[:160]} -> {r['text'][:300]}"
                            raise HarnessError
                    eng.end_session()
                got = eng.state()
                diff = state_diff(task["final_state"], got)
                verdict["diff"] = diff or None
                verdict["ok"] = not diff
            except HarnessError:
                pass
            except E.EngineTimeout as e:
                verdict["error"] = f"timeout {e}"
            finally:
                eng.close()
            res[arm][task["id"]] = verdict
        n_ok = sum(1 for v in res[arm].values() if v["ok"])
        print(f"{arm}: gold reproduces the reference state for {n_ok} of {len(ctx['tasks'])} tasks")
        for tid, v in res[arm].items():
            if not v["ok"]:
                print(f"   {tid}: {v['error'] or json.dumps(v['diff'])[:300]}")
    jdump(res, os.path.join(a.run, "goldcheck.json"))
    sys.stdout.flush()
    os._exit(0 if all(v["ok"] for r in res.values() for v in r.values()) else 1)


# ---------------------------------------------------------------- the agent loop
def block_dicts(content):
    return [b.model_dump(exclude_none=True) if hasattr(b, "model_dump") else dict(b) for b in content]


def with_marker(messages):
    """A copy of the messages with one cache breakpoint on the last block of the last message (the stored list stays marker free)."""
    msgs = list(messages)
    last = dict(msgs[-1])
    c = last["content"]
    if isinstance(c, str):
        c = [{"type": "text", "text": c, "cache_control": {"type": "ephemeral"}}]
    else:
        c = list(c)
        c[-1] = dict(c[-1], cache_control={"type": "ephemeral"})
    last["content"] = c
    msgs[-1] = last
    return msgs


def api_call(client, kwargs, sleep=20.0):
    import anthropic
    for attempt in range(5):
        try:
            return client.messages.create(**kwargs)
        except anthropic.BadRequestError as e:
            raise HarnessError(f"400 from the API: {str(e)[:300]}")
        except (anthropic.RateLimitError, anthropic.InternalServerError, anthropic.APIConnectionError, anthropic.APITimeoutError) as e:
            if attempt == 4:
                raise HarnessError(f"infrastructure error after retries: {type(e).__name__}")
            time.sleep(sleep * (attempt + 1))
        except anthropic.APIStatusError as e:
            if e.status_code in (408, 409, 529) and attempt < 4:
                time.sleep(sleep * (attempt + 1))
            else:
                raise HarnessError(f"API status {e.status_code}: {str(e)[:200]}")


def run_task(client, model, arm, task, ctx, work, system, tool, run_idx, sleep=20.0, eng=None):
    rec = {"key": f"{model}|{arm}|{task['id']}|{run_idx}", "model": model, "arm": arm, "task": task["id"], "family": task["family"], "run": run_idx,
           "n_sessions": len(task["sessions"]), "calls": [], "requests": [], "finals": [], "answers": [], "stop_reasons": [], "usd": 0.0,
           "engine_timeout": False, "harness_error": None, "state_ok": False, "state_norm_ok": False, "lenient_ok": False, "answers_ok": False, "success": False,
           "budget_exhausted": False, "diff": None}
    eng = eng or E.open_run(arm, ctx, work)
    used = 0
    try:
        for si, sess in enumerate(task["sessions"]):
            messages = [{"role": "user", "content": f"{sess['text']}\n\n(Tool calls left for this task: {BUDGET - used}.)"}]
            final = None
            while True:
                left = BUDGET - used
                kw = dict(model=model, max_tokens=MAX_TOKENS, system=[{"type": "text", "text": system, "cache_control": {"type": "ephemeral"}}],
                          tools=[tool], messages=with_marker(messages), output_config={"effort": EFFORT},
                          tool_choice={"type": "none"} if left <= 0 else {"type": "auto", "disable_parallel_tool_use": True})
                resp = api_call(client, kw, sleep)
                u = resp.usage
                q = {"in": int(u.input_tokens or 0), "read": int(getattr(u, "cache_read_input_tokens", 0) or 0),
                     "write": int(getattr(u, "cache_creation_input_tokens", 0) or 0), "out": int(u.output_tokens or 0), "session": si}
                rec["requests"].append(q)
                rec["usd"] += usd_of(model, q)
                rec["stop_reasons"].append(resp.stop_reason)
                if rec["usd"] > RUN_CAP_USD:
                    raise HarnessError(f"run cost {rec['usd']:.2f} USD passed the per-run stop {RUN_CAP_USD}")
                tus = [b for b in resp.content if b.type == "tool_use"]
                if resp.stop_reason == "tool_use" and tus:
                    messages.append({"role": "assistant", "content": resp.content})
                    results = []
                    for tu in tus:
                        stmt = tu.input.get("statement") if isinstance(tu.input, dict) else None
                        if used >= BUDGET:
                            res = E.err_result(None, "BudgetExhausted", "no tool calls are left for this task", arm)
                        elif not isinstance(stmt, str):
                            used += 1
                            res = E.err_result(None, "BadToolInput", "the tool input needs a text field `statement`", arm)
                        else:
                            used += 1
                            res = eng.tool(stmt)
                        rec["calls"].append({"session": si, "n": used, "stmt": (stmt or "")[:1500], "ok": res["ok"], "error_class": res["error_class"],
                                             "sqlstate": res["sqlstate"], "errcls": res["errcls"], "n_rows": res["n_rows"],
                                             "result_chars": len(res["text"]), "err": None if res["ok"] else res["text"][:300], "ms": res["ms"]})
                        block = {"type": "tool_result", "tool_use_id": tu.id, "content": res["text"]}
                        if not res["ok"]:
                            block["is_error"] = True
                        results.append(block)
                    if BUDGET - used <= 0:
                        results.append({"type": "text", "text": "No tool calls are left. Give your final answer now, without a tool call."})
                        rec["budget_exhausted"] = True
                    messages.append({"role": "user", "content": results})
                    continue
                final = "".join(b.text for b in resp.content if b.type == "text")
                break
            rec["finals"].append((final or "")[:2000])
            rec["answers"].append(S.parse_answer(final))
            eng.end_session()
        got = eng.state()
        diff = state_diff(task["final_state"], got)  # strict
        gold_n, got_n = S.norm_state(task["final_state"]), S.norm_state({k: [tuple(x) for x in v] for k, v in got.items()})
        diff_n = state_diff(gold_n, got_n)  # prose columns after norm_text, everything else exact: the state of the score
        rec["state_ok"] = not diff
        rec["state_norm_ok"] = not diff_n
        rec["diff"] = diff_n or None
        rec["strict_diff"] = diff or None
        rec["state_sha256"] = hashlib.sha256(json.dumps(got, sort_keys=True, default=str).encode()).hexdigest()
        if diff:
            rec["final_state"] = got
        rec["lenient_ok"] = S.lenient_of(got_n) == S.lenient_of(gold_n)
        rec["answers_ok"] = all(S.answer_ok(s["answer"], ans) for s, ans in zip(task["sessions"], rec["answers"]))
        rec["success"] = rec["state_norm_ok"] and rec["answers_ok"]
    except E.EngineTimeout as e:
        rec["engine_timeout"] = True
        rec["harness_error"] = f"engine timeout: {e}"
    finally:
        eng.close()
    rec["calls_n"] = used
    rec["error_calls"] = sum(1 for c in rec["calls"] if not c["ok"])
    return rec


# ---------------------------------------------------------------- the stub model
SYS_DISCOVERY = {"pg": 'SELECT max(id) FROM "Memory"', "duck": 'SELECT max(id) FROM "Memory"', "sql": "SELECT max(id) FROM Memory",
                 "cypher": "MATCH (m:Memory) RETURN max(m.id)"}
SYS_LISTING = {"pg": 'SELECT id, content, kind, importance, created FROM "Memory" ORDER BY id', "duck": 'SELECT id, content, kind, importance, created FROM "Memory" ORDER BY id',
               "sql": "SELECT id, content, kind, importance, created FROM Memory ORDER BY id",
               "cypher": "MATCH (m:Memory) RETURN m.id, m.content, m.kind, m.importance, m.created ORDER BY m.id"}


def answer_line(spec):
    k, v = spec
    return {"set": lambda: ", ".join(str(x) for x in v), "list": lambda: ", ".join(str(x) for x in v), "int": lambda: str(v),
            "float": lambda: f"{v:.2f}", "text": lambda: str(v)}[k]()


class Stub:
    """The scripted trace of one task run: per session one discovery call, the gold statements (chunked into calls), a listing read for a
    question, then the final message. Served through httpx.MockTransport so the real SDK client builds, sends and parses every request."""

    def __init__(self, arm, task, eng, system, tool, chunk=6, err_first=False, fail_once=False):
        self.arm, self.task, self.eng, self.chunk, self.err_first, self.fail_once = arm, task, eng, chunk, err_first, fail_once
        self.psys = (len(system) + len(json.dumps(tool))) / 2.0
        self.si, self.queue, self.prev, self.n = -1, [], 0.0, 0
        self.failed = False

    def plan(self, si):
        sess = self.task["sessions"][si]
        q = []
        if self.err_first and si == 0:
            q.append("SELEC 1")
        q.append(SYS_DISCOVERY[self.arm])
        stmts = S.render_session(sess["ops"], dialect_of(self.arm))
        for i in range(0, len(stmts), self.chunk):
            q.append("; ".join(stmts[i:i + self.chunk]))
        if sess["answer"] is not None:
            q.append(SYS_LISTING[self.arm])
        return q

    def handle(self, request):
        import httpx2 as httpx
        body = json.loads(request.content)
        if self.fail_once and not self.failed and self.n == 2:
            self.failed = True
            return httpx.Response(529, json={"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}})
        msgs = body["messages"]
        if len(msgs) == 1:
            self.si += 1
            self.queue = self.plan(self.si)
            self.prev = 0.0
        self.n += 1
        total = len(json.dumps(body)) / 2.0
        read = self.psys if self.prev == 0.0 else self.prev
        write = max(0.0, total - read)
        self.prev = total
        sess = self.task["sessions"][self.si]
        if body.get("tool_choice", {}).get("type") == "none" or not self.queue:
            text = "Done."
            if sess["answer"] is not None:
                text += f"\nANSWER: {answer_line(sess['answer'])}"
            content, stop = [{"type": "text", "text": text}], "end_turn"
            out = len(text) / 2.0
        else:
            stmt = re.sub(r"\{rid:(\w+):(\d+)\}", lambda m: self.eng.lookup_rid(m.group(1), int(m.group(2))), self.queue.pop(0))
            if self.task["id"] == "R1":  # the canary failure, scripted: the sentence is stored with a full stop (scores on the normalised state only)
                stmt = stmt.replace("Osaka flights'", "Osaka flights.'")
            content = [{"type": "tool_use", "id": f"toolu_{self.n:04d}", "name": "db", "input": {"statement": stmt}}]
            stop, out = "tool_use", len(stmt) / 2.0 + 20
        usage = {"input_tokens": 0, "output_tokens": int(out), "cache_creation_input_tokens": int(write), "cache_read_input_tokens": int(read)}
        return httpx.Response(200, json={"id": f"msg_stub{self.n}", "type": "message", "role": "assistant", "model": body["model"], "content": content,
                                         "stop_reason": stop, "stop_sequence": None, "usage": usage})


def stub_client(stub):
    import anthropic
    import httpx2 as httpx
    return anthropic.Anthropic(api_key="stub-not-a-key", http_client=httpx.Client(transport=httpx.MockTransport(stub.handle)), max_retries=2)


def cmd_dry(a):
    apply_cpus(a.cpus)
    ctx = load_ctx(a.run)
    tasks = [t for t in ctx["tasks"] if not a.tasks or t["id"] in a.tasks.split(",")]
    out_path = os.path.join(a.run, "dry.jsonl")
    open(out_path, "w").close()
    jobs = [(arm, t, i) for arm in (a.arms.split(",") if a.arms else ARMS) for i, t in enumerate(tasks)]

    def work(job):
        arm, task, idx = job
        sys_t, tool = system_text(arm, ctx), tool_def(arm)
        eng = E.open_run(arm, ctx, os.path.join(a.run, "work", f"dry-{arm}-{task['id']}"))
        chunk = 1 if task["id"] == "K3" else 6  # K3 with one statement per call runs out of the 12 calls on purpose (the forced final answer)
        stub = Stub(arm, task, eng, sys_t, tool, chunk=chunk, err_first=(idx % 4 == 0), fail_once=(idx == 5))
        try:
            rec = run_task(stub_client(stub), "claude-haiku-5-5", arm, task, ctx, "", sys_t, tool, idx, sleep=0.0, eng=eng)
        except BaseException:
            eng.close()
            raise
        rec.update({"dry": True, "psys_tokens": stub.psys})
        with LOCK:
            with open(out_path, "a") as f:
                f.write(json.dumps(rec) + "\n")
        return rec

    with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
        done = list(ex.map(work, jobs))
    summarize_dry(done)
    sys.stdout.flush()
    os._exit(0)


def summarize_dry(recs):
    by = collections.defaultdict(list)
    for r in recs:
        by[r["arm"]].append(r)
    for arm, rs in by.items():
        ok = [r for r in rs if r["success"]]
        bad = [r for r in rs if not r["success"]]
        print(f"dry {arm}: {len(ok)} of {len(rs)} scripted runs reach the gold state and answers ({sum(1 for r in rs if r['state_norm_ok'] and not r['state_ok'])} only after normalisation); calls {sum(r['calls_n'] for r in rs)}, "
              f"error calls {sum(r['error_calls'] for r in rs)}, budget exhausted {sum(1 for r in rs if r['budget_exhausted'])}")
        for r in bad:
            print(f"   not success: {r['task']} state_norm_ok={r['state_norm_ok']} answers_ok={r['answers_ok']} timeout={r['engine_timeout']} {r['harness_error'] or ''} "
                  f"{json.dumps(r['diff'])[:200] if r['diff'] else ''}")


# ---------------------------------------------------------------- estimate, ledger, guard
def load_l5():
    if os.path.exists(LEDGER5):
        return json.load(open(LEDGER5))
    study = json.load(open(LEDGER_STUDY))["spent_usd"] if os.path.exists(LEDGER_STUDY) else 0.0
    return {"phase": 5, "cap_usd": PHASE_CAP, "study_cap_usd": STUDY_CAP, "study_spent_at_creation_usd": study, "spent_usd": 0.0,
            "cell_caps": {}, "entries": []}


def scenario_cost(recs, model, scen):
    """Planning cost of one set of task runs (one run of every task given) under a scenario: the stub's request sizes, a calls multiplier m,
    T output tokens per turn, each added call adding the stub's mean growth plus RESULT_ALLOW tokens. Prefix read from cache, tail written."""
    p, tot = PRICE[model], 0.0
    for r in recs:
        sizes = [q["in"] + q["read"] + q["write"] for q in r["requests"]]
        growth = (sizes[-1] - sizes[0]) / max(1, len(sizes) - 1) if len(sizes) > 1 else 0.0
        delta = max(growth, 0.0) + RESULT_ALLOW
        calls2 = min(BUDGET, max(r["calls_n"], math.ceil(scen["m"] * r["calls_n"])))
        n_req = calls2 + r["n_sessions"]
        prev = 0.0
        for k in range(n_req):
            size = sizes[0] + k * delta
            read = r["psys_tokens"] if k == 0 else prev
            tot += (read * p["read"] + max(0.0, size - read) * p["write"] + scen["T"] * p["out"]) / 1e6
            prev = size
        assert prev < 100000, "a prompt over 100K tokens changes the Haiku price"
    return tot


def cmd_estimate(a):
    recs = [json.loads(line) for line in open(os.path.join(a.run, "dry.jsonl"))]
    est = {"scenarios": SCEN, "result_allowance_tokens": RESULT_ALLOW, "runs_per_task": RUNS, "tasks": len({r["task"] for r in recs}), "per_model": {}}
    for model in MODELS:
        pm = {"arms": {}}
        for sc, sp in SCEN.items():
            cells = {arm: round(scenario_cost([r for r in recs if r["arm"] == arm], model, sp) * RUNS, 3) for arm in ARMS}
            pm["arms"][sc] = cells
            pm["total_" + sc] = round(sum(cells.values()), 3)
        est["per_model"][model] = pm
    for sc in SCEN:
        est["haiku_sonnet_total_" + sc] = round(sum(est["per_model"][m]["total_" + sc] for m in MODELS[:2]), 3)
        est["all_total_" + sc] = round(sum(est["per_model"][m]["total_" + sc] for m in MODELS), 3)
        est["opus_share_" + sc] = round(est["per_model"][MODELS[2]]["total_" + sc] / est["all_total_" + sc], 3)
    est["dry"] = {"runs": len(recs), "success": sum(1 for r in recs if r["success"]), "mean_stub_calls": round(sum(r["calls_n"] for r in recs) / len(recs), 2),
                  "mean_stub_request_tokens_first": round(sum(r["requests"][0]["read"] + r["requests"][0]["write"] for r in recs) / len(recs)),
                  "psys_tokens": {arm: round(next(r["psys_tokens"] for r in recs if r["arm"] == arm)) for arm in ARMS}}
    jdump(est, os.path.join(a.run, "estimate.json"))
    led = load_l5()
    for model in MODELS[:2]:
        for arm in ARMS:
            led["cell_caps"][f"{model}|{arm}"] = round(est["per_model"][model]["arms"]["C"][arm], 3)  # the pessimistic scenario is the cap of the cell
    led["cell_caps"].update({f"{MODELS[2]}|{arm}": None for arm in ARMS})  # set by opus-check only
    jdump(led, LEDGER5)
    print(json.dumps(est, indent=1))


def study_spent():
    return json.load(open(LEDGER_STUDY))["spent_usd"] if os.path.exists(LEDGER_STUDY) else 0.0


def guard_cell(run, model, arm):
    led = load_l5()
    cap = led["cell_caps"].get(f"{model}|{arm}")
    est = json.load(open(os.path.join(run, "estimate.json")))
    if model == MODELS[2]:
        ok, why, _ = opus_rule(run)
        if not ok:
            raise SystemExit(f"refuse: the stop rule for {model} says DROP: {why}")
        cap = est["per_model"][model]["arms"]["C"][arm]
    if cap is None:
        raise SystemExit(f"refuse: no cap for {model}|{arm} in the ledger (run estimate first)")
    cell_spent = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{model}|{arm}")
    need = max(0.0, cap - cell_spent)
    if led["spent_usd"] + need > led["cap_usd"]:
        raise SystemExit(f"refuse: phase 5 spent {led['spent_usd']:.2f} + cell cap remainder {need:.2f} > phase cap {led['cap_usd']}")
    if study_spent() + led["spent_usd"] + need > STUDY_CAP:
        raise SystemExit(f"refuse: study spent {study_spent():.2f} + phase 5 {led['spent_usd']:.2f} + {need:.2f} > study cap {STUDY_CAP}")
    return cap, led


def ledger_add(model, arm, rec):
    with LOCK:
        led = load_l5()
        cell = f"{model}|{arm}"
        e = next((x for x in led["entries"] if x["cell"] == cell), None)
        if e is None:
            e = {"cell": cell, "runs": 0, "in": 0, "read": 0, "write": 0, "out": 0, "usd": 0.0}
            led["entries"].append(e)
        e["runs"] += 1
        for k in ("in", "read", "write", "out"):
            e[k] += sum(q[k] for q in rec["requests"])
        e["usd"] = round(e["usd"] + rec["usd"], 6)
        led["spent_usd"] = round(sum(x["usd"] for x in led["entries"]), 6)
        jdump(led, LEDGER5)
        return led


def cmd_run(a):
    ctx = load_ctx(a.run)
    if ctx["engine"].get("catalog_source", {}).get("pg") != "engine":
        raise SystemExit("refuse: the pg catalog of this run directory is a projection (or unrecorded); rerun `base` on the jar of the named head without --project-identity")
    cap, led = guard_cell(a.run, a.model, a.arm)
    tasks = [t for t in ctx["tasks"] if not a.tasks or t["id"] in a.tasks.split(",")]
    path = os.path.join(a.run, "runs.jsonl")
    have = set()
    if os.path.exists(path):
        have = {json.loads(line)["key"] for line in open(path)}
    todo = [(t, i) for i in range(1, RUNS + 1) for t in tasks if f"{a.model}|{a.arm}|{t['id']}|{i}" not in have]
    random.Random(5).shuffle(todo)
    est = json.load(open(os.path.join(a.run, "estimate.json")))
    per_run_pess = est["per_model"][a.model]["arms"]["C"][a.arm] / (len(ctx["tasks"]) * RUNS)
    print(f"cell {a.model}|{a.arm}: {len(todo)} runs to do, cell cap {cap}, phase spent {led['spent_usd']:.3f} of {led['cap_usd']}, "
          f"pessimistic per run {per_run_pess:.4f}")
    if a.dry_run:
        print("dry run of the guard: nothing sent")
        return
    import anthropic
    client = anthropic.Anthropic(max_retries=4, timeout=300.0)
    sys_t, tool = system_text(a.arm, ctx), tool_def(a.arm)
    stop = threading.Event()

    def work(job):
        task, idx = job
        if stop.is_set():
            return None
        led = load_l5()
        cell_spent = sum(e["usd"] for e in led["entries"] if e["cell"] == f"{a.model}|{a.arm}")
        if led["spent_usd"] + per_run_pess > led["cap_usd"] or cell_spent + per_run_pess > cap * OVERRUN or study_spent() + led["spent_usd"] + per_run_pess > STUDY_CAP:
            stop.set()
            return None
        try:
            rec = run_task(client, a.model, a.arm, task, ctx, os.path.join(a.run, "work", f"{a.model}-{a.arm}-{task['id']}-{idx}"), sys_t, tool, idx)
        except HarnessError as e:
            print(f"HARNESS ERROR {task['id']} run {idx}: {e}")
            stop.set()
            return None
        with LOCK:
            with open(path, "a") as f:
                f.write(json.dumps(rec) + "\n")
        ledger_add(a.model, a.arm, rec)
        print(f"{rec['key']} success={rec['success']} calls={rec['calls_n']} errors={rec['error_calls']} usd={rec['usd']:.4f}", flush=True)
        return rec

    with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
        list(ex.map(work, todo))
    print("stopped early by a cap or an error" if stop.is_set() else "cell complete")
    sys.stdout.flush()
    os._exit(1 if stop.is_set() else 0)


# ---------------------------------------------------------------- the stop rule for Opus
def cell_stats(recs):
    out = collections.defaultdict(lambda: {"runs": 0, "in": 0, "read": 0, "write": 0, "out": 0})
    for r in recs:
        c = out[(r["model"], r["arm"])]
        c["runs"] += 1
        for k in ("in", "read", "write", "out"):
            c[k] += sum(q[k] for q in r["requests"])
    return out


def opus_rule(run, path=None):
    """(allowed, reason, details). Opus runs only if Haiku and Sonnet are complete on every task and arm, no measured cell cost passes the
    estimate (scenario B) by more than 25 percent, and the ledger plus the Sonnet token counts priced at Opus prices with a 25 percent margin
    stay under the phase cap (and the study cap)."""
    path = path or os.path.join(run, "runs.jsonl")
    est = json.load(open(os.path.join(run, "estimate.json")))
    recs = [json.loads(line) for line in open(path)] if os.path.exists(path) else []
    stats = cell_stats(recs)
    ntasks = est["tasks"]
    need = ntasks * RUNS
    det = {"cells": {}}
    for model in MODELS[:2]:
        for arm in ARMS:
            c = stats.get((model, arm))
            if not c or c["runs"] < need:
                return False, f"cell {model}|{arm} is not complete ({c['runs'] if c else 0} of {need} runs)", det
            measured = usd_of(model, c)
            expected = est["per_model"][model]["arms"]["B"][arm]
            det["cells"][f"{model}|{arm}"] = {"measured_usd": round(measured, 3), "estimate_B_usd": expected, "ratio": round(measured / expected, 3)}
            if measured > OVERRUN * expected:
                return False, f"measured cost of {model}|{arm} is {measured:.2f} USD, more than 1.25 times its estimate {expected:.2f}", det
    proj = sum(usd_of(MODELS[2], c) for (m, arm), c in stats.items() if m == MODELS[1])
    led = load_l5()
    opus_spent = sum(e["usd"] for e in led["entries"] if e["cell"].startswith(MODELS[2]))
    total = led["spent_usd"] + OPUS_MARGIN * max(0.0, proj - opus_spent)  # Opus cells already run are in the ledger: not counted twice
    det.update({"opus_projected_usd_from_sonnet_tokens": round(proj, 3), "opus_spent_usd": round(opus_spent, 3), "margin": OPUS_MARGIN, "ledger_spent_usd": led["spent_usd"],
                "projected_phase_total_usd": round(total, 3), "cap_usd": led["cap_usd"]})
    if total > led["cap_usd"]:
        return False, f"ledger {led['spent_usd']:.2f} + 1.25 x projected Opus {proj:.2f} = {total:.2f} > phase cap {led['cap_usd']}", det
    if study_spent() + total > STUDY_CAP:
        return False, f"study spent {study_spent():.2f} + {total:.2f} > study cap {STUDY_CAP}", det
    return True, f"projected phase total {total:.2f} USD <= {led['cap_usd']}", det


def cmd_cell_check(a):
    """After a cell: complete, and its measured cost against its scenario B estimate. Exit 1 when the cost is more than 25 percent over."""
    est = json.load(open(os.path.join(a.run, "estimate.json")))
    path = os.path.join(a.run, "runs.jsonl")
    recs = [json.loads(line) for line in open(path)] if os.path.exists(path) else []
    rs = [r for r in recs if r["model"] == a.model and r["arm"] == a.arm]
    need = est["tasks"] * RUNS
    measured = sum(r["usd"] for r in rs)
    expected = est["per_model"][a.model]["arms"]["B"][a.arm]
    k = sum(r["success"] for r in rs)
    print(f"cell {a.model}|{a.arm}: {len(rs)} of {need} runs, success {pct(k, len(rs)) if rs else '0/0'}, measured {measured:.4f} USD, estimate B {expected:.4f} "
          f"(ratio {measured / expected:.2f}), ledger phase 5 {load_l5()['spent_usd']:.4f} of {PHASE_CAP}")
    if len(rs) < need:
        print("INCOMPLETE")
        sys.exit(1)
    if measured > OVERRUN * expected:
        print("OVER: the measured cost passes the estimate by more than 25 percent; stop and report")
        sys.exit(1)
    print("cell-check ok")


def cmd_opus_check(a):
    ok, why, det = opus_rule(a.run)
    print(json.dumps(det, indent=1))
    print(("ALLOW: " if ok else "DROP: ") + why)


# ---------------------------------------------------------------- tables
def boot_ci(per_task, n=2000, seed=11):
    """Cluster bootstrap over tasks (the runs of one task are not independent): percentile 95 interval of the success rate."""
    rng = random.Random(seed)
    tids = list(per_task)
    vals = []
    for _ in range(n):
        s = [per_task[rng.choice(tids)] for _ in tids]
        k, m = sum(x[0] for x in s), sum(x[1] for x in s)
        vals.append(k / m)
    vals.sort()
    return vals[int(0.025 * n)], vals[int(0.975 * n) - 1]


def table(recs):
    lines = []
    by = collections.defaultdict(list)
    for r in recs:
        by[(r["model"], r["arm"])].append(r)
    lines.append("| model | arm | runs | success (Wilson 95%) | task bootstrap 95% | state ok strict | state ok normalised | answers ok | lenient state ok | calls/run | error rate per call | refused 0A000 | syntax | runtime | budget exhausted | runs with a 0A000 refusal | failed: wrong state only / wrong answer only / both / engine timeout | USD per task |")
    lines.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    for (m, arm), rs in sorted(by.items()):
        n = len(rs)
        k = sum(r["success"] for r in rs)
        pt = collections.defaultdict(lambda: [0, 0])
        for r in rs:
            pt[r["task"]][0] += r["success"]
            pt[r["task"]][1] += 1
        lo, hi = boot_ci(pt)
        calls = [c for r in rs for c in r["calls"]]
        errs = collections.Counter(c["error_class"] for c in calls if not c["ok"])
        lines.append(f"| {m} | {arm} | {n} | {pct(k, n)} | [{100 * lo:.1f}, {100 * hi:.1f}] | {sum(r['state_ok'] for r in rs)} | {sum(r['state_norm_ok'] for r in rs)} | {sum(r['answers_ok'] for r in rs)} | "
                     f"{sum(r['lenient_ok'] for r in rs)} | {len(calls) / n:.2f} | {sum(errs.values())}/{len(calls)} = {100 * sum(errs.values()) / max(1, len(calls)):.1f}% | "
                     f"{errs['refused']} | {errs['syntax']} | {errs['runtime']} | {sum(r['budget_exhausted'] for r in rs)} | "
                     f"{sum(1 for r in rs if any(c['error_class'] == 'refused' for c in r['calls']))} | "
                     f"{sum(1 for r in rs if not r['engine_timeout'] and not r['state_norm_ok'] and r['answers_ok'])} / "
                     f"{sum(1 for r in rs if not r['engine_timeout'] and r['state_norm_ok'] and not r['answers_ok'])} / "
                     f"{sum(1 for r in rs if not r['engine_timeout'] and not r['state_norm_ok'] and not r['answers_ok'])} / "
                     f"{sum(1 for r in rs if r['engine_timeout'])} | {sum(r['usd'] for r in rs) / n:.4f} |")
    fam = collections.defaultdict(lambda: [0, 0])
    for r in recs:
        fam[(r["model"], r["arm"], r["family"])][0] += r["success"]
        fam[(r["model"], r["arm"], r["family"])][1] += 1
    lines.append("\nSuccess per family (Wilson 95%)\n\n| model | arm | " + " | ".join(T.FAMILIES) + " |\n|---|---|" + "---|" * len(T.FAMILIES))
    for (m, arm) in sorted(by):
        lines.append(f"| {m} | {arm} | " + " | ".join(pct(*fam[(m, arm, f)]) for f in T.FAMILIES) + " |")
    st = collections.Counter()
    for r in recs:
        for c in r["calls"]:
            if not c["ok"]:
                st[(r["model"], r["arm"], c["sqlstate"] or c["errcls"])] += 1
    lines.append("\nError calls by SQLSTATE (or exception class when the engine has none)\n\n| model | arm | SQLSTATE or class | calls |\n|---|---|---|---|")
    for (m, arm, s), n in sorted(st.items(), key=lambda x: (x[0][0], x[0][1], -x[1])):
        lines.append(f"| {m} | {arm} | {s} | {n} |")
    stops = collections.Counter()
    for r in recs:
        for sr in r["stop_reasons"]:
            stops[(r["model"], r["arm"], sr)] += 1
    lines.append("\nStop reasons of the requests (refusal = a safety classifier; max_tokens = a cut answer)\n\n| model | arm | stop reason | requests |\n|---|---|---|---|")
    for (m, arm, sr), n in sorted(stops.items()):
        lines.append(f"| {m} | {arm} | {sr} | {n} |")
    return "\n".join(lines)


def cmd_table(a):
    path = os.path.join(a.run, a.file)
    recs = [json.loads(line) for line in open(path)]
    txt = table(recs)
    open(os.path.join(a.run, "table-" + a.file.replace(".jsonl", ".md")), "w").write(txt + "\n")
    print(txt)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("base", "goldcheck", "dry", "estimate", "run", "opus-check", "table", "cell-check"):
        p = sub.add_parser(name)
        p.add_argument("--run", default=os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase5"))
        p.add_argument("--jars")
        p.add_argument("--tasks")
        p.add_argument("--arms")
        p.add_argument("--model")
        p.add_argument("--arm")
        p.add_argument("--workers", type=int, default=3)
        p.add_argument("--cpus", default="12-15")
        p.add_argument("--dry-run", action="store_true")
        p.add_argument("--project-identity", action="store_true", help="base only: show the pg arm the identity flags a head with fork PR 71 reports (dry run and estimate only)")
        p.add_argument("--file", default="runs.jsonl")
    a = ap.parse_args()
    if a.cmd in ("base", "goldcheck", "run"):
        apply_cpus(a.cpus)
    {"base": cmd_base, "goldcheck": cmd_goldcheck, "dry": cmd_dry, "estimate": cmd_estimate, "run": cmd_run, "opus-check": cmd_opus_check,
     "table": cmd_table, "cell-check": cmd_cell_check}[a.cmd](a)


if __name__ == "__main__":
    main()
