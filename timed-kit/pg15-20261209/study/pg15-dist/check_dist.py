"""check_dist.py [pins]   (uv run --no-project --python 3.12 python check_dist.py, from this folder; then pyflakes on the .py files)

  verbatim   the eight files of VERBATIM are byte for byte those of the pg14 head6 folder (SRC of make_dist.py)
  compile    every .py of the folder compiles
  sums       SHA256SUMS lists every file and every sum is right
  config     config.env has the pg14 values except the PostgreSQL image (18.7) and the engine block; the engine commit is the pinned one; `pins` also demands that
             no <PIN_ME_*> is left
  run_ab     run_ab.sh is the pg14 file with exactly the edits of make_dist.RUN_AB_EDITS (regenerated in memory and compared)
  selftest   percentiles, the sampler's parser, the throughput and the reader on a made-up run
Exit status: 0 all ok, 1 a check failed."""
from __future__ import annotations

import hashlib
import json
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import make_dist as M  # noqa: E402

bad = 0


def ok(cond, what):
    global bad
    bad += not cond
    print(("ok    " if cond else "FAIL  ") + what)


def sha(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def main(pins):
    for n in M.VERBATIM:
        ok(sha(HERE / n) == sha(M.SRC / n), f"verbatim: {n} is the pg14 head6 file")
    for p in sorted(HERE.glob("*.py")):
        try:
            compile(p.read_text(encoding="utf-8"), p.name, "exec")
            ok(True, f"compile: {p.name}")
        except SyntaxError as e:
            ok(False, f"compile: {p.name}: {e}")
    ok((HERE / "run_ab.sh").stat().st_mode & 0o111 != 0, "run_ab.sh is executable")
    listed = {}
    for line in (HERE / "SHA256SUMS").read_text().splitlines():
        h, _, n = line.partition("  ")
        listed[n] = h
    files = {p.name for p in HERE.iterdir() if p.is_file() and p.name != "SHA256SUMS" and not p.name.startswith(".")}
    ok(set(listed) == files, f"sums: SHA256SUMS lists the {len(files)} files of the folder")
    ok(all(sha(HERE / n) == h for n, h in listed.items() if (HERE / n).exists()), "sums: every sum is right")
    cfg_new, cfg_old = (HERE / "config.env").read_text(), (M.SRC / "config.env").read_text()
    head_new, head_old = cfg_new.split("# ---- this study")[0], cfg_old.split("# ---- this study")[0]
    diff = [(a, b) for a, b in zip(head_new.splitlines(), head_old.splitlines()) if a != b]
    ok(len(head_new.splitlines()) == len(head_old.splitlines()) and all(("18.7" in a or "pg15-dist" in a or "PG13_PG_IMAGE" in a) for a, b in diff) and len(diff) == 3,
       f"config: the shared part differs from pg14 in 3 lines only (title, image comment, image): {len(diff)} differ")
    ok(f"PG13_ENGINE_COMMIT='{M.COMMIT}'" in cfg_new and "PG13_TRAVERSAL_MODEL=bound-start" in cfg_new, "config: engine commit and traversal model are the pinned ones")
    left = [x for x in ("<PIN_ME_JAR_SHA256>", "<PIN_ME_VERSION>") if x in cfg_new]
    ok(not pins or not left, f"config: pins written (left {left})" if pins else f"config: pins still to write by the build ({left}); run_ab.sh refuses until then")
    ab = (M.SRC / "run_ab.sh").read_text()
    for old, new in M.RUN_AB_EDITS:
        ab = ab.replace(old, new)
    ok(ab == (HERE / "run_ab.sh").read_text(), "run_ab: equals the pg14 file with the listed edits")

    import read15d as R
    import study15d as S
    ns = list(range(1, 1001))
    d = S.dist_of(ns)
    ok(d["p50"] == 500 and d["p99"] == 990 and d["p999"] == 999 and d["max"] == 1000, f"selftest: nearest-rank percentiles {d['p50']} {d['p99']} {d['p999']}")
    got = S.parse_proc_lines("Pid:1 VmHWM:900 VmRSS:800 RssAnon:300 RssShmem:500 \nPid:2 VmHWM:700 VmRSS:600 RssAnon:100 RssShmem:450 \n\n")
    ok(got == {"procs": 2, "anon_kb": 400, "shared_kb": 500, "hwm_kb_sum": 1600, "rss_kb_sum": 1400}, f"selftest: sampler parser {got}")
    with tempfile.TemporaryDirectory() as td:
        raw = Path(td) / "raw"
        raw.mkdir()
        (raw / "env.jsonl").write_text(json.dumps({"load_snb": {"persons": 1000}}) + "\n")
        rows = []
        import pg14lib as P14
        for t in P14.TASK_IDS:
            for a in ("P", "S", "Z", "C"):
                for r in (1, 2, 3):
                    base = {"P": 90, "S": 100, "Z": 101, "C": 95}[a]
                    n = 8 if t == "t9" else 2000
                    rows.append({"task": t, "arm": a, "round": r, "warm": False, "dist": {"n": n, "p50": base * 1000, "p99": base * 3000}, "calls_per_s": 1e9 / (base * 1000),
                                 "peak_heap_pools_bytes": 50 * 2**20, "peak_rss_kb": 400000})
        (raw / "turns.jsonl").write_text("\n".join(json.dumps(x) for x in rows) + "\n")
        code, text = R.read(td, td)
        ok(code == 0 and "P/S" in text and "0.900" in text and "1.010" in text, f"selftest: reader on a made-up run (rc {code})")
        ok("n/a (fewer than 1,000 calls)" in text, "selftest: t9 has no p99")
        for x in rows:
            if x["task"] == "t1" and x["arm"] == "Z":
                x["dist"]["p50"] = 140000
        (raw / "turns.jsonl").write_text("\n".join(json.dumps(x) for x in rows) + "\n")
        code2, text2 = R.read(td, td)
        ok(code2 == 3 and "NOT READABLE" in text2, f"selftest: a control outside the band gives rc 3 and NOT READABLE (rc {code2})")
    print(f"{'ALL OK' if not bad else str(bad) + ' FAILED'}")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:] == ["pins"]))
