"""mem_calibration.py <main dir> [<out json>]   (uv run --no-project --python 3.12 python build/mem_calibration.py ...)

The laptop calibration of the memory reading's A/A band. <main dir> is the output folder of ONE local run of the pg14-main label at the registered scale (PG14_LOCAL=1 through
smoke_local.sh pg14-ref and then pg14-main: sf1, 200 values a task, the registered passes, 1 warm-up and 5 measured rounds, never a result). From raw/turns.jsonl it takes, per task and
measured round, Z/S of the allocation per call (the calling thread) and Z/S of the call time, the same two for P/S and C/S (reported as calibration only), the other threads' share and the
cost of the instrument; from raw/env.jsonl the probe; from raw/blocks.jsonl the process figures. Everything printed or written is computed from the raw files; nothing is typed.
"""
from __future__ import annotations

import datetime
import json
import os
import sys
from pathlib import Path

os.environ.setdefault("PG13_TRAVERSAL_MODEL", "bound-start")
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "study" / "pg14-src2"))
import pg13lib as L  # noqa: E402
import pg14lib as P14  # noqa: E402


def rd(d, n):
    return L.read_jsonl(Path(d) / "raw" / f"{n}.jsonl")


def main():
    d = Path(sys.argv[1])
    out_json = sys.argv[2] if len(sys.argv) > 2 else None
    turns = [r for r in rd(d, "turns") if not r["warm"]]
    env = rd(d, "env")
    probe = next((e["mem_probe"] for e in env if "mem_probe" in e), {})
    blocks = [b for b in rd(d, "blocks") if not b["warm"]]
    res = {"dir": str(d), "probe": probe, "tasks": {}}
    for t in P14.TASK_IDS:
        rows = [r for r in turns if r["task"] == t]
        if not rows:
            continue
        a, ns, oth = {}, {}, {}
        for r in rows:
            a.setdefault(r["arm"], {})[r["round"]] = r["alloc_mean_bytes"]
            ns.setdefault(r["arm"], {})[r["round"]] = r["mean_ns"]
            oth.setdefault(r["arm"], {})[r["round"]] = r["others_mean_bytes"]
        rounds = sorted(a["S"])
        zs_a = [a["Z"][r] / a["S"][r] for r in rounds]
        zs_t = [ns["Z"][r] / ns["S"][r] for r in rounds]
        med = lambda x: L.median(list(x.values()))                                  # noqa: E731
        M = {k: med(v) for k, v in a.items()}
        O = {k: med(v) for k, v in oth.items()}
        res["tasks"][t] = {
            "rounds": len(rounds), "calls_per_turn": rows[0]["calls"], "A_bytes": M, "other_bytes": O,
            "other_share_max": max(O[k] / (M[k] + O[k]) for k in M if M[k] + O[k] > 0),
            "Z/S alloc per round": zs_a, "Z/S alloc median": L.median(zs_a), "Z/S time per round": zs_t, "Z/S time median": L.median(zs_t),
            "Z/S alloc of the medians": M["Z"] / M["S"], "P/S alloc": M["P"] / M["S"], "C/S alloc": M["C"] / M["S"] if "C" in M else None,
            "P/S time": med(ns["P"]) / med(ns["S"]), "alloc per call of S relative to the null offset": M["S"] / max(1.0, probe.get("null_pair_bytes_median") or 1.0),
            "alloc_min_call_bytes_min": min(r["alloc_min_call_bytes"] for r in rows),
        }
    devs_a = [abs(x - 1) for v in res["tasks"].values() for x in v["Z/S alloc per round"]]
    devs_t = [abs(x - 1) for v in res["tasks"].values() for x in v["Z/S time per round"]]
    med_dev_a = [abs(v["Z/S alloc of the medians"] - 1) for v in res["tasks"].values()]
    all_a = [x for v in res["tasks"].values() for x in v["Z/S alloc per round"]]
    all_t = [x for v in res["tasks"].values() for x in v["Z/S time per round"]]
    shares = {t: v["other_share_max"] for t, v in res["tasks"].items()}
    parse = "%Y-%m-%dT%H:%M:%S%z"
    stamp = lambda key: next(datetime.datetime.strptime(e[key], parse).timestamp() for e in env if key in e)       # noqa: E731
    res["wall_s"] = stamp("finished") - stamp("started")
    n_rounds = len({r["round"] for r in turns})
    res["extra_s_per_round"] = sum(2 * r["calls"] * (probe.get("read_ns_median") or 0) + 2 * r["passes"] * (probe.get("others_sample_ns_median") or 0) for r in turns) / 1e9 / n_rounds
    all_blocks = rd(d, "blocks")
    res["forced_gc_n"], res["forced_gc_s"] = len(all_blocks), sum(b["gc_forced_s"] for b in all_blocks)
    res["summary"] = {"values": len(devs_a), "max_dev_alloc_per_round": max(devs_a), "max_dev_time_per_round": max(devs_t),
                      "min_ratio_alloc": min(all_a), "max_ratio_alloc": max(all_a), "min_ratio_time": min(all_t), "max_ratio_time": max(all_t),
                      "max_other_share": max(shares.values()), "max_other_share_task": max(shares, key=shares.get),
                      "max_dev_alloc_of_medians": max(med_dev_a), "tasks_with_a_round_outside_band": sorted(t for t, v in res["tasks"].items()
                                                                                                          if any(abs(x - 1) > P14.MEM_AA_BAND for x in v["Z/S alloc per round"])),
                      "band": P14.MEM_AA_BAND}
    res["process"] = {t: {"hwm_kb_median": L.median([b["hwm_kb"] for b in blocks if b["task"] == t]),
                          "heap_used_after_gc_median": L.median([b["heap_used_after_gc"] for b in blocks if b["task"] == t]),
                          "rss_kb_after_gc_median": L.median([b["rss_kb_after_gc"] for b in blocks if b["task"] == t]),
                          "hwm_reset_all": all(b["hwm_reset"] for b in blocks if b["task"] == t),
                          "forced_gc_s_median": L.median([b["gc_forced_s"] for b in blocks if b["task"] == t])} for t in res["tasks"]}
    print(f"{'task':<5}{'A_S B/call':>12}{'A_P B':>12}{'A_C B':>12}{'other %':>9}{'Z/S alloc (5 rounds)':>46}{'Z/S time (5 rounds)':>46}")
    for t, v in res["tasks"].items():
        print(f"{t:<5}{v['A_bytes']['S']:>12,.0f}{v['A_bytes']['P']:>12,.0f}{v['A_bytes'].get('C', 0):>12,.0f}{v['other_share_max'] * 100:>8.1f}%"
              f"{'  ' + ' '.join(f'{x:.4f}' for x in v['Z/S alloc per round']):>46}{'  ' + ' '.join(f'{x:.3f}' for x in v['Z/S time per round']):>46}")
    print(json.dumps(res["summary"]))
    print(json.dumps(res["probe"]))
    if out_json:
        Path(out_json).write_text(json.dumps(res, indent=1, sort_keys=True, default=str), encoding="utf-8")


if __name__ == "__main__":
    main()
