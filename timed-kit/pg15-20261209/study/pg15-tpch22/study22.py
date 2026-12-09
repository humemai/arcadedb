"""The pg15 TPC-H study, all 22 queries unchanged:  study22.py <phase> <out-dir>

ref     PostgreSQL 18 (the server pg_ref_server.sh started): loads the eight TPC-H tables, runs every one of the 22 queries (an error is an
        answer too), times them (reference points, arm R), samples the server container's memory in separate passes. Writes <out>/ref/answers.json, done.json.
parity  NOT TIMED. The engine (swapped-jar JVM, language `postgresql`) loads the same tables and runs every query unchanged; each is classed
        `equal` (a multiset equal to PostgreSQL's), `differ`, `refused` (an error, with its text) or `timeout`. Writes <out>/parity/parity.json.
main    the engine again: loads, re-checks every answer against ref, then times the queries that the parity file lists as equal AND are equal now:
        arms P (the language `postgresql`) and Z (the same text again, the A/A control), interleaved, one warm-up round and PG13_ROUNDS measured
        rounds; then, in separate passes that carry no timed figure, the peak heap and peak RSS per query and the smallest join memory cap (MiB) under
        which the query still runs (an upper bound: the engine has no peak counter for the join memory).
smoke   ref, parity and main one after the other at the caps of the environment: a rehearsal, never a result.

No query is rewritten: the text of queries/qNN.sql goes to both systems as it is (stripped of outer whitespace).
Exit status: 0 done, 4 a gate failed, 6 a finding (a query refused, differed, or timed out: the run is complete), 1 broke."""
from __future__ import annotations

import json
import os
import platform
import subprocess
import sys
import threading
import time
import traceback
from pathlib import Path

import pg13lib as L

HERE = Path(__file__).resolve().parent
TABLES = ("region", "nation", "supplier", "customer", "part", "partsupp", "orders", "lineitem")
KEYS = {"region": "r_regionkey", "nation": "n_nationkey", "supplier": "s_suppkey", "customer": "c_custkey", "part": "p_partkey", "orders": "o_orderkey"}
QNAMES = [f"q{n:02d}" for n in range(1, 23)]
QUERY_TIMEOUT = int(os.environ.get("PG22_QUERY_TIMEOUT", "900"))     # seconds an engine query may run in the parity phase before it is classed `timeout`
PG_ANSWER_TIMEOUT = 600      # seconds PostgreSQL 18 may take to answer one query; its error is its answer. Queries whose answer took more than PG_TIME_LIMIT seconds are not timed on R
PG_TIME_LIMIT = 300
RETRY_CAP_MIB = 1024    # the cap of the information-only retry of a query that the registered cap (256 MiB) refuses for memory
CAPS_MIB = (1, 4, 16, 64, 256, 1024)


def load_queries():
    return {q: (HERE / "queries" / f"{q}.sql").read_bytes().decode("utf-8").strip() for q in QNAMES}


def queries_digest(qs):
    import hashlib
    h = hashlib.sha256()
    for q in QNAMES:
        h.update(qs[q].encode())
        h.update(b"\0")
    return h.hexdigest()


def tdir():
    return Path(os.environ.get("PG13_TPCH_DIR", str(Path.home() / "bench-data" / "tpch")))


def sf():
    return os.environ.get("PG13_TPCH_SF", "1")


def schema_of(t):
    import pyarrow.parquet as pq
    return [(f.name, str(f.type)) for f in pq.read_schema(str(tdir() / f"sf{sf()}_{t}.parquet"))]


def pg_type(ty):
    if ty.startswith("decimal") or ty in ("double", "float"):
        return "DOUBLE PRECISION"
    return {"int64": "BIGINT", "int32": "INT", "date32[day]": "DATE", "string": "TEXT", "large_string": "TEXT"}[ty]


def arcade_type(ty):
    if ty.startswith("decimal") or ty in ("double", "float"):
        return "DOUBLE"
    return {"int64": "LONG", "int32": "INTEGER", "date32[day]": "DATE", "string": "STRING", "large_string": "STRING"}[ty]


