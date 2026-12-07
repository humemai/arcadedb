"""Load the LDBC slice into an ArcadeDB database with the declarations the table view needs, print the DDL the engine
exposes through information_schema, and run a list of PostgreSQL-dialect statements through db.query("postgresql", ...).

  uv run --no-project --with jpype1==1.6.0 --with pyyaml python pgengine.py \
      --jars DIR_WITH_ENGINE_JARS --data ~/bench-data/ldbc/sf1 --db-dir NEW_DIR --ddl-out schema.sql \
      [--jobs jobs.json --out out.json --partial part.jsonl] [--timeout 60] [--cpus 12,13] [--heap 4g]

The engine is the jars of DIR (the lib directory of the CI-built image of the prototype branch); the shaded HA jar, which
holds a second copy of the engine, and the JDK's jrt-fs.jar are left off the class path. The script prints the engine
version, the jar the PostgreSQLQueryEngine class was loaded from and its sha256, so a run can state which engine it ran.

jobs.json: {"jobs": [{"key": str, "query": str}, ...]}. out.json: {"engine": {...}, "counts": {...}, "ddl_sha256": ...,
"results": [{"key", "status", "parse_ok", "exec_ok", "sqlstate", "exc_class", "error", "rows", "n_rows", "truncated", "ms"}]}
status is one of: ok, screened, syntax (42601), outside_subset (0A000), runtime (anything else), timeout.
--partial gets one flushed JSON line per finished job so a killed JVM still says which job was in flight.

This is the harness for the ArcadeDB engine only. It never calls a model.
"""
import argparse
import concurrent.futures
import glob
import hashlib
import json
import os
import re
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "vendor"))
import ldbc_subset  # noqa: E402  (vendored, byte-identical to commit ce4ed5e9327f)

ROW_CAP = 200
ALLOWED_FIRST = {"select", "with", "values", "table"}

# the declarations of the Cypher arm of the original experiment (engine_runner.py ArcadeEngine), unchanged
VERTS = {
    "Person": [("id", "LONG"), ("firstName", "STRING"), ("lastName", "STRING"), ("gender", "STRING"),
               ("birthYear", "INTEGER"), ("creationYear", "INTEGER")],
    "City": [("id", "LONG"), ("name", "STRING")],
    "Country": [("id", "LONG"), ("name", "STRING")],
    "Forum": [("id", "LONG"), ("title", "STRING")],
    "Tag": [("id", "LONG"), ("name", "STRING")],
    "TagClass": [("id", "LONG"), ("name", "STRING")],
}
# edge type -> (source table, target table): the declaration the table view reads (catalog/EdgeEndpoints), added to the load
EDGES = {
    "KNOWS": ("Person", "Person"),
    "IS_LOCATED_IN": ("Person", "City"),
    "IS_PART_OF": ("City", "Country"),
    "HAS_MODERATOR": ("Forum", "Person"),
    "HAS_INTEREST": ("Person", "Tag"),
    "HAS_TYPE": ("Tag", "TagClass"),
}

RESERVED = set("""all analyse analyze and any array as asc asymmetric both case cast check collate column constraint create
current_catalog current_date current_role current_time current_timestamp current_user default deferrable desc distinct do else
end except false fetch for foreign from grant group having in initially intersect into lateral leading limit localtime
localtimestamp not null offset on only or order placing primary references returning select session_user some symmetric
system_user table then to trailing true union unique user using variadic when where window with authorization binary
collation concurrently cross current_schema freeze full ilike inner is isnull join left like natural notnull outer overlaps
right similar tablesample verbose""".split())


def quote_ident(name):
    """pg_dump's rule: bare when it is lower case letters, digits and underscores and not a reserved word, else quoted."""
    if re.fullmatch(r"[a-z_][a-z0-9_$]*", name) and name not in RESERVED:
        return name
    return '"' + name.replace('"', '""') + '"'


