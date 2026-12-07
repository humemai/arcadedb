"""Phase 3 engine side: the prototype with the sf1 graph and the memory store, loaded ONCE into a base database; every job runs on a
fresh copy of that database (a write changes state, so no two jobs share one). A job is a script (statements) and read-back queries.

  uv run --no-project --python 3.13 --with jpype1==1.6.0 --with pyyaml python pgengine3.py --jars DIR --data ~/bench-data/ldbc/sf1 \
      --base-dir NEW_DIR --ddl-out schema.sql [--dump dump.json] [--jobs jobs.json --out out.json --partial part.jsonl] [--timeout 60]

jobs.json: {"jobs": [{"key", "statements": [str, ...], "readbacks": [str, ...]}]}
Result per job: {"key", "status": ok|syntax|outside_subset|runtime|timeout, "failed_index", "sqlstate", "exc_class", "error",
"n_statements", "readbacks": [rows, ...] or null, "ms"}. The statements run through db.command("postgresql", ...) one by one on one thread;
outside a BEGIN a statement runs in its own transaction (what a wire session does); an open transaction at the end is rolled back;
the read-backs run with db.query on the copy. The first failing statement ends the script (the PostgreSQL client rule).
The engine of pgengine.py (phases 1 and 2) is imported unchanged; this file adds the memory store and the job runner. No model call.
"""
import argparse
import concurrent.futures
import hashlib
import json
import os
import shutil
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import pgengine as P  # noqa: E402  (phases 1 and 2, unchanged)
import seed3  # noqa: E402


class Base(P.PgEngine):
    """The graph of phases 1 and 2 plus the memory store: two vertex types with a unique index on the declared property id."""

    def _schema(self):
        super()._schema()
        for t in ("Memory", "MemoryArchive"):
            self.db.command("sql", f"CREATE VERTEX TYPE {t}")
            for p, ty in seed3.MEM_TYPES.items():
                self.db.command("sql", f"CREATE PROPERTY {t}.{p} {ty}")
            self.db.command("sql", f"CREATE INDEX ON {t} (id) UNIQUE")

    def _load(self):
        super()._load()
        mem = seed3.memory_rows([p[0] for p in self.data["person"]])
        arch = seed3.archive_rows(mem)
        self.seed = {"Memory": mem, "MemoryArchive": arch}
        db = self.db
        db.begin()
        for t, rows in self.seed.items():
            for r in rows:
                v = db.newVertex(t)
                for c, x in zip(seed3.MEM_COLS, r):
                    if x is not None:
                        v.set(c, x)
                v.save()
        db.commit()

    def _verify(self):
        got = super()._verify()
        for t, rows in self.seed.items():
            rs = self.db.query("sql", f"SELECT count(*) AS n FROM {t}")
            n = int(rs.next().getProperty("n"))
            rs.close()
            if n != len(rows):
                sys.exit(f"{t}: loaded {n}, seed {len(rows)}")
            got[t] = n
        return got

    def ddl(self):
        """Phase 3b: the DDL text of phases 1 to 3 plus the identity flag the catalog reports (`GENERATED ALWAYS AS IDENTITY`, the way
        PostgreSQL prints an identity column). Without the flag (self.identity false) it is the writer of phases 1 and 2, unchanged."""
        if not getattr(self, "identity", False):
            return super().ddl()
        S = "table_schema = 'public'"
        tables = self._rows(f"SELECT table_name, table_type FROM information_schema.tables WHERE {S} ORDER BY table_name")
        cols = self._rows("SELECT table_name, column_name, ordinal_position, is_nullable, data_type, is_identity, identity_generation "
                          f"FROM information_schema.columns WHERE {S} ORDER BY table_name, ordinal_position")
        cons = self._rows("SELECT constraint_name, table_name, constraint_type "
                          f"FROM information_schema.table_constraints WHERE {S} ORDER BY table_name, constraint_name")
        kcu = self._rows("SELECT constraint_name, table_name, column_name, ordinal_position "
                         f"FROM information_schema.key_column_usage WHERE {S} ORDER BY constraint_name, ordinal_position")
        ccu = self._rows("SELECT table_name, column_name, constraint_name "
                         f"FROM information_schema.constraint_column_usage WHERE {S} ORDER BY constraint_name, column_name")
        return render_ddl(tables, cols, cons, kcu, ccu)

    def dump(self, ddl):
        """Every base table of the engine's own table view as rows, in the column order of information_schema: the data of the
        PostgreSQL 18 reference (record ids and edge ids included, so the two stores hold the same rows)."""
        import re
        out = {}
        tabs = [r["table_name"] for r in self._rows("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' "
                                                    "AND table_type = 'BASE TABLE' ORDER BY table_name")]
        for t in tabs:
            cols = self._rows("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '"
                              + t + "' ORDER BY ordinal_position")
            names = [c["column_name"] for c in cols]
            sel = ", ".join(P.quote_ident(c) for c in names)
            rows = self._rows(f"SELECT {sel} FROM {P.quote_ident(t)}")
            out[t] = {"columns": names, "rows": [[r[c] for c in names] for r in rows]}
        assert re.search("CREATE TABLE", ddl)
        return out


