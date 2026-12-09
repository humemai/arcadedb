"""Checks of the kit against the benchmark repository, run on the laptop before the kit goes to the mini:

  check_kit.py write-lane-texts <mmdbbench-root>      write queries/expected/q01.sql and q06.sql from the lane's own texts (Q1_DUCK, Q6_DUCK)
  check_kit.py check <mmdbbench-root>                 Q1 and Q6 equal the lane's texts byte for byte (after stripping the ends); Q14 and
                                                      Q19 have the tokens of the draft of the specification text (informative; the fork's text runs); the data generators
                                                      equal ldbc_snb.py; no placeholder is left in config.env
  check_kit.py fork-queries <fork checkout> <commit>  write the four TPC-H texts of the fork's engine/src/test/resources/postgresql/corpus/tpch.tsv at
                                                      that commit (git show, read only) to queries/ byte for byte, and queries/FROM_FORK.txt
  check_kit.py data-smoke                             run the generators on a tiny fixture (SNB CSV) and, when present, the first batch of
                                                      the laptop's sf0.01 parquet files
  check_kit.py engine-side <fork checkout>            (version 2) read-only, through git show: at PG13_ENGINE_COMMIT of config.env, the language
                                                      name, the setting, the join memory cap, the names of rule B, the plan notes of the
                                                      traversal model, and the four TPC-H texts equal the files of queries/
  check_kit.py plan-selftest                          (version 2) the plan gates against plan texts the engine printed (run 2, fork PR 53)
  check_kit.py design-selftest                        (version 3) the turns of pair 1 for rounds 0 to 7: the order of the four arms is the registered one, C and Z are one
                                                      block at the place of the first of them, and the block alternates C and Z pass by pass in runs of at most two

Run with: uv run --no-project --python 3.12 --with pyarrow --with numpy --with pandas python check_kit.py ...
"""
from __future__ import annotations

import ast
import hashlib
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import pg13lib as L  # noqa: E402

LANE_NAMES = {"q01.sql": "Q1_DUCK", "q06.sql": "Q6_DUCK"}


def lane_texts(root):
    tree = ast.parse((Path(root) / "experiments" / "l1_tpc.py").read_text(encoding="utf-8"))
    found = {}
    for node in tree.body:
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name) and node.targets[0].id in LANE_NAMES.values():
            found[node.targets[0].id] = ast.literal_eval(node.value)
    return {fn: found[name].strip() for fn, name in LANE_NAMES.items()}


def func_src(path, name, repl=()):
    tree = ast.parse(Path(path).read_text(encoding="utf-8"))
    for node in ast.walk(tree):
        if isinstance(node, ast.FunctionDef) and node.name == name:
            if node.body and isinstance(node.body[0], ast.Expr) and isinstance(getattr(node.body[0], "value", None), ast.Constant):
                node.body = node.body[1:]
            text = ast.unparse(node)
            for a, b in repl:
                text = text.replace(a, b)
            return text
    raise SystemExit(f"{name} not found in {path}")


def norm(text):
    """The text as its tokens (words and single punctuation marks), so spacing around an operator or a bracket does not count."""
    return " ".join(re.findall(r"\w+|[^\w\s]", text.replace(";", " ")))


def cmd_write_lane_texts(root):
    for fn, text in lane_texts(root).items():
        (HERE / "queries" / "expected" / fn).write_text(text + "\n", encoding="utf-8")
        shutil.copyfile(HERE / "queries" / "expected" / fn, HERE / "queries" / fn)
        print("wrote", fn)
    for fn in ("q14.sql", "q19.sql"):
        if not (HERE / "queries" / fn).exists():
            shutil.copyfile(HERE / "queries" / "expected" / fn, HERE / "queries" / fn)
            print("copied the draft", fn)


