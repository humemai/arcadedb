"""Phase 7 library: the one-shot runner on the engine (raw rows, final state), the PostgreSQL 18.7 gold database, the comparison. No model call here.
Registered code imported, not edited: phase5_engine (E: ArcadeRun, catalogs, build_base), phase5s (SS: ScriptRun), phase5_store (S), vendor/resultcmp.
"""
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import phase5_engine as E  # noqa: E402
import phase5_store as S  # noqa: E402
import phase5s as SS  # noqa: E402
import resultcmp  # noqa: E402
import seed3  # noqa: E402

ARMS7 = ("pg", "sql", "sql_doc", "cypher")
ENGINE_ARM = {"pg": "pg", "sql": "sql", "sql_doc": "sql", "cypher": "cypher"}  # sql_doc runs on the sql path
JARS = os.path.expanduser(os.environ.get("PHASE7_JARS", "~/build-scratch/pg-llm-arm/art-p6-b16ee4ce0a/jars"))
RUN = os.path.expanduser("~/build-scratch/pg-llm-arm/runs/phase7")


class Eng7(SS.ScriptRun):
    """One question, one fresh copy of the base store. raw(): the text runs ONCE; several statements run in order (sql and sql_doc: as one sqlscript,
    exactly the phase 6 sql_script path; pg and cypher: one after the other, each its own transaction, as the phase 6 tool). Returns the last result."""

    def __init__(self, arm, base_dir, work):
        self.q_arm = arm
        if ENGINE_ARM[arm] == "sql":
            super().__init__(base_dir, work)
        else:
            E.ArcadeRun.__init__(self, arm, base_dir, work)

    def raw(self, text):
        t0 = time.time()
        stmts = seed3.split_statements(text or "")
        if not stmts:
            return {"ok": False, "status": "empty", "cols": [], "rows": [], "sqlstate": None, "klass": "syntax", "msg": "empty query", "ms": 0}
        try:
            if ENGINE_ARM[self.q_arm] == "sql" and len(stmts) > 1:
                cols, rows = self.call(self._script, ";\n".join(stmts) + ";")
            else:
                cols, rows = [], []
                for s in stmts:
                    cols, rows = self.call(self._stmt, s)
        except E.EngineTimeout:
            return {"ok": False, "status": "timeout", "cols": [], "rows": [], "sqlstate": None, "klass": "timeout", "msg": "timeout", "ms": (time.time() - t0) * 1000}
        except Exception as e:  # noqa: BLE001
            state, cls, msg = E.P.jerr(e)
            r = E.err_result(state, cls, msg, self.q_arm)
            return {"ok": False, "status": "error", "cols": [], "rows": [], "sqlstate": state, "klass": r["error_class"], "msg": (msg or "")[:400],
                    "ms": (time.time() - t0) * 1000}
        return {"ok": True, "status": "ok", "cols": cols, "rows": rows, "sqlstate": None, "klass": None, "msg": None, "ms": (time.time() - t0) * 1000}


def run_arm(arm, base_dir, text, work, want_state=False):
    eng = Eng7(arm, base_dir, work)
    try:
        r = eng.raw(text)
        if want_state and r["ok"]:
            r["state"] = eng.state()
        return r
    finally:
        eng.close()


# ---------------------------------------------------------------- PostgreSQL 18.7 gold
PG_DDL = ["CREATE SEQUENCE rid_seq"]
for _t in S.VERTS:
    PG_DDL.append(f'CREATE TABLE "{_t}" (rid text NOT NULL UNIQUE DEFAULT (\'v\' || nextval(\'rid_seq\')), '
                  + ", ".join(f"{c} {'bigint PRIMARY KEY' if c == 'id' else 'integer' if S.TYPES[c] == 'INTEGER' else 'varchar'}" for c in S.COLS[_t]) + ")")
for _e, (_s, _d) in S.EDGES.items():
    PG_DDL.append(f'CREATE TABLE "{_e}" (rid text PRIMARY KEY DEFAULT (\'e\' || nextval(\'rid_seq\')), source_id text NOT NULL REFERENCES "{_s}" (rid), '
                  f'target_id text NOT NULL REFERENCES "{_d}" (rid))')
PG_NAME, PG_PORT = "p7-pg18-gold", 55747


def pg_start():
    subprocess.run(["docker", "rm", "-f", PG_NAME], capture_output=True)
    subprocess.run(["docker", "run", "-d", "--name", PG_NAME, "--cpuset-cpus", "0-3", "-e", "POSTGRES_PASSWORD=p7gold", "-p", f"127.0.0.1:{PG_PORT}:5432",
                    "postgres:18.7"], check=True, capture_output=True)
    import psycopg
    for _ in range(60):
        try:
            c = psycopg.connect(f"host=127.0.0.1 port={PG_PORT} user=postgres password=p7gold dbname=postgres", autocommit=True)
            c.execute("SET statement_timeout = '30s'")  # the engine call timeout is 30 s too
            return c
        except Exception:  # noqa: BLE001
            time.sleep(1)
    raise SystemExit("postgres did not start")


def pg_stop():
    subprocess.run(["docker", "rm", "-f", PG_NAME], capture_output=True)


def pg_load(c, seed):
    for s in PG_DDL:
        c.execute(s)
    for t in S.VERTS:
        cols = S.COLS[t]
        for i in sorted(seed.T[t]):
            c.execute(f'INSERT INTO "{t}" ({", ".join(cols)}) VALUES ({", ".join(["%s"] * len(cols))})', [seed.T[t][i][k] for k in cols])
    for e, (s, d) in S.EDGES.items():
        for a, b in seed.E[e]:
            c.execute(f'INSERT INTO "{e}" (source_id, target_id) SELECT x.rid, y.rid FROM "{s}" x, "{d}" y WHERE x.id = %s AND y.id = %s', [a, b])


def _canon(v):
    import decimal
    if isinstance(v, decimal.Decimal):
        return float(v)
    return v


def pg_state(c):
    out = {}
    for t in S.VERTS:
        cols = S.COLS[t]
        out[t] = sorted((tuple(E._norm(_canon(x)) for x in r) for r in c.execute(f'SELECT {", ".join(cols)} FROM "{t}"').fetchall()), key=S.skey)
    for e, (s, d) in S.EDGES.items():
        q = f'SELECT a.id, b.id FROM "{e}" x JOIN "{s}" a ON a.rid = x.source_id JOIN "{d}" b ON b.rid = x.target_id'
        out[e] = sorted(((int(a), int(b)) for a, b in c.execute(q).fetchall()), key=S.skey)
    return out


def pg_gold(c, text, write):
    """Run the text on PG 18.7 inside a transaction, return rows (read) or the final state (write), then roll back."""
    c.autocommit = False
    try:
        cur = c.cursor()
        stmts = seed3.split_statements(text)
        rows = None
        cols = []
        for s in stmts:
            cur.execute(s)
            if cur.description:
                cols = [d[0] for d in cur.description]
                rows = [[_canon(x) for x in r] for r in cur.fetchall()]
        if write:
            return {"state": pg_state(c)}
        return {"cols": cols, "rows": rows if rows is not None else []}
    finally:
        c.rollback()
        c.autocommit = True


# ---------------------------------------------------------------- comparison (fixed in PREREG-phase7.md)
def compare_rows(gold_rows, got_rows, ordered):
    return resultcmp.rows_equal([list(r) for r in gold_rows], [list(r) for r in got_rows], ordered)


def _tup(state):
    return {k: [tuple(x) for x in v] for k, v in state.items()}


def compare_state(gold, got):
    return S.norm_state(_tup(gold)) == S.norm_state(_tup(got))