def batches(t, rows=122_880):
    """Dicts of column name to numpy arrays: decimals as float64 (the lane's way), dates as ISO text (each engine casts it to its DATE)."""
    import numpy as np
    import pyarrow.parquet as pq
    sch = dict(schema_of(t))
    pf = pq.ParquetFile(str(tdir() / f"sf{sf()}_{t}.parquet"))
    for b in pf.iter_batches(batch_size=rows):
        df = b.to_pandas()
        for col, ty in sch.items():
            if ty.startswith("decimal"):
                df[col] = df[col].astype("float64")
            elif ty.startswith("date32"):
                df[col] = df[col].astype(str)
        yield {k: (df[k].to_numpy() if df[k].dtype != object else np.asarray(df[k], dtype=object)) for k in df.columns}


# -------------------------------------------------------------------------------------------------------------------------------- PostgreSQL
class PG22:
    def __init__(self):
        import backend_pg
        self.b = backend_pg.PGBackend(L.cfg())
        self.cx = self.b.cx
        self.cid = os.environ.get("PG22_CONTAINER")

    def facts(self):
        return self.b.facts()

    def load(self):
        cur = self.cx.cursor()
        counts = {}
        for t in TABLES:
            cols = schema_of(t)
            cur.execute(f"CREATE TABLE {t} ({', '.join(c + ' ' + pg_type(ty) for c, ty in cols)})")
            n = 0
            with cur.copy(f"COPY {t} FROM STDIN") as cp:
                for b in batches(t):
                    lists = [b[c].tolist() for c, _ in cols]
                    for row in zip(*lists):
                        cp.write_row(row)
                    n += len(lists[0])
            counts[t] = n
        for t, k in KEYS.items():
            cur.execute(f"ALTER TABLE {t} ADD PRIMARY KEY ({k})")
        cur.execute("CREATE INDEX li_shipdate ON lineitem (l_shipdate)")
        for t in TABLES:
            cur.execute(f"ANALYZE {t}")
        return counts

    def table(self, text):
        cur = self.cx.cursor()
        cur.execute(text)
        names = [d.name for d in cur.description]
        return L.to_table([dict(zip(names, r)) for r in cur.fetchall()])

    def run(self, text):
        cur = self.cx.cursor()
        cur.execute(text)
        return len(cur.fetchall())


class ContainerMem:
    """Peak of the container's cgroup memory.current (includes the tmpfs data directory and page cache: read as a delta over the level before the query)."""

    def __init__(self, name):
        self.path = None
        try:
            cid = subprocess.run(["docker", "inspect", "--format", "{{.Id}}", name], capture_output=True, text=True, check=True).stdout.strip()
            for cand in (f"/sys/fs/cgroup/system.slice/docker-{cid}.scope/memory.current", f"/sys/fs/cgroup/docker/{cid}/memory.current"):
                if os.path.exists(cand):
                    self.path = cand
        except Exception:               # noqa: BLE001
            pass

    def read(self):
        return int(Path(self.path).read_text()) if self.path else None

    def peak_during(self, fn, every=0.005):
        if not self.path:
            fn()
            return None, None
        base, peak, stop = self.read(), [0], threading.Event()

        def poll():
            while not stop.is_set():
                peak[0] = max(peak[0], self.read())
                time.sleep(every)
        th = threading.Thread(target=poll, daemon=True)
        th.start()
        try:
            fn()
        finally:
            stop.set()
            th.join()
            peak[0] = max(peak[0], self.read())
        return base, peak[0]


def run_ref(out, c, ref_dir, qs):
    be = PG22()
    out.write("env", {"ref_server": be.facts()})
    t0 = time.perf_counter()
    counts = be.load()
    out.write("env", {"ref_load": counts, "ref_load_s": time.perf_counter() - t0})
    be.cx.cursor().execute(f"SET statement_timeout = '{PG_ANSWER_TIMEOUT}s'")
    answers = {}
    for q in QNAMES:
        t0 = time.perf_counter()
        try:
            names, rows = be.table(qs[q])
            answers[q] = {"cols": names, "rows": rows, "s": time.perf_counter() - t0}
        except Exception as e:          # noqa: BLE001
            answers[q] = {"error": f"{type(e).__name__}: {e}"}
            out.gate(f"PostgreSQL 18 answers {q}", False, answers[q]["error"])
    mem = ContainerMem(f"pg13-ref-{os.environ.get('OUT', '')}")
    good = [q for q in QNAMES if "error" not in answers[q] and answers[q]["s"] <= PG_TIME_LIMIT]
    out.write("env", {"ref_not_timed": [q for q in QNAMES if q not in good]})
    for r in range(L.ROUNDS_WARMUP + c["tpch_reps"]):
        for q in good:
            t0 = time.time()
            ns, rows = L.timed_calls(be.run, [qs[q]])
            out.write("ref_timing", {"q": q, "round": r, "warm": r < L.ROUNDS_WARMUP, "ns": ns[0], "rows": rows, "t0": t0, "t1": time.time()})
    for q in good:      # separate passes: the server container's memory, never read as a time
        base, peak = mem.peak_during(lambda: be.run(qs[q]))
        out.write("ref_mem", {"q": q, "base_bytes": base, "peak_bytes": peak})
    facts = be.facts()
    be.cx.close()
    ref_dir.mkdir(parents=True, exist_ok=True)
    (ref_dir / "answers.json").write_text(json.dumps(answers, sort_keys=True), encoding="utf-8")
    (ref_dir / "done.json").write_text(json.dumps({"digest": queries_digest(qs), "sf": sf(), "counts": counts, "server": facts,
                                                   "failed": [q for q in QNAMES if "error" in answers[q]]}, sort_keys=True), encoding="utf-8")
    return 0