def render_ddl(tables, cols, cons, kcu, ccu):
    """CREATE TABLE text from information_schema rows (the writer of pgengine.PgEngine.ddl, plus the identity flag on a column)."""
    quote_ident = P.quote_ident
    kc, cc = {}, {}
    for r in kcu:
        kc.setdefault((r["table_name"], r["constraint_name"]), []).append(r["column_name"])
    for r in ccu:
        cc.setdefault(r["constraint_name"], []).append((r["table_name"], r["column_name"]))
    out = []
    for t in tables:
        if t["table_type"] != "BASE TABLE":
            continue
        name = t["table_name"]
        lines = []
        for c in [c for c in cols if c["table_name"] == name]:
            flag = ""
            if c.get("is_identity") == "YES":
                flag = {"ALWAYS": " GENERATED ALWAYS AS IDENTITY", "BY DEFAULT": " GENERATED BY DEFAULT AS IDENTITY"}[c["identity_generation"]]
            lines.append(f"  {quote_ident(c['column_name'])} {c['data_type']}{flag}" + ("" if c["is_nullable"] == "YES" else " NOT NULL"))
        for k in [k for k in cons if k["table_name"] == name]:
            cname, ctype = k["constraint_name"], k["constraint_type"]
            cols_k = ", ".join(quote_ident(x) for x in kc.get((name, cname), []))
            if ctype == "PRIMARY KEY":
                lines.append(f"  CONSTRAINT {quote_ident(cname)} PRIMARY KEY ({cols_k})")
            elif ctype == "UNIQUE":
                lines.append(f"  CONSTRAINT {quote_ident(cname)} UNIQUE ({cols_k})")
            elif ctype == "FOREIGN KEY":
                refs = cc.get(cname, [])
                rtab = refs[0][0] if refs else "?"
                rcols = ", ".join(quote_ident(x[1]) for x in refs)
                lines.append(f"  CONSTRAINT {quote_ident(cname)} FOREIGN KEY ({cols_k}) REFERENCES {quote_ident(rtab)} ({rcols})")
        out.append(f"CREATE TABLE {quote_ident(name)} (\n" + ",\n".join(lines) + "\n);")
    return "\n\n".join(out) + "\n"


def jerr_of(e):
    state, cls, msg = P.jerr(e)
    status = "syntax" if state == "42601" else "outside_subset" if state == "0A000" else "runtime"
    return status, state, cls, (msg or "")[:600]