def pyval(v):
    if v is None:
        return None
    try:
        cn = str(v.getClass().getName())
    except AttributeError:
        cn = type(v).__name__
    if cn in ("java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte"):
        return int(v)
    if cn in ("java.lang.Double", "java.lang.Float"):
        return float(v)
    if cn == "java.lang.Boolean":
        return bool(v)
    if cn == "java.math.BigDecimal":
        return float(str(v))
    if cn == "java.math.BigInteger":
        return int(str(v))
    if cn == "java.lang.String":
        return str(v)
    if isinstance(v, bool) or isinstance(v, (int, float, str)):
        return v
    if cn.startswith("java.util.") and hasattr(v, "iterator"):
        return [pyval(x) for x in v]
    return str(v)


def start_jvm(jar_dir, heap):
    import jpype
    jars = sorted(glob.glob(os.path.join(jar_dir, "*.jar")))
    jars = [j for j in jars if "jrt-fs" not in j and "-shaded" not in j]
    if not any("arcadedb-engine" in j for j in jars):
        sys.exit(f"no arcadedb-engine jar in {jar_dir}")
    jpype.startJVM(f"-Xmx{heap}", "--enable-native-access=ALL-UNNAMED", "--add-opens=java.base/java.nio=ALL-UNNAMED",
                   "--add-opens=java.base/java.lang=ALL-UNNAMED", "--add-opens=java.base/java.util=ALL-UNNAMED",
                   classpath=jars, convertStrings=False)
    return jars


def engine_stamp(jpype):
    eng = jpype.JClass("com.arcadedb.query.postgresql.PostgreSQLQueryEngine")
    loc = str(eng.class_.getProtectionDomain().getCodeSource().getLocation())
    path = loc.replace("file:", "", 1)
    h = hashlib.sha256(open(path, "rb").read()).hexdigest()
    return {"arcadedb_version": str(jpype.JClass("com.arcadedb.Constants").getVersion()), "engine_jar": path,
            "engine_jar_sha256": h}


def jerr(e):
    """(sqlstate, exception class, message) of a Java exception: the first of its cause chain that has a SQLSTATE."""
    first_cls, first_msg, state = None, None, None
    cur = e
    for _ in range(8):
        if cur is None:
            break
        try:
            cls = str(cur.getClass().getName())
            msg = str(cur.getMessage())
        except Exception:  # noqa: BLE001
            cls, msg = type(cur).__name__, str(cur)
        if first_cls is None:
            first_cls, first_msg = cls, msg
        if hasattr(cur, "getSqlState"):
            try:
                state = str(cur.getSqlState())
                return state, cls, msg
            except Exception:  # noqa: BLE001
                pass
        try:
            cur = cur.getCause()
        except Exception:  # noqa: BLE001
            cur = None
    return state, first_cls, first_msg


def screen(query):
    """None when the statement may run, else the reason it is rejected (the original's rule, first words for this language)."""
    q = re.sub(r"--[^\n]*", " ", query or "")
    q = re.sub(r"/\*.*?\*/", " ", q, flags=re.S).strip().rstrip(";").strip()
    if not q:
        return "empty query"
    if ";" in q:
        return "not a single statement"
    first = re.split(r"\W+", q, maxsplit=1)[0].lower()
    if first not in ALLOWED_FIRST:
        return f"not a read statement (starts with {first!r})"
    return None