# -------------------------------------------------------------------------------------------------------------------------------- engine
def engine_backend(out, c):
    import arcadedb
    import backend_arcade as B

    class Arcade22(B.ArcadeBackend):
        def load22(self):
            ex = self.db.async_executor()
            writers = ex.get_parallel_level()
            ex.set_transaction_sync("no")
            counts = {}
            for t in TABLES:
                cols = schema_of(t)
                self.sql(f"CREATE DOCUMENT TYPE {t}" + (f" BUCKETS {writers}" if t == "lineitem" else ""))
                for col, ty in cols:
                    self.sql(f"CREATE PROPERTY {t}.{col} {arcade_type(ty)}")
                if t in KEYS:
                    self.sql(f"CREATE INDEX ON {t} ({KEYS[t]}) UNIQUE_HASH")
                n, first = 0, True
                for b in batches(t):
                    self.db.insert_columns(t, b, parallel=(t == "lineitem"))
                    n += len(next(iter(b.values())))
                    if first:
                        first = False
                        date_cols = [col for col, ty in cols if ty.startswith("date32")]
                        for col in date_cols:
                            row = self.db.query("sql", f"SELECT {col} FROM {t} LIMIT 1").to_list()[0]
                            if isinstance(row[col], str):
                                raise SystemExit(f"load check: {t}.{col} came back as text {row[col]!r}, not a DATE")
                stored = int(self.db.query("sql", f"SELECT count(*) AS n FROM {t}").to_list()[0]["n"])
                if stored != n:
                    raise SystemExit(f"{t} stored {stored:,} of {n:,} streamed rows")
                counts[t] = stored
            self.sql("CREATE INDEX ON lineitem (l_shipdate) NOTUNIQUE")
            return counts

        def set_cap(self, mib):
            self.jpype.JClass("java.lang.System").setProperty(B.JOIN_CAP_PROPERTY, str(mib))

    be = Arcade22(c, out.root, os.environ["PG13_ENGINE_JAR_IN_ARM"])
    out.write("env", {"engine_side": be.facts()})
    be.create("tpch22")
    out.gate("the arcadedb package is the arm's copy", os.path.realpath(arcadedb.__file__).startswith(str(out.root.resolve() / "arm")), arcadedb.__file__)
    eok, info = be.engine_gates(out)
    want = os.environ.get("PG13_ENGINE_COMMIT", "")[:12]
    if not (eok and out.gate("the engine reports the pinned commit as its build number", len(want) == 12 and info["build"] == want, f"engine says {info}, pinned {want}")):
        raise SystemExit("engine gates failed")
    t0 = time.perf_counter()
    counts = be.load22()
    out.write("env", {"load_tpch22": counts, "load_tpch22_s": time.perf_counter() - t0})
    return be


def with_timeout(fn, secs):
    box = {}

    def go():
        try:
            box["v"] = fn()
        except BaseException as e:      # noqa: BLE001
            box["e"] = e
    th = threading.Thread(target=go, daemon=True)
    th.start()
    th.join(secs)
    if th.is_alive():
        return "timeout", None
    return ("err", box["e"]) if "e" in box else ("ok", box["v"])


