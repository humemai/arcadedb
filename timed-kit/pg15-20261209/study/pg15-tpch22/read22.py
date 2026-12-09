"""read22.py <out-dir> [<ref-out-dir>]: the tables of the pg15 TPC-H study, from the raw files of one run (and of the reference run). Writes verdict.json.

Parity (not timed): per query equal / differ / refused / timeout. Timing: P the `postgresql` language, Z the same text again (the A/A control). For a query that was timed,
M_a is the median over the measured rounds of the one call of arm a; the control M_Z / M_P has to lie in 0.97 to 1.03 or the query is NOT READABLE (the figure is printed).
P/R (R PostgreSQL 18, another process, a reference point) has no threshold. Exit status 3 when a timed query's control is outside its band, 6 when a query was refused, differed or timed out."""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

import pg13lib as L

QN = [f"q{n:02d}" for n in range(1, 23)]


def latest(rows, key="q"):
    d = {}
    for r in rows:
        d[r[key]] = r
    return d


def med(xs):
    return statistics.median(xs) if xs else None


def main(argv):
    out = Path(argv[1])
    ref_out = Path(argv[2]) if len(argv) > 2 else out
    par = latest(L.read_jsonl(out / "raw" / "parity.jsonl"))
    lines, verdict, rc = [], {"queries": {}}, 0
    if par:
        lines += ["PARITY (not timed): the 22 TPC-H queries unchanged on the `postgresql` language against PostgreSQL 18", f"{'query':<6}{'class':<10}{'engine s':>9}  detail"]
        for q in QN:
            r = par.get(q)
            if r is None:
                lines.append(f"{q:<6}{'-':<10}")
                continue
            extra = f" | at {r['retry']['cap_mib']} MiB join cap: {r['retry']['class']} {r['retry']['detail'][:60]}" if r.get("retry") else ""
            lines.append(f"{q:<6}{r['class']:<10}{r['s']:>9.2f}  {r['detail'][:110]}{extra}")
            verdict["queries"][q] = {"parity": r["class"], "detail": r["detail"]}
            if r["class"] != "equal":
                rc = 6
        counts = {k: sum(1 for r in par.values() if r["class"] == k) for k in ("equal", "differ", "refused", "timeout", "not-run", "no-reference")}
        lines.append(f"counts {counts}")
    tp = L.read_jsonl(out / "raw" / "tpch.jsonl")
    if tp:
        refrows = L.read_jsonl(ref_out / "raw" / "ref_timing.jsonl")
        mem = latest(L.read_jsonl(out / "raw" / "mem.jsonl"))
        refmem = latest(L.read_jsonl(ref_out / "raw" / "ref_mem.jsonl"))
        cap = latest(L.read_jsonl(out / "raw" / "cap.jsonl"))
        lines += ["", "TIMED (median over the measured rounds of one call, ms; Z/P is the A/A control and has to be 0.97 to 1.03; P/R has no threshold)",
                  f"{'query':<6}{'P ms':>12}{'Z ms':>12}{'R ms':>12}{'Z/P':>8}{'P/R':>8}  reading     rounds P (ms)"]
        for q in QN:
            p = [r["ns"] / 1e6 for r in tp if r["q"] == q and r["arm"] == "P" and not r["warm"]]
            z = [r["ns"] / 1e6 for r in tp if r["q"] == q and r["arm"] == "Z" and not r["warm"]]
            rr = [r["ns"] / 1e6 for r in refrows if r["q"] == q and not r["warm"]]
            if not p:
                continue
            mp, mz, mr = med(p), med(z), med(rr)
            zp = mz / mp
            ok = abs(zp - 1) <= L.AA_BAND
            if not ok:
                rc = max(rc, 3)
            verdict["queries"].setdefault(q, {}).update({"P_ms": mp, "Z_ms": mz, "R_ms": mr, "Z/P": zp, "P/R": (mp / mr if mr else None), "readable": ok})
            lines.append(f"{q:<6}{mp:>12.1f}{mz:>12.1f}{(mr or float('nan')):>12.1f}{zp:>8.3f}{(mp / mr if mr else float('nan')):>8.2f}  {'read' if ok else 'NOT READABLE'}  "
                         + " ".join(f"{x:.0f}" for x in p))
        lines += ["", "MEMORY (separate passes, never read as a time): engine peak heap (sum of the heap pools' peaks after a reset, garbage included) and peak RSS (VmHWM after a reset), MiB;",
                  "PostgreSQL 18 container: peak of cgroup memory.current minus its level before the query (the tmpfs data directory and page cache are in the level), MiB; smallest join cap (MiB) that ran",
                  f"{'query':<6}{'heap MiB':>10}{'rss MiB':>10}{'R delta MiB':>13}{'cap MiB':>9}"]
        for q in QN:
            m, rm, cp = mem.get(q), refmem.get(q), cap.get(q)
            if not m:
                continue
            d = (rm["peak_bytes"] - rm["base_bytes"]) / 1048576 if rm and rm.get("peak_bytes") is not None and rm.get("base_bytes") is not None else float("nan")
            lines.append(f"{q:<6}{m['heap_peak_bytes'] / 1048576:>10.0f}{m['rss_peak_kb'] / 1024:>10.0f}{d:>13.0f}{str((cp or {}).get('smallest_cap_mib_that_runs')):>9}")
            verdict["queries"].setdefault(q, {}).update({"heap_mib": m["heap_peak_bytes"] / 1048576, "rss_mib": m["rss_peak_kb"] / 1024, "R_delta_mib": d, "cap_mib": (cp or {}).get("smallest_cap_mib_that_runs")})
    gates = L.read_jsonl(out / "raw" / "gates.jsonl")
    bad = [g for g in gates if not g["ok"]]
    lines += ["", f"gates {len(gates) - len(bad)} of {len(gates)} ok"] + [f"GATE FAIL {g['name']}: {g['detail'][:200]}" for g in bad]
    if bad:
        rc = max(rc, 4)
    (out / "verdict.json").write_text(json.dumps({**verdict, "status": rc}, sort_keys=True, indent=1), encoding="utf-8")
    print("\n".join(lines))
    return rc


if __name__ == "__main__":
    sys.exit(main(sys.argv))
