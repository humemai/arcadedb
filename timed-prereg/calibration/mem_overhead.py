"""mem_overhead.py <out json>   (run in the environment of a study run: the arm of a local run on PYTHONPATH, then study/pg14-src2; see the amendment)

Does the memory reading's instrument change the call time it sits beside? One JVM, the registered data (sf1, 9,892 persons), the native SQL arm only. Passes of the same task alternate
between the pass of the study as amended (the two reads of the allocation counter around each call, outside the timed window, and a sample of the other threads around the pass) and
the pass of the first registration (no reads); the order inside a repetition is on, off, off, on, off, on, on, off (balanced), and the figure of an arm in a repetition is the mean wall
time of one call, as in the study. The first repetition is a warm-up and is not read. Task t1 (a lookup of about 30 microseconds, where a read would show most), t4 (a scan of about
1 ms) and t7 (an UPDATE and its commit). The result is a ratio on/off per task, with the five repetitions. Nothing here is a result of the study; it is the check of the instrument.
"""
from __future__ import annotations

import json
import os
import shutil
import sys
import tempfile
import time
from pathlib import Path

os.environ.setdefault("PG13_TRAVERSAL_MODEL", "bound-start")
import backend_arcade14 as B14  # noqa: E402
import pg13lib as L  # noqa: E402
import pg14lib as P14  # noqa: E402
import study14 as S14  # noqa: E402

REPS = 6                         # repetitions; the first is a warm-up and is not read
CYCLES = {"t1": 6, "t4": 2, "t7": 2}       # cycles of eight passes (four with the reads, four without) in a repetition
ORDER = "on off off on off on on off".split()


def do_pass_first(be, w, t, arm, r, j, cache):
    """The pass of the first registration: the loop of study14.do_pass before the amendment (no reads of the allocation counter)."""
    if P14.TASKS[t]["kind"] == "read":
        units, run, cleanup = cache[(t, arm)], be.run_read, None
    else:
        units, cleanup = P14.write_pass(w, t, arm, P14.MEM[arm], r, j)
        run = be.run_write
    ns, rows = [], 0
    for lg, tx in units:
        t0 = time.perf_counter_ns()
        rows += run(lg, tx)
        ns.append(time.perf_counter_ns() - t0)
    if cleanup:
        be.run_plain(*cleanup)
    return ns, rows


def main():
    out = Path(sys.argv[1])
    c = P14.cfg()
    P14.check_cfg(c)
    w = P14.World(c)
    scratch = Path(tempfile.mkdtemp(prefix="pg14-overhead-", dir=os.environ.get("PG14_SCRATCH", tempfile.gettempdir())))     # the database of this check, removed below
    be = B14.Arcade14(c, scratch, os.environ["PG13_ENGINE_JAR_IN_ARM"])
    be.create("snb")
    be.load_snb14(c, w.persons)
    be.create_mem(P14.MEM["S"], w.persons)
    probe = be.mem_setup()
    if hasattr(be, "cpu_setup"):          # study pg14-src3 and later: the CPU clock and the per-pass reads of the process are part of the pass
        probe["cpu"] = be.cpu_setup()
    if not probe.get("ok"):
        raise SystemExit(f"the allocation counter is not usable: {probe}")
    cache = {(t, "S"): P14.read_pass_texts(w, t, "S") for t in P14.READ_TASKS}
    res = {"probe": probe, "tasks": {}, "reps_read": REPS - 1}
    for t in CYCLES:
        reps, allp = [], {"on": [], "off": []}
        for rep in range(REPS):
            ns = {"on": [], "off": []}
            for j, variant in enumerate(ORDER * CYCLES[t]):
                if variant == "on":
                    one = S14.do_pass(be, w, t, "S", rep, j, cache)[0]
                else:
                    one = do_pass_first(be, w, t, "S", rep, j, cache)[0]
                ns[variant].append(sum(one) / len(one))
                if rep > 0:
                    allp[variant].append(sum(one) / len(one))
            reps.append({v: sum(x) / len(x) for v, x in ns.items()})
        read = reps[1:]
        ratios = [r["on"] / r["off"] for r in read]
        res["tasks"][t] = {"on_ns": [r["on"] for r in read], "off_ns": [r["off"] for r in read], "on/off per repetition": ratios, "on/off median": L.median(ratios),
                           "extra_ns_per_call_median": L.median([r["on"] - r["off"] for r in read]), "passes_per_variant": 4 * CYCLES[t],
                           "pass median on/off": L.median(allp["on"]) / L.median(allp["off"]), "passes_read_per_variant": len(allp["on"]),
                           "pass median off_ns": L.median(allp["off"]), "pass median extra_ns": L.median(allp["on"]) - L.median(allp["off"])}
        print(t, f"on/off {L.median(ratios):.4f}  ({', '.join(f'{x:.4f}' for x in ratios)})  off {L.median([r['off'] for r in read]) / 1e3:,.1f} us  extra {L.median([r['on'] - r['off'] for r in read]):,.0f} ns; pass medians on/off {res['tasks'][t]['pass median on/off']:.4f} over {len(allp['on'])} passes each", flush=True)
    be.close()
    shutil.rmtree(scratch)
    out.write_text(json.dumps(res, indent=1, sort_keys=True), encoding="utf-8")


if __name__ == "__main__":
    main()