def classify(be, q, text, ref):
    t0 = time.perf_counter()
    kind, v = with_timeout(lambda: be.table("postgresql", text), QUERY_TIMEOUT)
    s = time.perf_counter() - t0
    if kind == "timeout":
        return {"q": q, "class": "timeout", "detail": f"no answer in {QUERY_TIMEOUT} s", "s": s}
    if kind == "err":
        return {"q": q, "class": "refused", "detail": f"{type(v).__name__}: {str(v)[:700]}", "s": s}
    r = ref.get(q, {})
    if "rows" not in r:
        return {"q": q, "class": "no-reference", "detail": r.get("error", "no reference answer"), "s": s}
    same, detail = L.multiset_equal(v, (r["cols"], r["rows"]))
    return {"q": q, "class": "equal" if same else "differ", "detail": detail[:700], "s": s}


def load_ref(ref_dir, qs, out):
    meta = json.loads((ref_dir / "done.json").read_text())
    ok = out.gate("reference was made at this scale with these 22 texts", meta["digest"] == queries_digest(qs) and meta["sf"] == sf(), f"{meta['sf']} now {sf()}")
    if not ok:
        raise SystemExit("reference does not match")
    return json.loads((ref_dir / "answers.json").read_text())


def run_parity(out, c, ref_dir, qs, par_dir):
    ref = load_ref(ref_dir, qs, out)
    be = engine_backend(out, c)
    rows, hung = [], False
    # order of the run: the queries PostgreSQL answered, by its answer time (fastest first); those it did not answer last. A query that hangs the JVM
    # then costs only queries that have no reference answer to be equal to anyway. The table is printed in the order Q01 to Q22.
    order = sorted(QNAMES, key=lambda x: (0, ref[x]["s"], x) if "rows" in ref.get(x, {}) else (1, 0.0, x))
    for q in order:
        if hung:
            rows.append({"q": q, "class": "not-run", "detail": "an earlier query timed out and its thread may still hold the JVM", "s": 0})
            continue
        rec = classify(be, q, qs[q], ref)
        if rec["class"] == "refused" and ("53200" in rec["detail"] or "out of memory" in rec["detail"].lower()):
            # information only, never the class: the same text at a join memory cap of 1024 MiB (the registered cap stays 256), then the cap is put back
            be.set_cap(RETRY_CAP_MIB)
            rec["retry"] = {"cap_mib": RETRY_CAP_MIB, **classify(be, q, qs[q], ref)}
            be.set_cap(c["join_memory_mb"])
            rec["retry"].pop("q", None)
            hung = rec["retry"]["class"] == "timeout"
        out.write("parity", rec)
        print(f"{q} {rec['class']} {rec['detail'][:160]}", flush=True)
        rows.append(rec)
        hung = hung or rec["class"] == "timeout"
    rows.sort(key=lambda r: r["q"])
    par_dir.mkdir(parents=True, exist_ok=True)
    (par_dir / "parity.json").write_text(json.dumps({"digest": queries_digest(qs), "sf": sf(), "order": order, "rows": rows}, sort_keys=True), encoding="utf-8")
    counts = {k: sum(1 for r in rows if r["class"] == k) for k in ("equal", "differ", "refused", "timeout", "not-run", "no-reference")}
    out.write("env", {"parity_counts": counts})
    be.close()
    return 0 if counts["equal"] == 22 else 6


def proc_kb(field):
    for line in Path("/proc/self/status").read_text().splitlines():
        if line.startswith(field + ":"):
            return int(line.split()[1])
    return None


def reset_peaks(be):
    try:
        Path("/proc/self/clear_refs").write_text("5")
    except OSError:
        pass
    mx = be.jpype.JClass("java.lang.management.ManagementFactory")
    for p in mx.getMemoryPoolMXBeans():
        if str(p.getType()) == "Heap memory":
            p.resetPeakUsage()
    be.jpype.JClass("java.lang.System").gc()


def heap_peak(be):
    mx = be.jpype.JClass("java.lang.management.ManagementFactory")
    return sum(int(p.getPeakUsage().getUsed()) for p in mx.getMemoryPoolMXBeans() if str(p.getType()) == "Heap memory")


