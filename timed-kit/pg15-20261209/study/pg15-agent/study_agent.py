"""Part 4 of the pg15 kit: agent-written statements and fixed shapes (prereg-parts/agent.md).   study_agent.py <ref|main|smoke> <out-dir>

ref    PostgreSQL (pgvector image): loads the phase5 store (rids taken from the engine) and the fixed-shapes tables, answers every statement, runs the write
       statements in a rolled-back transaction, times arm R, and measures the container's memory in separate passes. Writes <out>/ref/*.json.
main   the engine in the swapped-jar JVM: loads the same worlds, checks answers against ref BEFORE any timing, times P (and S, C, Z for task statements),
       then the write parity (a fresh database for each write), then the memory passes (separate repetitions, never inside a timed round).
smoke  ref then main at tiny caps (PG15A_CALLS, PG15A_ROUNDS): a rehearsal, never a result.
Exit status: 0 done, 4 a gate failed, 6 an answer differed or a statement failed (a finding, the run is complete), 1 broke."""
from __future__ import annotations

import json
import os
import subprocess
import sys
import threading
import time
import traceback
from pathlib import Path

import pg13lib as L
import phase5_store as S

HERE = Path(__file__).resolve().parent
CALLS = int(os.environ.get("PG15A_CALLS", "200"))
ROUNDS = int(os.environ.get("PG15A_ROUNDS", "5"))
MEM_PASSES = int(os.environ.get("PG15A_MEM_PASSES", "5"))
LANG = {"P": "postgresql", "S": "sql", "Z": "sql", "C": "opencypher"}
INT_COLS = {"id", "importance"}
AA_LO, AA_HI = 1 - L.AA_BAND, 1 + L.AA_BAND


def rows_pos(dicts):
    return [[L.canon_cell(v) for v in d.values()] for d in dicts]


def eq_pos(a, b):
    n = [str(i) for i in range(len(a[0]))] if a else []
    return L.multiset_equal((n, a), (n if b else [], b))


def load_statements():
    sd = json.loads((HERE / "statements.json").read_text())
    fs = json.loads((HERE / "fixed_shapes.json").read_text())
    return sd, fs


# ------------------------------------------------------------------------------------------------ engine side
def engine_load_store(be, ref):
    for t in S.VERTS:
        be.sql(f"CREATE VERTEX TYPE {t}")
        for c in S.COLS[t]:
            be.sql(f"CREATE PROPERTY {t}.{c} {S.TYPES[c]}")
        be.sql(f"CREATE INDEX ON {t} (id) UNIQUE")
    jt = be.db.get_java_database().getSchema()
    for e, (s, d) in S.EDGES.items():
        try:
            be.sql(f"CREATE EDGE TYPE {e} CUSTOM source_table = '{s}', target_table = '{d}'")
        except Exception:                # noqa: BLE001
            be.sql(f"CREATE EDGE TYPE {e}")
            jt.getType(e).setCustomValue("source_table", s)
            jt.getType(e).setCustomValue("target_table", d)
    rid = {t: {} for t in S.VERTS}
    n_e = sum(len(v) for v in ref.E.values())
    with be.db.graph_batch(use_wal=True, expected_edge_count=n_e) as gb:
        for t in S.VERTS:
            ids = sorted(ref.T[t])
            rows = [{c: v for c, v in ref.T[t][i].items() if v is not None} for i in ids]
            for i, r in zip(ids, gb.create_vertices(t, rows)):
                rid[t][i] = r
        for e, (s, d) in S.EDGES.items():
            pairs = ref.E[e]
            if pairs:
                gb.new_edges([rid[s][a] for a, b in pairs], e, [rid[d][b] for a, b in pairs], [{} for _ in pairs])


def engine_dump(be):
    """The store as the postgresql language shows it: {table: [rows]} with the record ids as text."""
    out = {}
    for t in S.VERTS:
        cols = ["rid"] + S.COLS[t]
        out[t] = [[L.canon_cell(d[c]) for c in cols] for d in be.db.query("postgresql", f'SELECT {", ".join(cols)} FROM "{t}" ORDER BY id').to_list()]
    for e in S.EDGES:
        out[e] = [[L.canon_cell(d[c]) for c in ("rid", "source_id", "target_id")] for d in be.db.query("postgresql", f'SELECT rid, source_id, target_id FROM "{e}"').to_list()]
    return out


