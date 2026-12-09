"""Reader of a pg15-dist run:  read15d.py <out-dir> [<ref-out-dir>]   (uv run python). Everything printed is computed from raw/*.jsonl.

THE FIGURES AND THEIR RULES (new figures; written before the first run; the pg14 verdicts are NOT changed or re-read here):
  statistic   for each task t and arm a, D_a(q) = the median over the measured rounds (the warm-up round is never read) of the percentile q (50 or 99) of the single
              calls of arm a's turn in that round, ns. The turn is the one of the timed pg14 design (same passes, same order of arms).
  ratio       P/S at q = D_P(q) / D_S(q); C/S and P/C likewise. No threshold: these are reported figures (the pg14 verdict of the same task stays the latency verdict).
  A/A control Z/S at q = D_Z(q) / D_S(q). p50: within 0.97 to 1.03 (the pg14 band). p99: within 0.90 to 1.10 (the control-rows band of pg13; a tail is noisier than a
              median; this band is new and was chosen before any run). Outside the band the ratios at that q are NOT READABLE for that task (numbers still printed).
  p99 needs calls: a p99 is read only when a turn has at least 1,000 single calls (t9 has 8: p50 only, and its p99 is printed as n/a).
  throughput  calls per second = calls of a turn over the sum of their times (mean of the rounds' medians); for t3 and t4 also scanned rows per second = persons / mean call time.
  peak heap   the sum over the heap pools of the pool's own peak of `used` since the previous turn (MemoryPoolMXBean peak counters, reset after every turn): an UPPER
              bound of the peak heap in use, garbage included. beside it the heap in use after a forced full collection at the end of each task block (live set, as pg14).
  peak RSS    VmHWM of the JVM process since the previous turn (reset by /proc/self/clear_refs). For a task block the S and Z turns share one reading (S+Z), and P and C each have their own.
  R server    PostgreSQL 18 only: the peak of anon (sum over the container's processes) plus shared (the largest RssShmem, counted once), sampled every 0.2 s in separate passes
              (`ref_mem`); the sampling never runs in a pass whose latency is read. R latency percentiles come from `ref_dist`, unsampled.
  idle        engine footprint (heap in use after full collections, RSS, loaded classes) in fresh JVMs: open, after the first native SQL statement, after the first and
              the second `postgresql` statement; three JVMs of each mode; the difference is idle-pg after_first_sql against idle-pg after_first_postgresql (same JVM).
  join cap    for each join statement and cap value in MiB: whether SQLSTATE 53200 was raised; the smallest passing cap is an upper bound of the join's build memory
              (the engine keeps no peak counter), and the peak heap during that statement is printed beside.
Exit status: 0 read, 3 a p50 A/A control left its band, 6 a figure is missing (a task without its arms)."""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

import pg14lib as P14

P50_BAND, P99_BAND = (0.97, 1.03), (0.90, 1.10)
MIN_CALLS_P99 = 1000


def jl(p):
    p = Path(p)
    return [json.loads(x) for x in p.read_text(encoding="utf-8").splitlines() if x.strip()] if p.exists() else []


def med(xs):
    xs = [x for x in xs if x is not None]
    return statistics.median(xs) if xs else None


def f(x, n=1, d=1e3):
    return "n/a" if x is None else f"{x / d:,.{n}f}"


def rat(a, b):
    return None if a is None or not b else a / b