def cmd_check(root):
    bad = 0
    lane = lane_texts(root)
    for fn, text in lane.items():
        got = (HERE / "queries" / fn).read_bytes().decode().strip()
        ok = got == text
        bad += not ok
        print(("ok    " if ok else "FAIL  ") + f"{fn} is the lane's PostgreSQL text byte for byte")
    for fn in ("q14.sql", "q19.sql"):
        got = (HERE / "queries" / fn).read_text(encoding="utf-8")
        exp = (HERE / "queries" / "expected" / fn).read_text(encoding="utf-8")
        ok = norm(got) == norm(exp)
        print(("ok    " if ok else "WARN  ") + f"{fn} has the tokens of the draft of the specification text" +
              ("" if ok else ": READ THE DIFFERENCE, the fork's file is the text that runs, the owner's rule is the text of the specification with its default values"))
    repl = (("PERSON_LIMIT", "limit"), ("_loaded_persons(scale)", "_loaded_persons(scale, limit)"))
    lane_py = Path(root) / "experiments" / "ldbc_snb.py"
    for name in ("_birth_year", "_csv_rows", "gen_persons", "gen_edges"):
        a = func_src(lane_py, name, repl + ((f"def {name}(scale):", f"def {name}(scale, limit=0):"),))
        b = func_src(HERE / "pg13lib.py", name)
        ok = a == b
        bad += not ok
        print(("ok    " if ok else "FAIL  ") + f"generator {name} equals experiments/ldbc_snb.py")
    bad += check_fork_record()
    bad += check_tpch_names()
    if (HERE / "config.env").exists():
        left = [ln for ln in (HERE / "config.env").read_text().splitlines() if re.search(r"<[A-Z_]+>", ln) and not ln.lstrip().startswith("#")]
        print(("ok    no placeholder left in config.env" if not left else "OPEN  placeholders left in config.env: " + "; ".join(left)))
        bad += len(left)
        bad += check_pins()
    return 1 if bad else 0


def check_tpch_names():
    """Version 2, rule B: the TPC-H arm is untouched by it. The types LineItem and Part have no property `id` or `rid` (their record id stays
    the column `id`), and no TPC-H statement names a column `id` or `rid`."""
    import backend_arcade as B
    cols = set(B.LI_TYPES) | set(B.PART_TYPES)
    ok1 = not ({"id", "rid"} & {c.lower() for c in cols})
    print(("ok    " if ok1 else "FAIL  ") + f"the TPC-H types declare no property id or rid ({len(cols)} columns, all prefixed l_ or p_)")
    texts = L.load_queries(HERE / "queries")
    hits = {q: re.findall(r"\b(?:\w+\.)?r?id\b", t, re.I) for q, t in texts.items()}
    ok2 = not any(hits.values())
    print(("ok    " if ok2 else "FAIL  ") + f"no TPC-H statement names a column id or rid (hits {hits})")
    return (not ok1) + (not ok2)


FORK_TSV = "engine/src/test/resources/postgresql/corpus/tpch.tsv"
FORK_TEST = "engine/src/test/java/com/arcadedb/query/postgresql/corpus/TpchCorpusFileTest.java"
FORK_ROWS = {"tpch-q1": "q01.sql", "tpch-q6": "q06.sql", "tpch-q14": "q14.sql", "tpch-q19": "q19.sql"}
FORK_RECORD = "FROM_FORK.txt"      # written by fork-queries: the commit, the source path and sha256sum lines of the four files


def fork_unescape(cell):
    """The statement cell of the fork's corpus files: \\\\, \\t, \\n and \\r are escapes (CorpusFile.unescape); any other backslash stays."""
    out, i = [], 0
    while i < len(cell):
        ch = cell[i]
        if ch != "\\" or i + 1 >= len(cell):
            out.append(ch)
            i += 1
            continue
        nxt = cell[i + 1]
        out.append({"t": "\t", "n": "\n", "r": "\r", "\\": "\\"}.get(nxt, "\\" + nxt))
        i += 2
    return "".join(out)


def git_show(checkout, commit, path):
    import subprocess
    return subprocess.run(["git", "-C", str(checkout), "show", f"{commit}:{path}"], check=True, capture_output=True).stdout.decode("utf-8")