class Runner:
    def __init__(self, jpype, base_dir, work, timeout):
        self.jpype, self.base, self.work, self.timeout = jpype, base_dir, work, timeout

    def _stmt(self, db, text):
        auto = (not seed3.is_tx_control(text)) and not db.isTransactionActive()
        if auto:
            db.begin()
        try:
            rs = db.command("postgresql", text)
            try:
                while rs.hasNext():
                    rs.next()
            finally:
                rs.close()
            if auto and db.isTransactionActive():
                db.commit()
        except BaseException:
            if auto and db.isTransactionActive():
                try:
                    db.rollback()
                except Exception:  # noqa: BLE001
                    pass
            raise

    def _rows(self, db, sql):
        rs = db.query("postgresql", sql)
        rows = []
        try:
            while rs.hasNext():
                r = rs.next()
                rows.append([seed3.canon(P.pyval(r.getProperty(n))) for n in r.getPropertyNames()])
        finally:
            rs.close()
        if len(rows) > seed3.ROW_CAP_RB:
            raise RuntimeError("read-back larger than the cap")
        return rows

    def run(self, job):
        t0 = time.time()
        jdb = os.path.join(self.work, "jobdb")
        shutil.rmtree(jdb, ignore_errors=True)
        shutil.copytree(self.base, jdb)
        factory = self.jpype.JClass("com.arcadedb.database.DatabaseFactory")(jdb)
        db = factory.open()
        ex = concurrent.futures.ThreadPoolExecutor(max_workers=1)
        res = {"key": job["key"], "status": "ok", "failed_index": None, "sqlstate": None, "exc_class": None, "error": None,
               "n_statements": len(job["statements"]), "readbacks": None, "ms": 0}
        try:
            for i, s in enumerate(job["statements"]):
                fut = ex.submit(self._stmt, db, s)
                try:
                    fut.result(timeout=self.timeout)
                except concurrent.futures.TimeoutError:
                    res.update(status="timeout", failed_index=i, error=f"timeout after {self.timeout}s")
                    return res, True
                except Exception as e:  # noqa: BLE001
                    st, state, cls, msg = jerr_of(e)
                    res.update(status=st, failed_index=i, sqlstate=state, exc_class=cls, error=msg)
                    break
            try:  # whatever is open at the end is rolled back (the client went away)
                ex.submit(self._stmt, db, "ROLLBACK").result(timeout=self.timeout)
            except Exception:  # noqa: BLE001
                pass
            if res["status"] == "ok" and job.get("readbacks"):
                res["readbacks"] = [ex.submit(self._rows, db, q).result(timeout=self.timeout) for q in job["readbacks"]]
            return res, False
        finally:
            res["ms"] = round((time.time() - t0) * 1000, 1)
            ex.shutdown(wait=False)
            try:
                if not res["status"] == "timeout":
                    db.close()
                    factory.close()
            except Exception:  # noqa: BLE001
                pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jars", required=True)
    ap.add_argument("--data", required=True)
    ap.add_argument("--base-dir", required=True)
    ap.add_argument("--ddl-out", required=True)
    ap.add_argument("--dump")
    ap.add_argument("--jobs")
    ap.add_argument("--out")
    ap.add_argument("--partial")
    ap.add_argument("--timeout", type=float, default=60.0)
    ap.add_argument("--heap", default="4g")
    ap.add_argument("--cpus", default="12,13")
    ap.add_argument("--identity-ddl", action="store_true", help="phase 3b: the schema text carries the identity flag of the catalog")
    ap.add_argument("--allow-no-identity", action="store_true", help="gate only: do not stop when the catalog reports no identity column")
    ap.add_argument("--reuse-base", action="store_true", help="the base database exists (built by an earlier call of this script)")
    a = ap.parse_args()
    if a.cpus:
        os.sched_setaffinity(0, {int(c) for c in a.cpus.split(",")})
    import jpype
    if a.reuse_base:
        P.start_jvm(a.jars, a.heap)
        stamp = P.engine_stamp(jpype)
        header = {"engine": stamp, "reuse_base": True, "affinity": sorted(os.sched_getaffinity(0))}
        header["ddl_sha256"] = hashlib.sha256(open(a.ddl_out, "rb").read()).hexdigest()
    else:
        shutil.rmtree(a.base_dir, ignore_errors=True)
        eng = Base(a.jars, a.heap, os.path.expanduser(a.data), a.base_dir)
        eng.identity = a.identity_ddl
        ddl = eng.ddl()
        if a.identity_ddl and "GENERATED ALWAYS AS IDENTITY" not in ddl and not a.allow_no_identity:
            sys.exit("the catalog of this engine reports no identity column (is_identity YES): this head lacks the identity flags of fork PR 71")
        open(a.ddl_out, "w").write(ddl)
        if a.dump:
            json.dump(eng.dump(ddl), open(a.dump, "w"))
        eng.db.close()
        header = {"engine": eng.stamp, "load_s": eng.load_s, "counts": eng.counts, "ddl_sha256": hashlib.sha256(ddl.encode()).hexdigest(),
                  "affinity": sorted(os.sched_getaffinity(0))}
    print(json.dumps(header), flush=True)
    if not a.jobs:
        os._exit(0)
    part = open(a.partial, "w") if a.partial else None

    def emit(obj):
        if part:
            part.write(json.dumps(obj) + "\n")
            part.flush()
            os.fsync(part.fileno())

    emit({"header": header})
    work = os.path.join(os.path.dirname(a.base_dir), "work-" + os.path.basename(a.base_dir))
    os.makedirs(work, exist_ok=True)
    runner = Runner(jpype, a.base_dir, work, a.timeout)
    out = dict(header, results=[])
    for j in json.load(open(a.jobs))["jobs"]:
        r, dead = runner.run(j)
        out["results"].append(r)
        emit(r)
        print(f"{j['key']} {r['status']} {r['sqlstate'] or ''} i={r['failed_index']} ms={r['ms']}", flush=True)
        if dead:  # a timed-out statement still holds the copy: the process ends and the caller restarts it for the rest
            sys.stdout.flush()
            os._exit(3)
    json.dump(out, open(a.out, "w"))
    sys.stdout.flush()
    os._exit(0)


if __name__ == "__main__":
    main()