class PgEngine:
    def __init__(self, jar_dir, heap, data, db_dir, person_limit=0):
        import jpype
        self.jpype = jpype
        self.jars = start_jvm(jar_dir, heap)
        self.stamp = engine_stamp(jpype)
        factory = jpype.JClass("com.arcadedb.database.DatabaseFactory")(db_dir)
        if factory.exists():
            sys.exit(f"{db_dir} already holds a database: a run loads a fresh one")
        self.db = factory.create()
        t0 = time.time()
        self.data = ldbc_subset.load(data, person_limit)
        self._schema()
        self._load()
        self.load_s = round(time.time() - t0, 1)
        self.counts = self._verify()

    def _schema(self):
        db = self.db
        for t, props in VERTS.items():
            db.command("sql", f"CREATE VERTEX TYPE {t}")
            for p, ty in props:
                db.command("sql", f"CREATE PROPERTY {t}.{p} {ty}")
            db.command("sql", f"CREATE INDEX ON {t} (id) UNIQUE")
        for et in EDGES:
            db.command("sql", f"CREATE EDGE TYPE {et}")
        db.command("sql", "CREATE PROPERTY KNOWS.sinceYear INTEGER")
        schema = db.getSchema()
        for et, (src, dst) in EDGES.items():
            typ = schema.getType(et)
            typ.setCustomValue("source_table", src)
            typ.setCustomValue("target_table", dst)

    def _load(self):
        d, db = self.data, self.db
        rows = {
            "Person": [("id", r[0], "firstName", r[1], "lastName", r[2], "gender", r[3], "birthYear", r[4],
                        "creationYear", r[5]) for r in d["person"]],
            "City": [("id", r[0], "name", r[1]) for r in d["city"]],
            "Country": [("id", r[0], "name", r[1]) for r in d["country"]],
            "Forum": [("id", r[0], "title", r[1]) for r in d["forum"]],
            "Tag": [("id", r[0], "name", r[1]) for r in d["tag"]],
            "TagClass": [("id", r[0], "name", r[1]) for r in d["tagclass"]],
        }
        vert = {t: {} for t in rows}
        db.begin()
        for t, rs in rows.items():
            for props in rs:
                v = db.newVertex(t)
                for i in range(0, len(props), 2):
                    v.set(props[i], props[i + 1])
                v.save()
                vert[t][props[1]] = v

        def edges(etype, src_t, dst_t, triples):
            for a, b, extra in triples:
                if a in vert[src_t] and b in vert[dst_t]:
                    if extra is None:
                        vert[src_t][a].newEdge(etype, vert[dst_t][b])
                    else:
                        vert[src_t][a].newEdge(etype, vert[dst_t][b], "sinceYear", extra)

        edges("KNOWS", "Person", "Person", [(a, b, y) for a, b, y in d["knows"]])
        edges("IS_LOCATED_IN", "Person", "City", [(p[0], p[6], None) for p in d["person"]])
        edges("IS_PART_OF", "City", "Country", [(c[0], c[2], None) for c in d["city"]])
        edges("HAS_MODERATOR", "Forum", "Person", [(f[0], f[2], None) for f in d["forum"]])
        edges("HAS_INTEREST", "Person", "Tag", [(p, t, None) for p, t in d["hasinterest"]])
        edges("HAS_TYPE", "Tag", "TagClass", [(t[0], t[2], None) for t in d["tag"]])
        db.commit()

    def _verify(self):
        """Every type holds as many records as the source rows (the loader check of the original, README Dataset)."""
        want = {"Person": len(self.data["person"]), "City": len(self.data["city"]), "Country": len(self.data["country"]),
                "Forum": len(self.data["forum"]), "Tag": len(self.data["tag"]), "TagClass": len(self.data["tagclass"]),
                "KNOWS": len(self.data["knows"]), "IS_LOCATED_IN": len(self.data["person"]),
                "IS_PART_OF": len(self.data["city"]), "HAS_MODERATOR": len(self.data["forum"]),
                "HAS_INTEREST": len(self.data["hasinterest"]), "HAS_TYPE": len(self.data["tag"])}
        got = {}
        for t in want:
            rs = self.db.query("sql", f"SELECT count(*) AS n FROM {t}")
            got[t] = int(rs.next().getProperty("n"))
            rs.close()
        if got != want:
            sys.exit(f"loaded counts differ from the source rows: want {want}, got {got}")
        return got

    # ---- the DDL the engine exposes ----
    def _rows(self, sql):
        rs = self.db.query("postgresql", sql)
        out = []
        while rs.hasNext():
            r = rs.next()
            out.append({str(n): pyval(r.getProperty(n)) for n in r.getPropertyNames()})
        rs.close()
        return out

    def ddl(self):
        """CREATE TABLE statements, written from information_schema (what a PostgreSQL client reads), nothing else."""
        S = "table_schema = 'public'"
        tables = self._rows(f"SELECT table_name, table_type FROM information_schema.tables WHERE {S} ORDER BY table_name")
        cols = self._rows("SELECT table_name, column_name, ordinal_position, is_nullable, data_type "
                          f"FROM information_schema.columns WHERE {S} ORDER BY table_name, ordinal_position")
        cons = self._rows("SELECT constraint_name, table_name, constraint_type "
                          f"FROM information_schema.table_constraints WHERE {S} ORDER BY table_name, constraint_name")
        kcu = self._rows("SELECT constraint_name, table_name, column_name, ordinal_position "
                         f"FROM information_schema.key_column_usage WHERE {S} ORDER BY constraint_name, ordinal_position")
        ccu = self._rows("SELECT table_name, column_name, constraint_name "
                         f"FROM information_schema.constraint_column_usage WHERE {S} ORDER BY constraint_name, column_name")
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
                lines.append(f"  {quote_ident(c['column_name'])} {c['data_type']}" + ("" if c["is_nullable"] == "YES" else " NOT NULL"))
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

    # ---- statements ----
    def _run_one(self, query):
        rs = self.db.query("postgresql", query)
        rows = []
        try:
            while rs.hasNext():
                r = rs.next()
                rows.append([pyval(r.getProperty(n)) for n in r.getPropertyNames()])
        finally:
            rs.close()
        return rows

    def run(self, query, timeout):
        t0 = time.time()

        def done(status, **kw):
            base = {"status": status, "parse_ok": status not in ("screened", "syntax"), "exec_ok": status == "ok",
                    "sqlstate": None, "exc_class": None, "error": None, "rows": [], "n_rows": 0, "truncated": False,
                    "ms": round((time.time() - t0) * 1000, 1)}
            base.update(kw)
            return base

        why = screen(query)
        if why:
            return done("screened", error=why)
        ex = concurrent.futures.ThreadPoolExecutor(max_workers=1)
        text = query.strip().rstrip(";")
        fut = ex.submit(lambda: (self.jpype.attachThreadToJVM(), self._run_one(text))[1])
        try:
            rows = fut.result(timeout=timeout)
        except concurrent.futures.TimeoutError:
            ex.shutdown(wait=False)
            return done("timeout", error=f"timeout after {timeout}s")
        except Exception as e:  # noqa: BLE001
            ex.shutdown(wait=False)
            state, cls, msg = jerr(e)
            status = "syntax" if state == "42601" else "outside_subset" if state == "0A000" else "runtime"
            return done(status, sqlstate=state, exc_class=cls, error=(msg or "")[:600])
        ex.shutdown(wait=False)
        return done("ok", rows=rows[:ROW_CAP], n_rows=len(rows), truncated=len(rows) > ROW_CAP)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jars", required=True)
    ap.add_argument("--data", required=True)
    ap.add_argument("--db-dir", required=True)
    ap.add_argument("--ddl-out", required=True)
    ap.add_argument("--jobs")
    ap.add_argument("--out")
    ap.add_argument("--partial")
    ap.add_argument("--timeout", type=float, default=60.0)
    ap.add_argument("--heap", default="4g")
    ap.add_argument("--cpus", default="12,13")
    ap.add_argument("--person-limit", type=int, default=0)
    ap.add_argument("--no-ddl", action="store_true", help="smoke runs on a jar without information_schema")
    a = ap.parse_args()
    if a.cpus:
        os.sched_setaffinity(0, {int(c) for c in a.cpus.split(",")})  # not a timed run: two cores of the laptop's low-power group
    eng = PgEngine(a.jars, a.heap, os.path.expanduser(a.data), a.db_dir, a.person_limit)
    ddl = eng.ddl() if not a.no_ddl else "-- ddl skipped (--no-ddl)\n"
    open(a.ddl_out, "w").write(ddl)
    header = {"engine": eng.stamp, "load_s": eng.load_s, "counts": eng.counts, "person_limit": a.person_limit,
              "ddl_sha256": hashlib.sha256(ddl.encode()).hexdigest(), "affinity": sorted(os.sched_getaffinity(0))}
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
    out = dict(header, results=[])
    for j in json.load(open(a.jobs))["jobs"]:
        r = eng.run(j["query"], a.timeout)
        r["key"] = j["key"]
        out["results"].append(r)
        emit(r)
        print(f"{j['key']} {r['status']} {r['sqlstate'] or ''} rows={r['n_rows']} ms={r['ms']}", flush=True)
    json.dump(out, open(a.out, "w"))
    sys.stdout.flush()
    os._exit(0)  # an abandoned worker thread must not keep the JVM alive


if __name__ == "__main__":
    main()
