"""disk_cpu_calibration.py <main dir> [<out json>]   (uv run --no-project --python 3.12 python build/disk_cpu_calibration.py ...)

The laptop calibration of the CPU and write readings (the second amendment). <main dir> is the output folder of ONE local run of the pg14-main label of study pg14-head3 at the
registered scale (PG14_LOCAL=1 through smoke_local.sh: sf1, 200 values a task, the registered passes, 1 warm-up and 5 measured rounds, never a result). From raw/turns.jsonl:
per task and measured round Z/S of the CPU time the calling thread used per call (the null pair subtracted) and of the bytes passed to write calls per call (wchar, t6 to t9),
the share of the process's CPU that is not the calling thread's, cores busy; from raw/blocks.jsonl the load and disk of each task block and the size of the database folder.
The bands are set by RULES that are fixed here before the numbers are looked at, and written into the amendment:
  band of a control      the smallest of 0.03, 0.05, 0.10, 0.15, 0.20, 0.30 that is at least the largest distance of Z/S from 1 seen in the run (per task and round)
  off-thread limit       the smallest of 0.10, 0.20, 0.30, 0.50, 0.75 that is at least 1.25 times the largest share seen in the arms S and Z (native SQL, no extra threads of its own)
Everything printed or written is computed from the raw files; nothing is typed.
"""
from __future__ import annotations

import datetime
import json
import os
import sys
from pathlib import Path

os.environ.setdefault("PG13_TRAVERSAL_MODEL", "bound-start")
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "study" / "pg14-src3"))
import pg13lib as L  # noqa: E402
import pg14lib as P14  # noqa: E402

BANDS = (0.03, 0.05, 0.10, 0.15, 0.20, 0.30)
LIMITS = (0.10, 0.20, 0.30, 0.50, 0.75)


def rd(d, n):
    return L.read_jsonl(Path(d) / "raw" / f"{n}.jsonl")


def first_at_least(options, x):
    return next((o for o in options if o >= x - 1e-12), None)


