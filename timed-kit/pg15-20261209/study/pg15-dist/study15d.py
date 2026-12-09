"""The pg15-dist study: the distribution and memory figures of the core tasks, in their OWN repetitions (a job apart from the timed pg14-style study).

  study15d.py smoke|ref|main <out-dir>   the pg14 study (study14.py, byte for byte) with five hooks: no statement, turn, round or check of pg14 changes
  study15d.py idle-sql|idle-pg <out-dir>   one fresh JVM: the idle footprint of the engine without / with the `postgresql` language's first statement
  study15d.py join <out-dir>               one JVM: the smallest joinMemoryMb that does not raise SQLSTATE 53200, for t5 and pairs 1 to 3

The hooks (all outside every timed window of a call; the cost is stated in prereg-parts/dist.md):
  record      every turn record of the engine arms gets `dist` (p50, p90, p99, p999, max of the single calls of the turn, ns), `calls_per_s`, and the peaks since
              the previous turn: `peak_heap_pools_bytes` (sum over the heap pools of MemoryPoolMXBean.getPeakUsage().getUsed(), reset after each turn),
              `peak_rss_kb` (VmHWM, reset through /proc/self/clear_refs after each turn). The S and Z turns of a task block are one block: both records carry
              the peaks of the block (`peak_scope` says so).
  ref dist    arm R (PostgreSQL 18): after the pg14 reference rounds, the same passes again, every call timed one by one, written to raw/ref_dist.jsonl
  ref memory  arm R: one more pass set per task while a sampler reads /proc of the container's processes (docker exec, every 0.2 s): anon (sum), shared (max),
              VmHWM (sum), written to raw/ref_mem.jsonl. The latency of that pass set is NOT a figure (the sampler runs beside it).
"""
from __future__ import annotations

import math
import os
import subprocess
import sys
import threading
import time
import traceback
from pathlib import Path

import pg13lib as L
import pg14lib as P14
import study14 as S

DIST_ROUND_BASE = 100          # round numbers of the extra R passes (the ids of the write tasks depend on the round: never those of the pg14 rounds)
MEM_ROUND = 190
SAMPLE_EVERY_S = 0.2
JOIN_CAPS_MB = (1, 2, 4, 8, 16, 32, 64, 128, 256, 512)
CAP_PROPERTY = "arcadedb.postgresql.joinMemoryMb"


def pctl(sorted_ns, p):
    """Nearest-rank percentile of an ascending list (p in 0..1)."""
    return sorted_ns[min(len(sorted_ns) - 1, max(0, math.ceil(p * len(sorted_ns)) - 1))]


def dist_of(ns):
    s = sorted(ns)
    return {"n": len(s), "p50": pctl(s, 0.50), "p90": pctl(s, 0.90), "p99": pctl(s, 0.99), "p999": pctl(s, 0.999), "max": s[-1], "mean": sum(s) / len(s)}


# ---------------------------------------------------------------------------------------------------------------------------------
class Peaks:
    """Peak heap of the JVM (the heap pools' own peak counters) and peak resident set of the process (VmHWM); both reset after a read."""

    def __init__(self):
        self.pools = []
        self.ok = False

    def init(self, jpype):
        mf = jpype.JClass("java.lang.management.ManagementFactory")
        self.pools = [p for p in mf.getMemoryPoolMXBeans() if "Heap" in str(p.getType())]
        self.ok = bool(self.pools)
        return {"heap_pools": [str(p.getName()) for p in self.pools]}

    def reset(self):
        for p in self.pools:
            p.resetPeakUsage()
        return P14.reset_peak_rss()

    def read(self):
        return {"peak_heap_pools_bytes": sum(int(p.getPeakUsage().getUsed()) for p in self.pools), "peak_rss_kb": P14.proc_status_kb("VmHWM")}


PEAKS = Peaks()
_block_cache = {}


