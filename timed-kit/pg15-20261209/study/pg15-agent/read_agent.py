"""read_agent.py <main-out> <ref-out>: the tables of part 4 (parity, latency p50 and p99, S/C ratios with the A/A control, memory). Reads the raw files only."""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

import pg13lib as L


def pct(xs, q):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(round(q * (len(xs) - 1))))]


def collect(out):
    d = {}
    for r in L.read_jsonl(Path(out) / "raw" / "calls.jsonl"):
        if r["warm"]:
            continue
        d.setdefault((r["unit"], r["arm"]), {}).setdefault(r["round"], []).extend(r["ns"])
    return d


def stat(rounds):
    allns = [x for v in rounds.values() for x in v]
    means = [statistics.fmean(v) for v in rounds.values()]
    return {"p50_us": pct(allns, 0.5) / 1e3, "p99_us": pct(allns, 0.99) / 1e3, "median_round_mean_us": statistics.median(means) / 1e3, "n": len(allns)}


def main(argv):
    out, ref = Path(argv[1]), Path(argv[2])
    par = json.loads((out / "parity.json").read_text()) if (out / "parity.json").exists() else {}
    m, rr = collect(out), collect(ref)
    lines, verdict = [], {"parity": par, "units": {}}
    lines.append("PARITY (ran and equal / ran but differ / refused), per statement id")
    for k in sorted(par):
        v = par[k]
        lines.append(f"{k:8} {v['parity']:10} {v.get('error') or v.get('pg_error') or v.get('detail', '')}"[:200])
    lines.append("")
    lines.append(f"{'unit':8}{'P p50 us':>11}{'P p99 us':>11}{'R p50 us':>11}{'R p99 us':>11}{'P/R p50':>9}{'S p50':>10}{'C p50':>10}{'P/S':>7}{'P/C':>7}{'C/S':>7}{'Z/S':>7}  reading")
    for unit in sorted({u for u, _ in m}):
        P, R = m.get((unit, "P")), rr.get((unit, "R"))
        S_, Z_, C_ = m.get((unit, "S")), m.get((unit, "Z")), m.get((unit, "C"))
        sp, sr = stat(P) if P else None, stat(R) if R else None
        row = {"P": sp, "R": sr}
        f = lambda x: f"{x:.1f}" if x is not None else "-"  # noqa: E731
        pr = sp["p50_us"] / sr["p50_us"] if sp and sr else None
        reading = ""
        ps = pc = cs = zs = None
        if S_ and Z_ and C_:
            ss, cc = stat(S_), stat(C_)
            ms = {k: statistics.median([statistics.fmean(v) for v in x.values()]) for k, x in (("S", S_), ("Z", Z_), ("C", C_), ("P", P))}
            zs, ps, pc, cs = ms["Z"] / ms["S"], ms["P"] / ms["S"], ms["P"] / ms["C"], ms["C"] / ms["S"]
            reading = "ratios readable" if L.AA_BAND and 1 - L.AA_BAND <= zs <= 1 + L.AA_BAND else "A/A OUT OF BAND: S/C ratios not read"
            row.update({"S": ss, "C": cc, "Z/S": zs})
            if not (1 - L.AA_BAND <= zs <= 1 + L.AA_BAND):
                ps = pc = cs = None
        else:
            ss = cc = None
        g = lambda x: f"{x:.3f}" if x is not None else "-"  # noqa: E731
        lines.append(f"{unit:8}{f(sp and sp['p50_us']):>11}{f(sp and sp['p99_us']):>11}{f(sr and sr['p50_us']):>11}{f(sr and sr['p99_us']):>11}{g(pr):>9}"
                     f"{f(ss and ss['p50_us']):>10}{f(cc and cc['p50_us']):>10}{g(ps):>7}{g(pc):>7}{g(cs):>7}{g(zs):>7}  {reading}")
        verdict["units"][unit] = row
    lines.append("")
    lines.append("MEMORY (separate passes, never inside a timed round)")
    for r in L.read_jsonl(out / "raw" / "mem.jsonl") + L.read_jsonl(ref / "raw" / "mem.jsonl"):
        lines.append(json.dumps(r, sort_keys=True))
    lines.append("P/R is PostgreSQL's reference run on the same cores in another phase, a reference point and never a claim. The join memory peak against its cap (SQLSTATE 53200) has no engine counter: a statement that hit the cap shows as an error in the parity table.")
    text = "\n".join(lines)
    (out / "verdict.json").write_text(json.dumps(verdict, sort_keys=True, indent=1), encoding="utf-8")
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