def norm_state(dump):
    """A state comparable across systems: record ids replaced by (table, id), edge ids dropped."""
    key = {}
    for t in S.VERTS:
        for row in dump[t]:
            key[row[0]] = (t, row[1])
    out = {t: sorted(map(json.dumps, (r[1:] for r in dump[t]))) for t in S.VERTS}
    for e in S.EDGES:
        out[e] = sorted(json.dumps([key.get(r[1], r[1]), key.get(r[2], r[2])]) for r in dump[e])
    return out


def engine_script(be, path):
    """One statement per line. Data scripts (INSERT, CREATE EDGE) run in one transaction, schema scripts outside."""
    lines = [x.strip().rstrip(";") for x in Path(path).read_text().splitlines() if x.strip()]
    data = any(x.upper().startswith(("INSERT", "CREATE EDGE FROM", "CREATE EDGE ")) and " TYPE " not in x.upper()[:20] for x in lines)
    jdb = be.db.get_java_database()
    if data:
        jdb.begin()
    for x in lines:
        be.sql(x)
    if data:
        jdb.commit()


def engine_exec_write(be, text):
    jdb = be.db.get_java_database()
    jdb.begin()
    try:
        rows = be.db.command("postgresql", text)
        got = rows_pos(rows.to_list()) if rows is not None and hasattr(rows, "to_list") else []
        jdb.commit()
    except BaseException:
        jdb.rollback()
        raise
    return got


# ------------------------------------------------------------------------------------------------ PostgreSQL side
def pg_load_store(cx, dump):
    cur = cx.cursor()
    cur.execute("CREATE SEQUENCE ridseq")
    for t in S.VERTS:
        cols = ", ".join(f"{c} {'bigint' if c in INT_COLS and c == 'id' else 'int' if c in INT_COLS else 'text'}" for c in S.COLS[t])
        cur.execute(f'CREATE TABLE "{t}" (rid text PRIMARY KEY DEFAULT \'pg:\' || nextval(\'ridseq\'), {cols})')
        cur.execute(f'CREATE UNIQUE INDEX ON "{t}" (id)')
        ph = ", ".join(["%s"] * (len(S.COLS[t]) + 1))
        cur.executemany(f'INSERT INTO "{t}" VALUES ({ph})', dump[t])
    for e in S.EDGES:
        cur.execute(f'CREATE TABLE "{e}" (rid text PRIMARY KEY DEFAULT \'pg:\' || nextval(\'ridseq\'), source_id text NOT NULL, target_id text NOT NULL)')
        cur.execute(f'CREATE INDEX ON "{e}" (source_id)')
        cur.execute(f'CREATE INDEX ON "{e}" (target_id)')
        cur.executemany(f'INSERT INTO "{e}" VALUES (%s, %s, %s)', dump[e])
    cur.execute("ANALYZE")


def pg_dump(cx):
    cur = cx.cursor()
    out = {}
    for t in S.VERTS:
        cols = ["rid"] + S.COLS[t]
        cur.execute(f'SELECT {", ".join(cols)} FROM "{t}" ORDER BY id')
        out[t] = [[L.canon_cell(v) for v in r] for r in cur.fetchall()]
    for e in S.EDGES:
        cur.execute(f'SELECT rid, source_id, target_id FROM "{e}"')
        out[e] = [[L.canon_cell(v) for v in r] for r in cur.fetchall()]
    return out


def pg_script(cx, path):
    cur = cx.cursor()
    for line in Path(path).read_text().splitlines():
        if line.strip():
            cur.execute(line.strip().rstrip(";"))


def pg_rows(cx, text):
    cur = cx.cursor()
    cur.execute(text)
    return [[L.canon_cell(v) for v in r] for r in cur.fetchall()] if cur.description else []