def install_main_hooks():
    orig_record, orig_time_all = S.record, S.time_all

    def record(out, t, arm, r, warm, ns_passes, rows, t0, t1, g0, g1, extra=None, mem=None):
        ns = [x for p in ns_passes for x in p]
        add = {"dist": dist_of(ns), "calls_per_s": len(ns) / (sum(ns) / 1e9)}
        if PEAKS.ok:
            if extra and extra.get("block") == "SZ":
                key = (t, r)
                if key not in _block_cache:
                    _block_cache[key] = PEAKS.read()
                    PEAKS.reset()
                add.update(_block_cache[key])
                add["peak_scope"] = "block S+Z"
                if arm == "Z":
                    _block_cache.pop(key, None)
            else:
                add.update(PEAKS.read())
                PEAKS.reset()
                add["peak_scope"] = "turn"
        orig_record(out, t, arm, r, warm, ns_passes, rows, t0, t1, g0, g1, extra={**(extra or {}), **add}, mem=mem)

    def time_all(out, be, c, w, arms_by_task, arms_w):
        out.write("env", {"peaks_probe": PEAKS.init(be.jpype), "peak_reset_works": PEAKS.reset()})
        return orig_time_all(out, be, c, w, arms_by_task, arms_w)

    S.record, S.time_all = record, time_all


# ---------------------------------------------------------------------------------------------------------------------------------
# the PostgreSQL 18 side
def parse_proc_lines(text):
    """Lines of `Pid:12 VmHWM:340 RssAnon:100 RssShmem:200` (kB) to the figures of one sample: anon summed, shared once (the largest), VmHWM and VmRSS summed."""
    rows = []
    for line in text.splitlines():
        d = {}
        for tok in line.split():
            k, _, v = tok.partition(":")
            if v.lstrip("-").isdigit():
                d[k] = int(v)
        if "Pid" in d:
            rows.append(d)
    if not rows:
        return None
    return {"procs": len(rows), "anon_kb": sum(r.get("RssAnon", 0) for r in rows), "shared_kb": max(r.get("RssShmem", 0) for r in rows),
            "hwm_kb_sum": sum(r.get("VmHWM", 0) for r in rows), "rss_kb_sum": sum(r.get("VmRSS", 0) for r in rows)}


PROC_CMD = ("for p in /proc/[0-9]*; do awk '/^(Pid|VmHWM|VmRSS|RssAnon|RssShmem):/{printf \"%s%s \",$1,$2} END{print \"\"}' $p/status 2>/dev/null; done")


class ServerSampler:
    def __init__(self, container):
        self.name, self.samples, self.errors = container, [], 0
        self._stop = threading.Event()
        self._t = None

    def one(self):
        r = subprocess.run(["docker", "exec", self.name, "sh", "-c", PROC_CMD], capture_output=True, text=True, timeout=30)
        if r.returncode != 0:
            self.errors += 1
            return None
        return parse_proc_lines(r.stdout)

    def _loop(self):
        while not self._stop.is_set():
            s = self.one()
            if s:
                self.samples.append(s)
            self._stop.wait(SAMPLE_EVERY_S)

    def start(self):
        self.samples = []
        self._stop.clear()
        self._t = threading.Thread(target=self._loop, daemon=True)
        self._t.start()

    def stop(self):
        self._stop.set()
        self._t.join()
        last = self.one()          # one more at the end of the pass set: a pass set shorter than the interval still has two
        if last:
            self.samples.append(last)
        s = self.samples
        if not s:
            return {"samples": 0, "errors": self.errors}
        peak = max(s, key=lambda x: x["anon_kb"] + x["shared_kb"])
        return {"samples": len(s), "errors": self.errors, "peak_anon_plus_shared_kb": peak["anon_kb"] + peak["shared_kb"], "peak_anon_kb": max(x["anon_kb"] for x in s),
                "peak_shared_kb": max(x["shared_kb"] for x in s), "peak_hwm_sum_kb": max(x["hwm_kb_sum"] for x in s), "procs_max": max(x["procs"] for x in s)}


def ref_pass(be, w, t, r, j):
    if P14.TASKS[t]["kind"] == "read":
        return P14.read_pass_texts(w, t, "R"), None
    return P14.write_pass(w, t, "R", P14.MEM["R"], r, j)


