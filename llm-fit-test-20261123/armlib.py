"""Reusable pieces of the LLM-arm harness. No phase-specific logic, no model call at import time. Phase 4 (pgarm4.py) imports them; a later
phase (an agentic memory benchmark with a tool loop) can import the same ones:

  PRICE, BATCH_FACTOR, PARAMS, usd(model, tin, tout, batch=True)   prices of the three models (USD per million tokens) and the cost rule
  Ledger(path)  .spent(pattern)  .check(scope, need, caps, reserve)  .record(...)       scoped caps enforced BEFORE a submission
  submit_batch(requests) / collect_batch(batch_id)                  Batches API I/O; the key is read from ANTHROPIC_API_KEY only, never printed
  extract_F(text) / extract_B(text)                                 the frozen extraction rule of phases 1 to 3 and the fenced-block rule
  wilson(k, n)                                                      95 percent Wilson interval
  run_jobs(jobs, jars, base_dir, ddl_path, work, tag, cpus)         the prototype engine through pgengine4.py (any of three languages),
                                                                    restarting the JVM after a timeout or a crash, returning (results, header, restarts)
  sha(path), jdump(obj, path)
The API key is never printed or written by anything here.
"""
import fnmatch
import json
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "vendor"))
import resultcmp  # noqa: E402  (vendored, unchanged)

# USD per million tokens (input, output), standard prices of the claude-api skill table of 2026-11-03; the Batches API halves both.
# Haiku 5.5 prices hold for prompts up to 100K tokens. There is no Fable price here on purpose: the owner excluded that model.
PRICE = {"claude-haiku-5-5": (0.10, 0.50), "claude-sonnet-5-5": (2.0, 10.0), "claude-opus-5-5": (4.0, 20.0)}
BATCH_FACTOR = 0.5
PARAMS = {"max_tokens": 16000, "output_config": {"effort": "medium"}}  # identical to phases 1 to 3
wilson = resultcmp.wilson


def sha(path):
    return resultcmp.sha256_file(path)


def jdump(obj, path):
    with open(path, "w") as f:
        json.dump(obj, f, indent=1)


def usd(model, tin, tout, batch=True):
    pin, pout = PRICE[model]
    return (tin * pin + tout * pout) / 1e6 * (BATCH_FACTOR if batch else 1.0)


# ---------------------------------------------------------------- the ledger with scoped caps
class Ledger:
    """ledger.json: {"cap_usd": study cap, "spent_usd", "caps": {pattern: usd}, "entries": [{"scope" or "run", "model", "batch", ...,
    "usd_batch_price"}]}. A scope is a path such as phase4/reads/claude-haiku-5-5/r1; a cap is an fnmatch pattern over scopes. Entries of
    phases 1 to 3 have only `run` (phase1, phase2, phase3), which serves as their scope."""

    def __init__(self, path):
        self.path = path
        self.d = json.load(open(path))

    @staticmethod
    def scope_of(e):
        return e.get("scope") or e["run"]

    def spent(self, pattern="*"):
        return sum(e["usd_batch_price"] for e in self.d["entries"] if fnmatch.fnmatch(self.scope_of(e), pattern))

    def check(self, scope, need, caps, study_cap, reserve=None):
        """Raise SystemExit when this batch, at its pessimistic cost `need`, would pass any cap of `caps` ({pattern: cap}, applied to the
        entries that match the pattern, the batch's own scope counted when it matches) or the study cap (less the unspent `reserve`
        {scope pattern: cap}, which belongs to other runs)."""
        for pat, cap in caps.items():
            if fnmatch.fnmatch(scope, pat) and self.spent(pat) + need > cap + 1e-9:
                sys.exit(f"refuse: {pat} spent {self.spent(pat):.3f} + pessimistic {need:.3f} for {scope} > cap {cap}")
        res = 0.0
        for pat, cap in (reserve or {}).items():
            if not fnmatch.fnmatch(scope, pat):
                res += max(0.0, cap - self.spent(pat))
        total = self.spent("*")
        if total + need + res > study_cap + 1e-9:
            sys.exit(f"refuse: study spent {total:.3f} + pessimistic {need:.3f} + reserved {res:.3f} > study cap {study_cap}")
        return {"study_spent": total, "reserved_elsewhere": res}

    def record(self, scope, model, batch, results, tin, tout, usd_price, **extra):
        if any(e.get("batch") == batch for e in self.d["entries"]):
            sys.exit(f"batch {batch} is already in the ledger: collect runs once per batch")
        self.d["spent_usd"] = round(self.d["spent_usd"] + usd_price, 4)
        self.d["entries"].append({"scope": scope, "model": model, "batch": batch, "results": results, "input_tokens": tin,
                                  "output_tokens": tout, "usd_batch_price": round(usd_price, 4), **extra})
        jdump(self.d, self.path)