def cgroup_file(name, f):
    try:
        cid = subprocess.run(["docker", "inspect", "-f", "{{.Id}}", name], capture_output=True, text=True, check=True).stdout.strip()
        for base in (f"/sys/fs/cgroup/system.slice/docker-{cid}.scope", f"/sys/fs/cgroup/docker/{cid}"):
            if Path(base, f).exists():
                return Path(base, f)
    except Exception:                    # noqa: BLE001
        pass
    return None


class Sampler:
    def __init__(self, path):
        self.path, self.peak, self.stop = path, 0, False
        self.t = threading.Thread(target=self.run, daemon=True)

    def run(self):
        while not self.stop:
            try:
                self.peak = max(self.peak, int(self.path.read_text()))
            except Exception:            # noqa: BLE001
                pass
            time.sleep(0.005)

    def __enter__(self):
        if self.path:
            self.t.start()
        return self

    def __exit__(self, *a):
        self.stop = True
        if self.path:
            self.t.join()


# ------------------------------------------------------------------------------------------------ timing
def turns(r, arms):
    """The turns of round r: arm_order of the notes; S and Z are ONE block (placed where the first of them stands)."""
    out, seen = [], False
    for a in L.arm_order(r, arms):
        if a in ("S", "Z"):
            if not seen:
                seen = True
                out.append(("SZ", a))
        else:
            out.append((a, a))
    return out


def time_unit(out, key, runner, texts, arms, calls, rounds):
    """texts: {arm: text}. runner(arm, text) executes and drains. Every call is timed on its own."""
    for r in range(1 + rounds):
        for turn, first in turns(r, arms):
            seq = L.abba(first, calls + calls % 2) if turn == "SZ" else [turn] * calls
            ns = {}
            for a in seq:
                t0 = time.perf_counter_ns()
                runner(a, texts[a])
                ns.setdefault(a, []).append(time.perf_counter_ns() - t0)
            for a, v in ns.items():
                out.write("calls", {"unit": key, "arm": a, "round": r, "warm": r == 0, "ns": v})


def env_record(out, phase):
    out.write("env", {"phase": phase, "started": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "calls": CALLS, "rounds": ROUNDS, "mem_passes": MEM_PASSES,
                      "cpus_allowed": [x.split(":")[1].strip() for x in Path("/proc/self/status").read_text().splitlines() if x.startswith("Cpus_allowed_list")],
                      "engine_commit": os.environ.get("PG13_ENGINE_COMMIT"), "engine_jar_sha256": os.environ.get("PG13_ENGINE_JAR_SHA256"),
                      "pg_image": os.environ.get("PG13_PG_IMAGE"), "statements_sha256": L.sha256_file(HERE / "statements.json"),
                      "fixed_shapes_sha256": L.sha256_file(HERE / "fixed_shapes.json"), "local_rehearsal": os.environ.get("PG15A_LOCAL") == "1"})


def units_of(sd, fs):
    reads = [{"id": s["id"], "world": "store", "text": s["text"]} for s in sd["reads"]]
    fixed = [{"id": s["id"], "world": "fixed", "text": s["text"]} for s in fs["shapes"] if s["kind"] == "read"]
    finals = [{"id": f"t:{t}", "world": "store", "text": e["pg"]["text"], "S": e["sql"]["text"], "C": e["cypher"]["text"]} for t, e in sorted(sd["task_final"].items())]
    writes = [{"id": s["id"], "world": "store", "text": s["text"]} for s in sd["writes_parity_only"]]
    fwrites = [{"id": s["id"], "world": "fixed", "text": s["text"], "check": s["check"]} for s in fs["shapes"] if s["kind"] == "write"]
    return reads, fixed, finals, writes, fwrites