def ref_extra(out, be, c, w):
    """Runs inside the close of the PostgreSQL backend of S.run_ref, after its own rounds: the dist rounds (unsampled, every call timed), then the memory pass."""
    for r in range(DIST_ROUND_BASE, DIST_ROUND_BASE + L.ROUNDS_WARMUP + c["rounds"]):
        for t in P14.TASK_IDS:
            kp = max(1, P14.passes_of_task(c, t) // 5)
            ns = []
            for j in range(kp):
                units, cleanup = ref_pass(be, w, t, r, j)
                for lg, tx in units:
                    t0 = time.perf_counter_ns()
                    (be.run_read if P14.TASKS[t]["kind"] == "read" else be.run_write)(tx)
                    ns.append(time.perf_counter_ns() - t0)
                if cleanup:
                    be.run_write(cleanup[1])
            out.write("ref_dist", {"task": t, "round": r - DIST_ROUND_BASE, "warm": r - DIST_ROUND_BASE < L.ROUNDS_WARMUP, "calls": len(ns), "dist": dist_of(ns),
                                   "calls_per_s": len(ns) / (sum(ns) / 1e9)})
    name = "pg13-ref-" + os.environ.get("OUT", "")
    smp = ServerSampler(name)
    idle = smp.one()
    out.write("ref_mem", {"task": "idle", "server": idle})
    for t in P14.TASK_IDS:
        kp = max(1, P14.passes_of_task(c, t) // 5)
        smp.start()
        for j in range(kp):
            units, cleanup = ref_pass(be, w, t, MEM_ROUND, j)
            for lg, tx in units:
                (be.run_read if P14.TASKS[t]["kind"] == "read" else be.run_write)(tx)
            if cleanup:
                be.run_write(cleanup[1])
        out.write("ref_mem", {"task": t, "calls_note": "latency of this pass set is not a figure", "server": smp.stop()})


def run_ref15(out, c, ref_dir):
    import backend_pg14 as BPG
    state = {}
    orig_world, orig_close = P14.World, BPG.PG14Backend.close

    class World(orig_world):
        def __init__(self, *a, **k):
            super().__init__(*a, **k)
            state["w"] = self

    def close(self):
        if "w" in state and not state.get("done"):
            state["done"] = True
            ref_extra(out, self, c, state["w"])
        orig_close(self)

    P14.World, BPG.PG14Backend.close = World, close
    try:
        return S.run_ref(out, c, ref_dir)
    finally:
        P14.World, BPG.PG14Backend.close = orig_world, orig_close


# ---------------------------------------------------------------------------------------------------------------------------------
# the engine side outside the timed study: idle footprint, join cap
def jvm_figures(be):
    j = be.jpype
    rt = j.JClass("java.lang.Runtime").getRuntime()
    mf = j.JClass("java.lang.management.ManagementFactory")
    for _ in range(3):
        j.JClass("java.lang.System").gc()
        time.sleep(0.5)
    nonheap = mf.getMemoryMXBean().getNonHeapMemoryUsage()
    return {"heap_used": int(rt.totalMemory()) - int(rt.freeMemory()), "heap_committed": int(rt.totalMemory()), "nonheap_used": int(nonheap.getUsed()),
            "classes_loaded": int(mf.getClassLoadingMXBean().getLoadedClassCount()), "threads": int(mf.getThreadMXBean().getThreadCount()),
            "rss_kb": P14.proc_status_kb("VmRSS")}


def open_engine(out, c):
    import backend_arcade14
    be = backend_arcade14.Arcade14(c, out.root, os.environ["PG13_ENGINE_JAR_IN_ARM"])
    be.create("idle")
    return be


def run_idle(out, c, mode):
    be = open_engine(out, c)
    eok, info = be.engine_gates(out)
    be.sql("CREATE VERTEX TYPE Person")
    be.sql("CREATE PROPERTY Person.id LONG")
    be.run_write("sql", "INSERT INTO Person SET id = 1")
    rec = {"mode": mode, "engine": info, "pid": os.getpid(), "open": jvm_figures(be)}
    be.table("sql", "SELECT count(*) AS n FROM Person")
    rec["after_first_sql"] = jvm_figures(be)
    if mode == "idle-pg":
        got = be.table("postgresql", "SELECT count(*) AS n FROM person")
        rec["pg_first_statement_answer"] = got[1]
        rec["after_first_postgresql"] = jvm_figures(be)
        be.table("postgresql", "SELECT count(*) AS n FROM person")
        rec["after_second_postgresql"] = jvm_figures(be)
    out.write("idle", rec)
    be.close()
    return 0 if eok and not (mode == "idle-pg" and rec["pg_first_statement_answer"] != [[1]]) else 4


def join_texts(w, c):
    starts = w.t5_starts
    return {"t5": P14.read_text("t5", "P", starts[0])[1], "p1": L.JOIN_P1.format(id=starts[0]), "p2": L.JOIN_P2, "p3": L.JOIN_P3.replace("count(k.id)", "count(k.rid)")}   # on the engine of b16ee4ce0a `k.id` of an edge table without an id property is refused (PostgreSQLReferenceException: no column id); the edge's record id is `rid`


def run_join(out, c):
    be = open_engine(out, c)
    eok, info = be.engine_gates(out)
    w = P14.World(c)
    snb = be.load_snb14(c, w.persons)
    out.write("env", {"load_snb": snb})
    j = be.jpype
    System = j.JClass("java.lang.System")
    BM = j.JClass("com.arcadedb.query.postgresql.plan.join.BuildMemory")
    peaks = Peaks()
    peaks.init(j)
    pinned = System.getProperty(CAP_PROPERTY)
    rc = 0 if eok else 4
    for name, text in join_texts(w, c).items():
        for cap in JOIN_CAPS_MB:
            System.setProperty(CAP_PROPERTY, str(cap))
            read_back = int(BM.configuredCapBytes())
            peaks.reset()
            t0 = time.perf_counter_ns()
            try:
                rows = be.run_read("postgresql", text)
                err = None
            except Exception as e:      # noqa: BLE001
                rows, err = None, f"{type(e).__name__}: {str(e)[:300]}"
            ns = time.perf_counter_ns() - t0
            capped = err is not None and ("53200" in err or "holds more than" in err)
            out.write("join", {"stmt": name, "cap_mb": cap, "cap_bytes_read_back": read_back, "ok": err is None, "rows": rows, "capped_53200": capped, "error": err,
                               "ms": ns / 1e6, **peaks.read()})
            if err is not None and not capped:
                rc = max(rc, 6)
    System.setProperty(CAP_PROPERTY, str(pinned))
    out.gate("the join cap property is back at the pinned value", str(System.getProperty(CAP_PROPERTY)) == str(pinned), f"{System.getProperty(CAP_PROPERTY)} vs {pinned}")
    be.close()
    return rc


def main(argv):
    modes = ("smoke", "ref", "main", "idle-sql", "idle-pg", "join")
    if len(argv) != 3 or argv[1] not in modes:
        print(__doc__)
        return 2
    mode, root = argv[1], Path(argv[2])
    c = P14.cfg()
    P14.check_cfg(c)
    out = L.Out(root)
    S.env_record(out, mode, c)
    try:
        if mode in ("idle-sql", "idle-pg"):
            return run_idle(out, c, mode)
        if mode == "join":
            return run_join(out, c)
        install_main_hooks()
        ref_dir = Path(os.environ.get("PG13_REF_DIR", str(root / "ref")))
        rc = 0
        if mode in ("ref", "smoke"):
            rc = run_ref15(out, c, root / "ref")
            if mode == "ref" or rc:
                return rc
            ref_dir = root / "ref"
        return max(rc, S.run_main(out, c, ref_dir))
    except SystemExit as e:
        out.gate("stopped by a check", False, e.code)
        return 4
    except Exception:                   # noqa: BLE001
        out.write("env", {"traceback": traceback.format_exc()})
        traceback.print_exc()
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