def main():
    d = Path(sys.argv[1])
    out_json = sys.argv[2] if len(sys.argv) > 2 else None
    turns = [r for r in rd(d, "turns") if not r["warm"]]
    env = rd(d, "env")
    blocks_all = rd(d, "blocks")
    blocks = [b for b in blocks_all if not b["warm"]]
    cpu_probe = next((e["cpu_probe"] for e in env if "cpu_probe" in e), {})
    disk_probe = next((e["disk_probe"] for e in env if "disk_probe" in e), {})
    null_ns = cpu_probe.get("null_pair_cpu_ns_median", 0.0)
    res = {"dir": str(d), "cpu_probe": cpu_probe, "disk_probe": disk_probe, "tasks": {}, "blocks": {}}
    for t in P14.TASK_IDS:
        rows = [r for r in turns if r["task"] == t]
        if not rows:
            continue
        x, w, wb, share, busy, pcall = {}, {}, {}, {}, {}, {}
        for r in rows:
            a, k = r["arm"], r["round"]
            x.setdefault(a, {})[k] = max(r["cpu_mean_ns"] - null_ns, 0.0)
            w.setdefault(a, {})[k] = r["io_per_call"]["wchar"]
            wb.setdefault(a, {})[k] = r["io_per_call"]["write_bytes"]
            share.setdefault(a, {})[k] = max(0.0, r["proc_cpu_pass_ns"] - r["thr_cpu_pass_ns"]) / r["proc_cpu_pass_ns"]
            busy.setdefault(a, {})[k] = r["proc_cpu_pass_ns"] / r["pass_wall_ns"]
            pcall.setdefault(a, {})[k] = r["proc_cpu_pass_ns"] / r["calls"]
        rounds = sorted(x["S"])
        med = lambda v: L.median(list(v.values()))                                  # noqa: E731
        zs = lambda v: [v["Z"][r] / v["S"][r] for r in rounds]                      # noqa: E731
        t_res = {"rounds": len(rounds), "calls_per_turn": rows[0]["calls"], "X_ns": {a: med(v) for a, v in x.items()}, "Z/S cpu per round": zs(x),
                 "Z/S cpu of the medians": med(x["Z"]) / med(x["S"]), "P/S cpu": med(x["P"]) / med(x["S"]), "C/S cpu": med(x["C"]) / med(x["S"]),
                 "other_share": {a: med(v) for a, v in share.items()}, "cores_busy": {a: med(v) for a, v in busy.items()}, "proc_cpu_per_call_ns": {a: med(v) for a, v in pcall.items()},
                 "P/S cpu all threads": med(pcall["P"]) / med(pcall["S"])}
        if t in P14.WRITE_TASKS:
            t_res.update({"W_bytes": {a: med(v) for a, v in w.items()}, "Z/S write per round": zs(w), "Z/S write of the medians": med(w["Z"]) / med(w["S"]), "P/S write": med(w["P"]) / med(w["S"]),
                          "C/S write": med(w["C"]) / med(w["S"]), "Z/S storage write_bytes per round": zs(wb) if all(v > 0 for a in wb for v in wb[a].values()) else None,
                          "syscw_per_call": {a: L.median([r["io_per_call"]["syscw"] for r in rows if r["arm"] == a]) for a in x}})
        res["tasks"][t] = t_res
    dev_cpu = [abs(v - 1) for t in res["tasks"].values() for v in t["Z/S cpu per round"]]
    dev_w = [abs(v - 1) for t in res["tasks"].values() for v in t.get("Z/S write per round", [])]
    dev_wb = [abs(v - 1) for t in res["tasks"].values() for v in (t.get("Z/S storage write_bytes per round") or [])]
    sz_share = max(t["other_share"][a] for t in res["tasks"].values() for a in ("S", "Z"))
    all_share = {t: max(v["other_share"].values()) for t, v in res["tasks"].items()}
    res["summary"] = {
        "cpu": {"values": len(dev_cpu), "max_dev": max(dev_cpu), "max_dev_of_medians": max(abs(t["Z/S cpu of the medians"] - 1) for t in res["tasks"].values()),
                "min_ratio": min(v for t in res["tasks"].values() for v in t["Z/S cpu per round"]),
                "max_ratio": max(v for t in res["tasks"].values() for v in t["Z/S cpu per round"]), "band": first_at_least(BANDS, max(dev_cpu))},
        "write": {"values": len(dev_w), "max_dev": max(dev_w), "max_dev_of_medians": max(abs(t["Z/S write of the medians"] - 1) for t in res["tasks"].values() if "Z/S write per round" in t),
                  "min_ratio": min(v for t in res["tasks"].values() for v in t.get("Z/S write per round", [])), "max_ratio": max(v for t in res["tasks"].values() for v in t.get("Z/S write per round", [])),
                  "max_dev_by_task": {t: max(abs(v - 1) for v in tv["Z/S write per round"]) for t, tv in res["tasks"].items() if "Z/S write per round" in tv},
                  "band": first_at_least(BANDS, max(abs(v - 1) for t in ("t6", "t7", "t8") for v in res["tasks"][t]["Z/S write per round"])),
                  "band_batch": first_at_least(BANDS, max(abs(v - 1) for v in res["tasks"]["t9"]["Z/S write per round"])),
                  "max_dev_storage_write_bytes": max(dev_wb) if dev_wb else None},
        "offthread": {"max_share_S_Z": sz_share, "max_share_any_arm": max(all_share.values()), "max_share_task": max(all_share, key=all_share.get), "limit": first_at_least(LIMITS, 1.25 * sz_share)},
        "idle_cores_busy_1s": cpu_probe.get("idle_cores_busy_1s"), "null_pair_cpu_ns": null_ns}
    parse = "%Y-%m-%dT%H:%M:%S%z"
    stamp = lambda key: next(datetime.datetime.strptime(e[key], parse).timestamp() for e in env if key in e)       # noqa: E731
    res["wall_s"] = stamp("finished") - stamp("started")
    for t in res["tasks"]:
        b = [x for x in blocks if x["task"] == t]
        mi = lambda k: L.median([x["io"].get(k, 0) for x in b])                    # noqa: E731
        res["blocks"][t] = {"wall_s": L.median([x["wall_s"] for x in b]), "cpu_s": L.median([x["cpu_s"] for x in b]), "cores_busy": L.median([x["cpu_s"] / x["wall_s"] for x in b]),
                            "read_bytes": mi("read_bytes"), "write_bytes": mi("write_bytes"), "wchar": mi("wchar"), "rchar": mi("rchar"), "syscw": mi("syscw"),
                            "db_disk_before": L.median([x["db_disk_before"] for x in b]), "db_disk_after": L.median([x["db_disk_after"] for x in b])}
    spans = []
    for r in sorted({x["round"] for x in blocks}):
        t6 = next(x for x in blocks if x["task"] == "t6" and x["round"] == r)
        t9 = next(x for x in blocks if x["task"] == "t9" and x["round"] == r)
        spans.append({"round": r, "disk_before": t6["db_disk_before"], "disk_after": t9["db_disk_after"], "apparent_before": t6["db_apparent_before"], "apparent_after": t9["db_apparent_after"]})
    res["db_spans"] = spans
    first = next(x for x in blocks_all if x["task"] == "t1" and x["round"] == 0)
    last = blocks_all[-1]
    res["db_total"] = {"disk_start": first["db_disk_before"], "disk_end": last["db_disk_after"], "files_end": last["db_files_after"]}
    s = res["summary"]
    print(f"{'task':<5}{'X_S us':>9}{'X_P us':>9}{'other cpu% S/P':>16}{'busy S':>8}{'Z/S cpu (5 rounds)':>44}{'W_S B':>12}{'Z/S wchar (5 rounds)':>44}")
    for t, v in res["tasks"].items():
        print(f"{t:<5}{v['X_ns']['S'] / 1e3:>9.1f}{v['X_ns']['P'] / 1e3:>9.1f}{v['other_share']['S'] * 100:>9.0f}/{v['other_share']['P'] * 100:<5.0f}{v['cores_busy']['S']:>8.2f}  "
              f"{' '.join(f'{z:.3f}' for z in v['Z/S cpu per round']):>42}{v.get('W_bytes', {}).get('S', 0):>12,.0f}  {' '.join(f'{z:.4f}' for z in v.get('Z/S write per round', [])):>42}")
    print(json.dumps(s, sort_keys=True))
    if out_json:
        Path(out_json).write_text(json.dumps(res, indent=1, sort_keys=True, default=str), encoding="utf-8")


if __name__ == "__main__":
    main()