# ------------------------------------------------------------------------------------------------ ref
def run_ref(out, c, ref_dir):
    import backend_arcade
    import backend_pg
    sd, fs = load_statements()
    reads, fixed, finals, writes, fwrites = units_of(sd, fs)
    ref = S.build_seed()
    be = backend_arcade.ArcadeBackend(c, out.root, os.environ["PG13_ENGINE_JAR_IN_ARM"])
    be.create("rids")
    engine_load_store(be, ref)
    dump = engine_dump(be)
    be.close()
    pg = backend_pg.PGBackend(c)
    out.write("env", {"ref_server": pg.facts()})
    cx = pg.cx
    pg_load_store(cx, dump)
    fixed_ok = True
    try:
        pg_script(cx, HERE / "fixed_data" / "pg_schema.sql")
        pg_script(cx, HERE / "fixed_data" / "pg_data.sql")
    except Exception as e:               # noqa: BLE001
        fixed_ok = False
        out.gate("PostgreSQL loads the fixed-shapes tables", False, repr(e)[:400])
    answers = {}
    for u in reads + finals + (fixed if fixed_ok else []):
        try:
            answers[u["id"]] = {"rows": pg_rows(cx, u["text"])}
        except Exception as e:           # noqa: BLE001
            answers[u["id"]] = {"error": f"{type(e).__name__}: {str(e)[:300]}"}
    wr = {}
    for u in writes + (fwrites if fixed_ok else []):
        cx.autocommit = False
        try:
            rows = pg_rows(cx, u["text"])
            state = norm_state(pg_dump(cx)) if u["world"] == "store" else pg_rows(cx, u["check"])
            wr[u["id"]] = {"returned": rows, "state": state}
        except Exception as e:           # noqa: BLE001
            wr[u["id"]] = {"error": f"{type(e).__name__}: {str(e)[:300]}"}
        finally:
            cx.rollback()
            cx.autocommit = True
    # timing of R: unit by unit, every call timed
    ok_units = [u for u in reads + finals + (fixed if fixed_ok else []) if "rows" in answers[u["id"]]]
    for u in ok_units:
        time_unit(out, u["id"], lambda a, t: len(pg_rows(cx, t)), {"R": u["text"]}, ("R",), CALLS, ROUNDS)
    # memory of the container, in separate passes (never inside the timed rounds above)
    name = f"pg13-ref-{out.root.name}"
    cur_f = cgroup_file(name, "memory.current")
    idle = int(cur_f.read_text()) if cur_f else None
    with Sampler(cur_f) as sm:
        for _ in range(MEM_PASSES):
            for u in ok_units:
                pg_rows(cx, u["text"])
    out.write("mem", {"arm": "R", "set": "all", "container_memory_current_idle": idle, "container_memory_current_peak": sm.peak or None,
                      "note": "cgroup memory.current sampled every 5 ms; includes the database in tmpfs and the page cache"})
    ref_dir.mkdir(parents=True, exist_ok=True)
    (ref_dir / "answers.json").write_text(json.dumps({"answers": answers, "writes": wr, "dump": dump}, sort_keys=True), encoding="utf-8")
    (ref_dir / "done.json").write_text(json.dumps({"statements_sha256": L.sha256_file(HERE / "statements.json"), "server": pg.facts(), "fixed_ok": fixed_ok,
                                                   "n_answers": len(answers), "errors": {k: v["error"] for k, v in answers.items() if "error" in v}}, sort_keys=True), encoding="utf-8")
    pg.close()
    return 0


# ------------------------------------------------------------------------------------------------ main
def heap_peak(jpype):
    try:
        mx = jpype.JClass("java.lang.management.ManagementFactory")
        return sum(int(p.getPeakUsage().getUsed()) for p in mx.getMemoryPoolMXBeans() if str(p.getType()) == "Heap memory"), mx
    except Exception:                    # noqa: BLE001
        return None, None


def reset_peaks(jpype):
    try:
        for p in jpype.JClass("java.lang.management.ManagementFactory").getMemoryPoolMXBeans():
            if str(p.getType()) == "Heap memory":
                p.resetPeakUsage()
        Path("/proc/self/clear_refs").write_text("5")
    except Exception:                    # noqa: BLE001
        pass


def hwm_kb():
    for line in Path("/proc/self/status").read_text().splitlines():
        if line.startswith("VmHWM"):
            return int(line.split()[1])
    return None