def cmd_fork_queries(checkout, commit):
    """Reads tpch.tsv of the fork AT A COMMIT (git show, read only), decodes the statement column and writes the four texts to queries/
    byte for byte (no line feed added or removed). The sha256 of each text has to equal the one the fork's own TpchCorpusFileTest pins
    at that commit, else nothing is written."""
    commit = subprocess_rev(checkout, commit)
    lines = git_show(checkout, commit, FORK_TSV).split("\n")
    rows = [ln.split("\t") for ln in lines if ln and not ln.startswith("#")]
    header, rows = rows[0], rows[1:]
    assert header == ["id", "order", "tol", "status", "statement", "expected"], header
    texts = {r[0]: fork_unescape(r[header.index("statement")]) for r in rows}
    assert sorted(texts) == sorted(FORK_ROWS), sorted(texts)
    pinned = dict(re.findall(r'"(tpch-q\d+)",\s*"([0-9a-f]{64})"', git_show(checkout, commit, FORK_TEST)))
    assert sorted(pinned) == sorted(FORK_ROWS), pinned
    record = [f"commit {commit}", f"source {FORK_TSV} (statement column, decoded)", f"pinned-by {FORK_TEST}"]
    sums = []
    for rid, fn in FORK_ROWS.items():
        data = texts[rid].encode("utf-8")
        got = hashlib.sha256(data).hexdigest()
        if got != pinned[rid]:
            print(f"FAIL  {rid}: sha256 {got} is not the {pinned[rid]} that the fork's test pins; nothing written")
            return 1
        sums.append((fn, data, got))
    for fn, data, got in sums:
        (HERE / "queries" / fn).write_bytes(data)
        record.append(f"{got}  {fn}")
        print(f"wrote queries/{fn}  {len(data)} bytes  sha256 {got}  (equals the fork's pin)")
    (HERE / "queries" / FORK_RECORD).write_text("\n".join(record) + "\n", encoding="utf-8")
    return 0


def subprocess_rev(checkout, commit):
    import subprocess
    return subprocess.run(["git", "-C", str(checkout), "rev-parse", "--verify", f"{commit}^{{commit}}"], check=True, capture_output=True, text=True).stdout.strip()


def check_fork_record():
    """The four files of queries/ are the ones fork-queries wrote: their sha256 equals the record's, and the record names the commit
    of config.env."""
    rec = HERE / "queries" / FORK_RECORD
    if not rec.exists():
        print(f"OPEN  queries/{FORK_RECORD} is missing: run fork-queries <fork checkout> <commit>")
        return 0
    lines = rec.read_text(encoding="utf-8").splitlines()
    commit = next(ln.split()[1] for ln in lines if ln.startswith("commit "))
    pins = dict(ln.split("  ", 1)[::-1] for ln in lines if re.fullmatch(r"[0-9a-f]{64}  \S+", ln))
    bad = 0
    for fn in FORK_ROWS.values():
        ok = fn in pins and hashlib.sha256((HERE / "queries" / fn).read_bytes()).hexdigest() == pins[fn]
        bad += not ok
        print(("ok    " if ok else "FAIL  ") + f"{fn} is byte for byte the text of the fork's tpch.tsv at {commit[:10]} (sha256 pinned by its own test)")
    cfgfile = HERE / "config.env"
    if not cfgfile.exists():
        print("OPEN  no config.env here (the source tree of version 2): run check_kit.py in a generated study folder to check the pins")
        return bad
    m = re.search(r"^PG13_QUERIES_COMMIT='?([0-9a-f]{40})'?", cfgfile.read_text(), re.M)
    ok = bool(m) and m.group(1) == commit
    bad += not ok
    print(("ok    " if ok else "FAIL  ") + "the commit of the query files is the PG13_QUERIES_COMMIT of config.env")
    return bad