def run_main(out, c, ref_dir, qs, par_dir):
    ref = load_ref(ref_dir, qs, out)
    par = json.loads((par_dir / "parity.json").read_text())
    if not out.gate("the parity file is for these 22 texts at this scale", par["digest"] == queries_digest(qs) and par["sf"] == sf(), f"{par['sf']} now {sf()}"):
        return 4
    listed = [r["q"] for r in par["rows"] if r["class"] == "equal"]
    out.write("env", {"listed_equal": listed})
    be = engine_backend(out, c)
    ok_q, rc = [], 0
    for q in listed:
        rec = classify(be, q, qs[q], ref)
        out.write("recheck", rec)
        if rec["class"] == "equal":
            ok_q.append(q)
        else:
            rc = 6
            out.gate(f"{q} is equal to PostgreSQL 18 again at the start of the timed run", False, rec)
    arms = ("P", "Z")
    for r in range(L.ROUNDS_WARMUP + c["tpch_reps"]):
        for q in ok_q:
            for a in (arms if r % 2 == 0 else arms[::-1]):
                t0 = time.time()
                ns, rows = L.timed_calls(lambda t: be.run("postgresql", t), [qs[q]])
                out.write("tpch", {"q": q, "arm": a, "round": r, "warm": r < L.ROUNDS_WARMUP, "ns": ns[0], "rows": rows, "t0": t0, "t1": time.time()})
    for q in ok_q:      # separate passes after the timed rounds: never read as a time
        reset_peaks(be)
        base_rss = proc_kb("VmRSS")
        be.run("postgresql", qs[q])
        out.write("mem", {"q": q, "heap_peak_bytes": heap_peak(be), "rss_peak_kb": proc_kb("VmHWM"), "rss_before_kb": base_rss})
    for q in ok_q:      # the smallest join memory cap (MiB) under which the query still runs: an upper bound of the join memory it needs
        found = None
        for mib in CAPS_MIB:
            be.set_cap(mib)
            kind, v = with_timeout(lambda: be.run("postgresql", qs[q]), QUERY_TIMEOUT)
            if kind == "ok":
                found = mib
                break
            if kind == "err" and "53200" not in str(v) and "memory" not in str(v).lower():
                found = f"error: {str(v)[:200]}"
                break
        out.write("cap", {"q": q, "smallest_cap_mib_that_runs": found, "tried": [m for m in CAPS_MIB if found is None or not isinstance(found, int) or m <= found]})
    be.set_cap(c["join_memory_mb"])
    be.close()
    out.write("env", {"finished": time.strftime("%Y-%m-%dT%H:%M:%S%z")})
    return rc


def env_record(out, phase, c):
    out.write("env", {"phase": phase, "started": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "host": platform.node(), "kernel": platform.release(),
                      "python": sys.version.split()[0], "sf": sf(), "rounds_measured": c["tpch_reps"], "rounds_warmup": L.ROUNDS_WARMUP, "heap": c["heap"],
                      "join_memory_mb": c["join_memory_mb"], "engine_commit": os.environ.get("PG13_ENGINE_COMMIT"),
                      "engine_jar_sha256": os.environ.get("PG13_ENGINE_JAR_SHA256"), "pg_image": os.environ.get("PG13_PG_IMAGE"),
                      "lane": {k.lower(): os.environ.get(k) for k in ("HUMEM_HOST_LANE", "HUMEM_HOST_CPUS", "HUMEM_HOST_LANE_CLASS", "HUMEM_HOST_CELL_CLASS")}})


def main(argv):
    if len(argv) != 3 or argv[1] not in ("ref", "parity", "main", "smoke"):
        print(__doc__)
        return 2
    phase, root = argv[1], Path(argv[2])
    c = L.cfg()
    qs = load_queries()
    out = L.Out(root)
    env_record(out, phase, c)
    ref_dir = Path(os.environ.get("PG13_REF_DIR", str(root / "ref")))
    par_dir = Path(os.environ.get("PG22_PARITY_DIR", str(root / "parity")))
    try:
        if phase == "ref":
            return run_ref(out, c, root / "ref", qs)
        if phase == "parity":
            return run_parity(out, c, ref_dir, qs, root / "parity")
        if phase == "main":
            return run_main(out, c, ref_dir, qs, par_dir)
        rc = run_ref(out, c, root / "ref", qs)
        rc = max(rc, run_parity(out, c, root / "ref", qs, root / "parity"))
        return max(rc, run_main(out, c, root / "ref", qs, root / "parity"))
    except SystemExit as e:
        out.gate("stopped by a check", False, e.code)
        return 4
    except Exception:                   # noqa: BLE001
        out.write("env", {"traceback": traceback.format_exc()})
        traceback.print_exc()
        return 1


if __name__ == "__main__":
    rc = main(sys.argv)
    sys.stdout.flush()
    os._exit(rc)        # a timed-out engine thread must not keep the process alive