def run_main(out, c, ref_dir):
    import backend_arcade
    sd, fs = load_statements()
    reads, fixed, finals, writes, fwrites = units_of(sd, fs)
    meta = json.loads((ref_dir / "done.json").read_text())
    refd = json.loads((ref_dir / "answers.json").read_text())
    if not out.gate("reference was made with this statements.json", meta["statements_sha256"] == L.sha256_file(HERE / "statements.json"), meta["statements_sha256"]):
        return 4
    A, W, DUMP = refd["answers"], refd["writes"], refd["dump"]
    ref = S.build_seed()
    be = backend_arcade.ArcadeBackend(c, out.root, os.environ["PG13_ENGINE_JAR_IN_ARM"])
    be.create("store")
    eok, info = be.engine_gates(out)
    want = os.environ.get("PG13_ENGINE_COMMIT", "")[:12]
    if not (eok and out.gate("the engine reports the pinned commit as its build number", len(want) == 12 and info["build"] == want, f"{info} pinned {want}")):
        return 4
    engine_load_store(be, ref)
    if not out.gate("the engine's record ids equal those the reference loaded", engine_dump(be) == DUMP, "dump compare"):
        return 4
    rc = 0
    summary = {}

    def check_world(units, world):
        nonlocal rc
        ok = []
        for u in units:
            r = A.get(u["id"], {})
            try:
                got = rows_pos(be.db.query("postgresql", u["text"]).to_list())
            except Exception as e:       # noqa: BLE001
                summary[u["id"]] = {"parity": "refused", "error": f"{type(e).__name__}: {str(e)[:300]}", "pg_error": r.get("error")}
                rc = max(rc, 6)
                continue
            if "rows" not in r:
                summary[u["id"]] = {"parity": "pg-refused", "pg_error": r.get("error")}
                rc = max(rc, 6)
                continue
            same, d = eq_pos(got, r["rows"])
            summary[u["id"]] = {"parity": "equal" if same else "differ", "detail": d if not same else f"{len(got)} rows"}
            if same:
                ok.append(u)
            else:
                rc = max(rc, 6)
        return ok

    ok_reads = check_world(reads, "store")
    ok_finals = []
    for u in check_world(finals, "store"):
        good = True
        for arm, lang in (("S", "sql"), ("C", "opencypher")):
            try:
                got = rows_pos(be.db.query(lang, u[arm]).to_list())
                same, d = eq_pos(got, A[u["id"]]["rows"])
            except Exception as e:       # noqa: BLE001
                same, d = False, f"{type(e).__name__}: {str(e)[:200]}"
            summary[u["id"]][f"parity_{arm}"] = "equal" if same else f"differ: {d}"
            good &= same
        u["all_arms_equal"] = good
        ok_finals.append(u)
    for u in ok_reads:
        time_unit(out, u["id"], lambda a, t: be.run("postgresql", t), {"P": u["text"]}, ("P",), CALLS, ROUNDS)
    for u in ok_finals:
        if u["all_arms_equal"]:
            time_unit(out, u["id"], lambda a, t: be.run(LANG[a], t), {"P": u["text"], "S": u["S"], "Z": u["S"], "C": u["C"]}, ("P", "S", "C", "Z"), CALLS, ROUNDS)
        else:
            time_unit(out, u["id"], lambda a, t: be.run(LANG[a], t), {"P": u["text"]}, ("P",), CALLS, ROUNDS)
    # memory passes of the store world, separate repetitions
    for arm, units in (("P", ok_reads + ok_finals), ("S", [u for u in ok_finals if u["all_arms_equal"]]), ("C", [u for u in ok_finals if u["all_arms_equal"]])):
        if not units:
            continue
        texts = [u["text"] if arm == "P" else u[arm] for u in units]
        reset_peaks(be.jpype)
        t0 = time.perf_counter()
        for _ in range(MEM_PASSES):
            for t in texts:
                be.run(LANG[arm], t)
        heap, _ = heap_peak(be.jpype)
        out.write("mem", {"arm": arm, "set": "store", "heap_peak_bytes": heap, "rss_hwm_kb": hwm_kb(), "passes": MEM_PASSES, "statements": len(texts), "s": time.perf_counter() - t0,
                          "method": "sum of heap memory pool peaks (MemoryPoolMXBean, reset before the arm); VmHWM after clear_refs 5"})
    # write parity, a fresh database for each write
    for u in writes:
        be.create("w_" + u["id"])
        engine_load_store(be, ref)
        w = W.get(u["id"], {})
        try:
            ret = engine_exec_write(be, u["text"])
            st = norm_state(engine_dump(be))
            if "error" in w:
                summary[u["id"]] = {"parity": "pg-refused", "pg_error": w["error"]}
                continue
            same = st == w["state"] and (not w["returned"] or eq_pos(ret, w["returned"])[0])
            summary[u["id"]] = {"parity": "equal" if same else "differ"}
            rc = rc if same else max(rc, 6)
        except Exception as e:           # noqa: BLE001
            summary[u["id"]] = {"parity": "refused", "error": f"{type(e).__name__}: {str(e)[:300]}", "pg_error": w.get("error")}
            rc = max(rc, 6)
    # fixed shapes: own database
    be.create("fixed")
    try:
        engine_script(be, HERE / "fixed_data" / "engine_schema.sql")
        engine_script(be, HERE / "fixed_data" / "engine_data.sql")
        out.gate("the fixed-shapes tables load", True, "")
        ok_fixed = check_world(fixed, "fixed")
        for u in ok_fixed:
            time_unit(out, u["id"], lambda a, t: be.run("postgresql", t), {"P": u["text"]}, ("P",), CALLS, ROUNDS)
        if ok_fixed:
            reset_peaks(be.jpype)
            for _ in range(MEM_PASSES):
                for u in ok_fixed:
                    be.run("postgresql", u["text"])
            heap, _ = heap_peak(be.jpype)
            out.write("mem", {"arm": "P", "set": "fixed", "heap_peak_bytes": heap, "rss_hwm_kb": hwm_kb(), "passes": MEM_PASSES, "statements": len(ok_fixed)})
    except Exception as e:               # noqa: BLE001
        out.gate("the fixed-shapes tables load", False, repr(e)[:400])
        rc = max(rc, 4)
    for u in fwrites:
        be.create("fw_" + u["id"])
        engine_script(be, HERE / "fixed_data" / "engine_schema.sql")
        engine_script(be, HERE / "fixed_data" / "engine_data.sql")
        w = W.get(u["id"], {})
        try:
            ret = engine_exec_write(be, u["text"])
            st = rows_pos(be.db.query("postgresql", u["check"]).to_list())
            if "error" in w:
                summary[u["id"]] = {"parity": "pg-refused", "pg_error": w["error"]}
                continue
            same = eq_pos(st, w["state"])[0]
            summary[u["id"]] = {"parity": "equal" if same else "differ"}
            rc = rc if same else max(rc, 6)
        except Exception as e:           # noqa: BLE001
            summary[u["id"]] = {"parity": "refused", "error": f"{type(e).__name__}: {str(e)[:300]}", "pg_error": w.get("error")}
            rc = max(rc, 6)
    (out.root / "parity.json").write_text(json.dumps(summary, indent=1, sort_keys=True), encoding="utf-8")
    be.close()
    return rc


def main(argv):
    if len(argv) != 3 or argv[1] not in ("ref", "main", "smoke"):
        print(__doc__)
        return 2
    phase, root = argv[1], Path(argv[2])
    c = L.cfg()
    out = L.Out(root)
    env_record(out, phase)
    ref_dir = Path(os.environ.get("PG13_REF_DIR", str(root / "ref")))
    try:
        if phase == "ref":
            return run_ref(out, c, root / "ref")
        rc = 0
        if phase == "smoke":
            rc = run_ref(out, c, root / "ref")
            ref_dir = root / "ref"
        return max(rc, run_main(out, c, ref_dir))
    except SystemExit as e:
        out.gate("stopped by a check", False, e.code)
        return 4
    except Exception:                    # noqa: BLE001
        out.write("env", {"traceback": traceback.format_exc()})
        traceback.print_exc()
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