def cmd_data_smoke():
    tmp = Path(tempfile.mkdtemp(prefix="pg13-fixture-"))
    dyn = tmp / "sf1" / "social_network-sf1-x" / "dynamic"
    dyn.mkdir(parents=True)
    (dyn / "person_0_0.csv").write_text("id|firstName|lastName|gender|birthday|creationDate|locationIP|browserUsed|place\n" +
                                        "".join(f"{100 + i}|F{i}|L{i}|male|{600000000000 + i * 86400000}|1|1.1.1.1|x|{i % 5}\n" for i in range(30)), encoding="utf-8")
    (dyn / "person_knows_person_0_0.csv").write_text("Person.id|Person.id|creationDate\n" +
                                                     "".join(f"{100 + i}|{100 + j}|{1300000000000 + i}\n" for i in range(30) for j in range(i + 1, min(30, i + 4))), encoding="utf-8")
    import os
    os.environ["PG13_SNB_DIR"] = str(tmp)
    persons = list(L.gen_persons("sf1"))
    edges = list(L.gen_edges("sf1"))
    capped = list(L.gen_edges("sf1", 10))
    starts = L.pick_starts("sf1", 0, 5)
    print("persons", len(persons), "edges", len(edges), "capped edges", len(capped), "starts", starts)
    assert len(persons) == 30 and len(edges) == 84 and all(a < 110 and b < 110 for a, b, _ in capped) and len(starts) == 5
    shutil.rmtree(tmp)
    d = Path.home() / "bench-data" / "tpch"
    if (d / "sf0.01_lineitem.parquet").exists():
        c = L.cfg()
        c.update(tpch_dir=d, tpch_sf="0.01", lineitem_limit=1000)
        n = sum(len(b["l_orderkey"]) for b in L.tpch_lineitem_batches(c))
        part = L.tpch_part_frame(c)
        print("tpch sf0.01 capped lineitem rows", n, "part rows", len(part), "columns", list(part.columns))
        assert n == 1000 and len(part) > 0
    print("data-smoke ok")
    return 0


# ---------------------------------------------------------------------------------------------------------------------------------
# VERSION 2: the pins of config.env, the engine side at the pinned commit, and the plan gates
def read_config():
    cfg = {}
    for ln in (HERE / "config.env").read_text(encoding="utf-8").splitlines():
        m = re.match(r"^([A-Z0-9_]+)=(.*)$", ln)
        if m:
            cfg[m.group(1)] = m.group(2).strip().strip("'\"")
    return cfg


def check_pins():
    """config.env pins: the model is known, the commit and the jar hash have the right shape, the jar path names the commit."""
    cfg = read_config()
    bad = 0
    for key, pat in (("PG13_ENGINE_COMMIT", r"[0-9a-f]{40}"), ("PG13_QUERIES_COMMIT", r"[0-9a-f]{40}"), ("PG13_ENGINE_JAR_SHA256", r"[0-9a-f]{64}")):
        ok = re.fullmatch(pat, cfg.get(key, "")) is not None
        bad += not ok
        print(("ok    " if ok else "FAIL  ") + f"{key} has the shape of a pin")
    ok = cfg.get("PG13_TRAVERSAL_MODEL") in L.PLAN_MODELS and cfg.get("PG13_STUDY_ROLE") in ("base", "head")
    bad += not ok
    print(("ok    " if ok else "FAIL  ") + f"traversal model {cfg.get('PG13_TRAVERSAL_MODEL')} (one of {sorted(L.PLAN_MODELS)}), study role {cfg.get('PG13_STUDY_ROLE')}")
    ok = cfg.get("PG13_ENGINE_COMMIT", "?") in cfg.get("PG13_ENGINE_JAR", "") and cfg.get("PG13_ENGINE_JAR", "").endswith(".jar")
    bad += not ok
    print(("ok    " if ok else "FAIL  ") + "the jar path of config.env is under the engine commit")
    return bad


def git_try(checkout, commit, path):
    try:
        return git_show(checkout, commit, path)
    except subprocess.CalledProcessError:
        return None


def git_grep_files(checkout, commit, pattern, where):
    r = subprocess.run(["git", "-C", str(checkout), "grep", "-l", "-e", pattern, commit, "--", where], capture_output=True, text=True)
    return [ln.split(":", 1)[1] for ln in r.stdout.splitlines()]