# ---------------------------------------------------------------- the Batches API (the key comes from the environment of the command)
def submit_batch(requests):
    """requests: [{"custom_id", "model", "messages": [{"role", "content"}]}], PARAMS added. Returns the batch id."""
    import anthropic
    from anthropic.types.message_create_params import MessageCreateParamsNonStreaming
    from anthropic.types.messages.batch_create_params import Request
    client = anthropic.Anthropic()
    b = client.messages.batches.create(requests=[Request(custom_id=r["custom_id"], params=MessageCreateParamsNonStreaming(
        model=r["model"], messages=r["messages"], **PARAMS)) for r in requests])
    return b.id, anthropic.__version__


def collect_batch(batch_id):
    """None while the batch has not ended; else a list of {"custom_id", "result_type", "text", "stop_reason", "usage", "error"}."""
    import anthropic
    client = anthropic.Anthropic()
    b = client.messages.batches.retrieve(batch_id)
    if b.processing_status != "ended":
        c = b.request_counts
        print(f"not ended: processing {c.processing}, succeeded {c.succeeded}, errored {c.errored}", flush=True)
        return None
    out = []
    for res in client.messages.batches.results(batch_id):
        rec = {"custom_id": res.custom_id, "result_type": res.result.type, "text": "", "stop_reason": None, "usage": None, "error": None}
        if res.result.type == "succeeded":
            m = res.result.message
            rec["text"] = "".join(b2.text for b2 in m.content if b2.type == "text")
            rec["stop_reason"] = m.stop_reason
            rec["usage"] = m.usage.model_dump()
        elif res.result.type == "errored":
            rec["error"] = res.result.error.type
        out.append(rec)
    return out


# ---------------------------------------------------------------- extraction
_FENCE_ANY = re.compile(r"```[^\n`]*\n(.*?)```", re.S)


def extract_F(text):
    """The frozen rule of phases 1 to 3: trim, strip ONE surrounding code fence if the whole text is one, trim again."""
    return resultcmp.extract_query(text)


def extract_B(text):
    """The agent-harness rule of phase 4: the first fenced code block when the reply has one (prose around it is dropped), else rule F."""
    m = _FENCE_ANY.search(text or "")
    return m.group(1).strip() if m else extract_F(text)


# ---------------------------------------------------------------- the engine through pgengine4.py
def run_jobs(jobs, jars, base_dir, ddl_path, work, tag, cpus="12,13", timeout=60, max_restarts=10, nice=19):
    """Run jobs on the prototype jar. A JVM that dies or times out mid-run records the job in flight and the rest go on in a new JVM.
    Returns (results {key: result}, header, restarts)."""
    os.makedirs(work, exist_ok=True)
    results, remaining, header, restarts = {}, list(jobs), None, 0
    while remaining:
        att = f"{tag}-a{restarts}"
        jf, of, pf = (os.path.join(work, f"{att}.{x}") for x in ("jobs.json", "out.json", "part.jsonl"))
        jdump({"jobs": remaining}, jf)
        r = subprocess.run(["nice", "-n", str(nice), "uv", "run", "--no-project", "--python", "3.13", "--with", "jpype1==1.6.0", "--with", "pyyaml",
                            "python", os.path.join(HERE, "pgengine4.py"), "--jars", jars, "--base-dir", base_dir, "--ddl-out", ddl_path,
                            "--jobs", jf, "--out", of, "--partial", pf, "--timeout", str(timeout), "--cpus", cpus],
                           stdout=open(os.path.join(work, att + ".log"), "w"), stderr=subprocess.STDOUT, cwd=work)
        got, last = {}, None
        if os.path.exists(pf):
            for line in open(pf):
                line = line.strip()
                if line.startswith("{"):
                    o = json.loads(line)
                    if "header" in o:
                        header = header or o["header"]
                    else:
                        got[o["key"]] = o
                        last = o
        results.update(got)
        remaining = [j for j in remaining if j["key"] not in got]
        if not remaining:
            break
        if header is None:
            sys.exit(f"the engine died before it loaded ({att}); see {work}/{att}.log")
        restarts += 1
        if restarts > max_restarts:
            sys.exit("too many engine restarts")
        if r.returncode == 3 and last is not None and last["status"] == "timeout":
            continue  # the runner exits with 3 after it RECORDED a timeout: no job was killed, the rest go on in a new JVM (phase 4 fix: before, the
            #           next job was marked engine_killed here although it had not run)
        dead = remaining.pop(0)
        results[dead["key"]] = {"key": dead["key"], "status": "engine_killed", "failed_index": 0, "sqlstate": None, "exc_class": None,
                                "error": f"engine exited with {r.returncode} while this job ran", "n_statements": len(dead["statements"]),
                                "readbacks": None, "rows": [], "truncated": False, "ms": 0}
    return results, header, restarts