def read(out, ref_out=None):
    out = Path(out)
    ref_out = Path(ref_out) if ref_out else out
    turns = [t for t in jl(out / "raw" / "turns.jsonl") if not t["warm"] and "dist" in t]
    env = jl(out / "raw" / "env.jsonl")
    persons = next((e["load_snb"]["persons"] for e in env if "load_snb" in e), None)
    D, calls, thr, hp, rss, gc_live = {}, {}, {}, {}, {}, {}
    for t in turns:
        k = (t["task"], t["arm"])
        D.setdefault(k, {50: [], 99: []})
        D[k][50].append(t["dist"]["p50"])
        D[k][99].append(t["dist"]["p99"])
        calls[k] = t["dist"]["n"]
        thr.setdefault(k, []).append(t["calls_per_s"])
        hp.setdefault(k, []).append(t.get("peak_heap_pools_bytes"))
        rss.setdefault(k, []).append(t.get("peak_rss_kb"))
    blocks = [b for b in jl(out / "raw" / "blocks.jsonl") if not b["warm"]]
    for b in blocks:
        gc_live.setdefault(b["task"], []).append(b["heap_used_after_gc"])
    refd = [r for r in jl(ref_out / "raw" / "ref_dist.jsonl") if not r["warm"]]
    R = {}
    for r in refd:
        R.setdefault(r["task"], {50: [], 99: [], "n": r["dist"]["n"], "cps": []})
        R[r["task"]][50].append(r["dist"]["p50"])
        R[r["task"]][99].append(r["dist"]["p99"])
        R[r["task"]]["cps"].append(r["calls_per_s"])
    rc, lines, verdict = 0, [], {"tasks": {}}

    def stat(t, a, q):
        return med(D[(t, a)][q]) if (t, a) in D else None

    lines.append("LATENCY DISTRIBUTION per task (single calls, microseconds; median over the measured rounds of each round's percentile; R = PostgreSQL 18 reference, unsampled)")
    lines.append(f"{'task':<5}{'calls/turn':>11}{'p50 P':>10}{'p50 S':>10}{'p50 Z':>10}{'p50 C':>10}{'p50 R':>10}{'P/S':>7}{'Z/S':>7}  p50 reading  |{'p99 P':>10}{'p99 S':>10}{'p99 Z':>10}{'p99 C':>10}{'p99 R':>10}{'P/S':>7}{'Z/S':>7}  p99 reading")
    for t in P14.TASK_IDS:
        n = calls.get((t, "S"))
        row, tv = f"{t:<5}{n if n is not None else 'n/a':>11}", {}
        if n is None:
            lines.append(row + "  NOT TIMED")
            rc = max(rc, 6) if turns else rc
            continue
        for q, band in ((50, P50_BAND), (99, P99_BAND)):
            use = q == 50 or n >= MIN_CALLS_P99
            v = {a: (stat(t, a, q) if use else None) for a in ("P", "S", "Z", "C")}
            v["R"] = med((R.get(t) or {}).get(q, [])) if use else None
            ps, zs = rat(v["P"], v["S"]), rat(v["Z"], v["S"])
            if not use:
                reading = "n/a (fewer than 1,000 calls)"
            elif zs is None:
                reading = "NOT READ"
            elif not band[0] <= zs <= band[1]:
                reading = f"NOT READABLE (control {zs:.3f} outside {band[0]} to {band[1]})"
                if q == 50:
                    rc = max(rc, 3)
            else:
                reading = "read"
            row += "".join(f"{f(v[a], 1 if q == 50 else 1):>10}" for a in ("P", "S", "Z", "C", "R")) + f"{'n/a' if ps is None else format(ps, '.3f'):>7}{'n/a' if zs is None else format(zs, '.3f'):>7}  {reading}"
            row += "  |" if q == 50 else ""
            tv[f"p{q}"] = {"P/S": ps, "Z/S": zs, "C/S": rat(v["C"], v["S"]), "P/C": rat(v["P"], v["C"]), "reading": reading, "us": {a: None if x is None else x / 1e3 for a, x in v.items()}}
        verdict["tasks"][t] = tv
        lines.append(row)
    lines += ["", "THROUGHPUT (calls per second; t3 and t4 also scanned rows per second = persons / mean call time)",
              f"{'task':<5}" + "".join(f"{a + ' calls/s':>14}" for a in ("P", "S", "Z", "C", "R")) + f"{'P scanned rows/s':>20}{'S scanned rows/s':>20}"]
    for t in P14.TASK_IDS:
        cells = []
        for a in ("P", "S", "Z", "C"):
            cells.append(med(thr.get((t, a), [])))
        cells.append(med((R.get(t) or {}).get("cps", [])))
        sc = ["", ""]
        if t in ("t3", "t4") and persons:
            for i, a in enumerate(("P", "S")):
                x = med(thr.get((t, a), []))
                sc[i] = "n/a" if x is None else f"{x * persons:,.0f}"
        lines.append(f"{t:<5}" + "".join(f"{'n/a' if x is None else format(x, ',.1f'):>14}" for x in cells) + f"{sc[0]:>20}{sc[1]:>20}")
    lines += ["", "PEAK MEMORY per task and arm (JVM arms: MiB, median over the measured rounds; S and Z share their block's reading; live = heap in use after a forced full collection at the end of the task block)",
              f"{'task':<5}" + "".join(f"{a + ' heap peak':>14}{a + ' RSS peak':>14}" for a in ("P", "S", "Z", "C")) + f"{'live heap':>12}"]
    for t in P14.TASK_IDS:
        cells = []
        for a in ("P", "S", "Z", "C"):
            h, r_ = med(hp.get((t, a), [])), med(rss.get((t, a), []))
            cells += ["n/a" if h is None else f"{h / 2**20:,.0f}", "n/a" if r_ is None else f"{r_ / 1024:,.0f}"]
        lv = med(gc_live.get(t, []))
        lines.append(f"{t:<5}" + "".join(f"{x:>14}" for x in cells) + f"{'n/a' if lv is None else format(lv / 2**20, ',.0f'):>12}")
    n_head = len(lines)
    refm = {r["task"]: r["server"] for r in jl(ref_out / "raw" / "ref_mem.jsonl")}
    lines += ["", "POSTGRESQL 18 SERVER (MiB: anon summed over processes + shared counted once; sampled every 0.2 s in separate passes; idle = before the passes)",
              f"{'task':<7}{'peak anon+shared':>18}{'peak anon':>12}{'peak shared':>13}{'sum VmHWM':>12}{'samples':>9}"]
    for t, s in refm.items():
        if not s:
            lines.append(f"{t:<7}no sample")
            continue
        if t == "idle":
            lines.append(f"{t:<7}{(s['anon_kb'] + s['shared_kb']) / 1024:>18,.0f}{s['anon_kb'] / 1024:>12,.0f}{s['shared_kb'] / 1024:>13,.0f}{s['hwm_kb_sum'] / 1024:>12,.0f}{1:>9}")
        elif s.get("samples"):
            lines.append(f"{t:<7}{s['peak_anon_plus_shared_kb'] / 1024:>18,.0f}{s['peak_anon_kb'] / 1024:>12,.0f}{s['peak_shared_kb'] / 1024:>13,.0f}{s['peak_hwm_sum_kb'] / 1024:>12,.0f}{s['samples']:>9}")
        else:
            lines.append(f"{t:<7}no sample ({s})")
    idle = jl(out / "raw" / "idle.jsonl")
    if idle:
        lines += ["", "IDLE FOOTPRINT of the engine (fresh JVM each; heap in use after full collections, MiB; RSS MiB; classes loaded)",
                  f"{'mode':<10}{'point':<24}{'heap':>8}{'RSS':>8}{'classes':>9}{'threads':>9}"]
        for r in idle:
            for p in ("open", "after_first_sql", "after_first_postgresql", "after_second_postgresql"):
                if p in r:
                    x = r[p]
                    lines.append(f"{r['mode']:<10}{p:<24}{x['heap_used'] / 2**20:>8,.1f}{x['rss_kb'] / 1024:>8,.0f}{x['classes_loaded']:>9}{x['threads']:>9}")
        pg = [r for r in idle if r["mode"] == "idle-pg" and "after_first_postgresql" in r]
        if pg:
            dh = med([r["after_first_postgresql"]["heap_used"] - r["after_first_sql"]["heap_used"] for r in pg])
            dc = med([r["after_first_postgresql"]["classes_loaded"] - r["after_first_sql"]["classes_loaded"] for r in pg])
            dr = med([r["after_first_postgresql"]["rss_kb"] - r["after_first_sql"]["rss_kb"] for r in pg])
            lines.append(f"first `postgresql` statement adds (median of {len(pg)} JVMs): heap {dh / 2**20:,.1f} MiB, RSS {dr / 1024:,.1f} MiB, {dc} classes")
            verdict["idle_pg_adds"] = {"heap_bytes": dh, "rss_kb": dr, "classes": dc}
    join = jl(out / "raw" / "join.jsonl")
    if join:
        lines += ["", "JOIN MEMORY against the cap (SQLSTATE 53200 raised = the build side exceeded the cap; the engine keeps no peak counter, so the smallest passing cap bounds the peak from above)",
                  f"{'statement':<10}{'smallest cap passing (MiB)':>28}{'largest cap failing (MiB)':>27}{'peak heap during the statement at the smallest passing cap (MiB)':>68}"]
        for s in sorted({r["stmt"] for r in join}):
            rs = [r for r in join if r["stmt"] == s]
            ok = [r for r in rs if r["ok"]]
            bad = [r for r in rs if r["capped_53200"]]
            other = [r for r in rs if not r["ok"] and not r["capped_53200"]]
            lo = min(ok, key=lambda r: r["cap_mb"]) if ok else None
            lines.append(f"{s:<10}{(str(lo['cap_mb']) if lo else 'none'):>28}{(str(max(r['cap_mb'] for r in bad)) if bad else 'none'):>27}"
                         f"{(format(lo['peak_heap_pools_bytes'] / 2**20, ',.0f') if lo else 'n/a'):>68}" + (f"  OTHER ERRORS {len(other)}: {other[0]['error']}" if other else ""))
            if other:
                rc = max(rc, 6)
    if not turns:
        lines[:n_head] = ["(no timed turns in this run: the latency, throughput and memory tables belong to the main and smoke labels)", ""]
    (out / "verdict.json").write_text(json.dumps(verdict, indent=1, sort_keys=True, default=str), encoding="utf-8")
    return rc, "\n".join(lines)


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3):
        print(__doc__)
        sys.exit(2)
    code, text = read(*sys.argv[1:])
    print(text)
    sys.exit(code)