def cmd_engine_side(checkout):
    """What the kit assumes of the engine, read at the pinned commit (git show: the working tree of the checkout is never touched). It does
    not run the engine: the smoke on the mini is the first run of any of it."""
    cfg = read_config()
    commit = subprocess_rev(checkout, cfg["PG13_ENGINE_COMMIT"])
    model = cfg["PG13_TRAVERSAL_MODEL"]
    main = "engine/src/main/java/com/arcadedb/"
    bad = 0

    def report(ok, text):
        nonlocal bad
        bad += not ok
        print(("ok    " if ok else "FAIL  ") + text)

    def contains(path, needle, text, want=True):
        src = git_try(checkout, commit, path)
        report(src is not None and ((needle in src) == want), text + f"  [{path.rsplit('/', 1)[-1]}]")

    print(f"engine side at {commit} (model {model}, role {cfg['PG13_STUDY_ROLE']})")
    contains(main + "query/postgresql/PostgreSQLQueryEngine.java", 'ENGINE_NAME = "postgresql"', 'the language name is "postgresql" (db.query("postgresql", ...))')
    contains(main + "query/QueryEngineManager.java", "register(new PostgreSQLQueryEngine.PostgreSQLQueryEngineFactory())", "the language is registered")
    contains(main + "GlobalConfiguration.java", 'POSTGRESQL_TRAVERSAL_RULE("arcadedb.postgresql.traversalRule", SCOPE.DATABASE', "the traversal setting exists (scope DATABASE)")
    contains(main + "GlobalConfiguration.java", "Boolean.class, true),\n\n  POSTGRESQL_JOIN_WARNING", "the traversal setting is on by default")
    contains(main + "query/postgresql/plan/join/BuildMemory.java", 'CAP_PROPERTY = "arcadedb.postgresql.joinMemoryMb"', "the join memory cap is the JVM property arcadedb.postgresql.joinMemoryMb")
    contains(main + "query/postgresql/plan/join/BuildMemory.java", "public static long configuredCapBytes()", "BuildMemory.configuredCapBytes() is public static (the engine gate reads it back)")
    contains(main + "query/postgresql/catalog/Column.java", 'ID         = "id"', 'the column `id` is "id"')
    contains(main + "query/postgresql/catalog/Column.java", 'RID        = "rid"', 'the record id column of a type with its own `id` is "rid"')
    contains(main + "query/postgresql/catalog/RelationalCatalog.java",
             "properties.containsKey(Column.ID) ? (properties.containsKey(Column.RID) ? null : Column.RID) : Column.ID",
             "rule B: a type with its own property id has the column rid; a type without it keeps id as the record id (edge KNOWS, LineItem, Part)")
    contains(main + "query/postgresql/catalog/RelationalCatalog.java", "List.of(drafts.get(sourceTable).referable)", "the foreign keys of source_id and target_id refer to the record id column of the endpoint table")
    idrule = git_try(checkout, commit, "engine/src/test/resources/postgresql/corpus/idrule.tsv") or ""
    report('"rows":[["id","text"],["source_id","text"],["target_id","text"],["since","integer"]]' in idrule,
           "the fork's idrule corpus shows an edge table without an own id: columns id (text), source_id, target_id, since (idr-columns-edge)")
    report('["rid","text","NO"],["id","bigint","NO"]' in idrule, "the fork's idrule corpus shows a vertex table with an own id: columns rid (text) and id (bigint), both NOT NULL (idr-columns-account)")
    report("SELECT a.name, b.name, f.since FROM account a JOIN follows f ON f.source_id = a.rid JOIN account b ON f.target_id = b.rid" in idrule,
           "the fork's idrule corpus joins an edge table to its endpoint tables on rid (idr-edge-account-account)")
    report("SELECT a.name, count(f.id) AS follows FROM account a LEFT JOIN follows f ON f.source_id = a.rid" in idrule,
           "the fork's idrule corpus counts the edge record id as f.id in a LEFT JOIN (idr-left-join-count; pair 3 of the kit)")
    plan_files = git_grep_files(checkout, commit, "getExecutionPlan", main + "query/sql/executor/InternalResultSet.java")
    report(bool(plan_files) and "extends InternalResultSet" in (git_try(checkout, commit, main + "query/postgresql/plan/PostgreSQLResultSet.java") or ""),
           "the result set of the language has the execution plan (PostgreSQLResultSet extends InternalResultSet, which has getExecutionPlan)")
    jp = main + "query/postgresql/plan/join/JoinPlanner.java"
    want = model == "bound-start"
    contains(jp, '" [traversal: start bound by "', "the walk line says its bound start (only in the bound-start engine)", want)
    contains(jp, "no bound start]", "a join with no bound start says so (only in the bound-start engine)", want)
    # the TPC-H texts at this commit: the four statements of tpch.tsv equal the files of queries/ and the pins of the fork's own test
    tsv = git_try(checkout, commit, FORK_TSV)
    test = git_try(checkout, commit, FORK_TEST)
    if tsv is None or test is None:
        report(False, "tpch.tsv and TpchCorpusFileTest exist at this commit")
    else:
        rows = [ln.split("\t") for ln in tsv.split("\n") if ln and not ln.startswith("#")]
        header, rows = rows[0], rows[1:]
        texts = {r[0]: fork_unescape(r[header.index("statement")]) for r in rows}
        pinned = dict(re.findall(r'"(tpch-q\d+)",\s*"([0-9a-f]{64})"', test))
        for rid, fn in FORK_ROWS.items():
            data = texts[rid].encode("utf-8")
            mine = (HERE / "queries" / fn).read_bytes()
            report(mine == data and hashlib.sha256(data).hexdigest() == pinned.get(rid),
                   f"{fn} is byte for byte the {rid} statement of tpch.tsv at this commit, and the fork's test pins its sha256")
    return 1 if bad else 0


def cmd_plan_selftest():
    """The plan gates (pg13lib.plan_on_check, plan_off_check) against plan texts the engine printed. Every line says what the gate has to
    answer. The texts: plan_fixtures.py (run 2, all-starts rule; fork PR 53 body, bound-start rule). One derived text is marked so."""
    import plan_fixtures as F
    tok = "TRAVERSE"
    ren = lambda t: t.replace("p.pid", "p.id")        # noqa: E731  the fixture names its key pid, the kit's statements say id
    bad = 0

    def expect(text, got, want):
        nonlocal bad
        ok = got == want
        bad += not ok
        print(("ok    " if ok else "FAIL  ") + f"{text}: gate says {got}, expected {want}")

    for p in L.PAIRS:                                  # run 2, printed by the engine of 132525868a: the all-starts rule
        on, off = F.RUN2[p]
        expect(f"all-starts model, {p}, plan of run 2 with the rule on", L.plan_on_check("all-starts", p, on, tok, off)[0], True)
        expect(f"all-starts model, {p}, plan of run 2 with the rule off", L.plan_off_check(off, tok)[0], True)
        expect(f"bound-start model, {p}, plan of run 2 with the rule on (an old engine has to be refused)", L.plan_on_check("bound-start", p, on, tok, off)[0], False)
    after = {"p1": F.PR53["p1_after"], "p2": F.PR53["p2_after"], "p3": F.PR53["p3_after"]}
    offs = {"p1": None, "p2": F.PR53["p2_off"], "p3": F.PR53["p3_off"]}
    for p in L.PAIRS:                                  # fork PR 53 body, printed by the engine of the PR head
        on = ren(after[p])
        expect(f"bound-start model, {p}, plan of PR 53 with the rule on", L.plan_on_check("bound-start", p, on, tok, offs[p])[0], True)
        expect(f"all-starts model, {p}, plan of PR 53 with the rule on (a new engine has to be refused)", L.plan_on_check("all-starts", p, on, tok, offs[p])[0], False)
    expect("any model, plan of PR 53 with the rule off (the p2 text)", L.plan_off_check(F.PR53["p2_off"], tok)[0], True)
    expect("bound-start model, p2, the plan of PR 53 before the change (walks without a bound start)", L.plan_on_check("bound-start", "p2", F.PR53["p2_before"], tok, F.PR53["p2_off"])[0], False)
    expect("bound-start model, p2, the plan with the rule on equal to the plan with it off (no note)", L.plan_on_check("bound-start", "p2", F.PR53["p2_off"], tok, F.PR53["p2_off"])[0], False)
    expect("bound-start model, p2, a rule-on plan that differs from the rule-off plan beyond the notes", L.plan_on_check("bound-start", "p2", F.PR53["p2_after"], tok, F.PR53["p3_off"])[0], False)
    expect("bound-start model, p1, a plan whose walk has no bound start note", L.plan_on_check("bound-start", "p1", ren(F.PR53["p1_before"]), tok, None)[0], False)
    expect("plan with the rule off that still says TRAVERSE", L.plan_off_check(F.PR53["p2_before"], tok)[0], False)
    expect("plan with the rule off that carries a note", L.plan_off_check(F.PR53["p2_after"], tok)[0], False)
    on, off = F.RUN2["p3"][1], F.RUN2["p3"][1]         # DERIVED, not printed: the run-2 plan of p3 with the rule off has an index nested loop; the bound-start engine adds the two notes
    derived = off.split("\n")
    derived = [ln + " [index nested loop: no bound start]" if ln.startswith("+ INDEX NESTED LOOP") else ln + " [hash join: no bound start]" if ln.startswith("+   HASH JOIN") else ln for ln in derived]
    expect("bound-start model, p3, DERIVED plan (index nested loop and hash join, each with its note) equal to the rule-off plan of run 2", L.plan_on_check("bound-start", "p3", "\n".join(derived), tok, off)[0], True)
    print(f"plan-selftest: {bad} failures")
    return 1 if bad else 0


def cmd_design_selftest():
    """Version 3: the turns of pair 1 (pg13lib.p1_turns and pg13lib.abba). No engine, no data."""
    bad = 0

    def expect(text, ok, detail=""):
        nonlocal bad
        bad += not ok
        print(("ok    " if ok else "FAIL  ") + text + (f"  [{detail}]" if detail and not ok else ""))

    c = L.cfg()
    expect(f"the registered passes of pair 1 are {L.P1_PASSES}, an even number, and the environment default says so", c["p1_passes"] == L.P1_PASSES and L.P1_PASSES % 2 == 0 and L.P1_PASSES >= 2)
    for r in range(8):
        order = L.arm_order(r)
        turns = L.p1_turns(r)
        want, seen = [], False
        for x in order:
            if x in ("C", "Z"):
                if not seen:
                    want.append("CZ")
                seen = True
            else:
                want.append(x)
        first = next(x for x in order if x in ("C", "Z"))
        expect(f"round {r}: arm order {''.join(order)} gives the turns " + " ".join(f"{t}({f})" for t, f in turns) + ", the block at the place of the first of C and Z, opened by that arm",
               [t for t, _ in turns] == want and dict(turns)["CZ"] == first, turns)
    for first in ("C", "Z"):
        for k in (2, 4, 100):
            seq = L.abba(first, k)
            runs = max(len(m.group(0)) for m in re.finditer(r"C+|Z+", "".join(seq)))
            expect(f"abba({first}, {k}): {2 * k} passes, {k} of each arm, opened by {first}, runs of at most two", len(seq) == 2 * k and seq.count("C") == k and seq.count("Z") == k and seq[0] == first and runs <= 2)
    for r in range(L.ROUNDS_WARMUP + L.ROUNDS_MEASURED):
        blocks = [f for t, f in L.p1_turns(r) if t == "CZ"]
        expect(f"round {r}: exactly one C/Z block and arms J and O once each", len(blocks) == 1 and sorted(t for t, _ in L.p1_turns(r)) == ["CZ", "J", "O"])
    opens = [dict(L.p1_turns(r))["CZ"] for r in range(1, 1 + L.ROUNDS_MEASURED)]
    print(f"info  the block is opened by {' '.join(opens)} in rounds 1 to {L.ROUNDS_MEASURED} (C {opens.count('C')}, Z {opens.count('Z')}; the cold first pass is under 0.1 percent of a block of {2 * L.P1_PASSES} passes)")
    print(f"design-selftest: {bad} failures")
    return 1 if bad else 0


if __name__ == "__main__":
    a = sys.argv[1:]
    if a[:1] == ["write-lane-texts"]:
        cmd_write_lane_texts(a[1])
    elif a[:1] == ["check"]:
        sys.exit(cmd_check(a[1]))
    elif a[:1] == ["fork-queries"]:
        sys.exit(cmd_fork_queries(a[1], a[2]))
    elif a[:1] == ["data-smoke"]:
        sys.exit(cmd_data_smoke())
    elif a[:1] == ["engine-side"]:
        sys.exit(cmd_engine_side(a[1]))
    elif a[:1] == ["plan-selftest"]:
        sys.exit(cmd_plan_selftest())
    elif a[:1] == ["design-selftest"]:
        sys.exit(cmd_design_selftest())
    else:
        print(__doc__)
        sys.exit(2)
