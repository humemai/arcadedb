#!/usr/bin/env python3
#
# Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
# SPDX-License-Identifier: Apache-2.0
#

"""The judge of the differential job: the same statements on PostgreSQL 18 and on the postgresql language, over the wire.

Fork only (humemai/arcadedb, PostgreSQL-style SQL prototype). Format and rules: docs/postgresql-differential.md.

    pg_differential.py lint                       check the corpus files (classes, reasons, ids)
    pg_differential.py selftest                   check the judge itself on made-up answers
    pg_differential.py judge RUN_DIRECTORY        compare the two answers of every statement, write report.json and summary.md
                                                  in the run directory, and fail on a regression against the baseline
    pg_differential.py baseline RUN_DIRECTORY     write what a run observed into the baseline (the ids of the run only)
    pg_differential.py label RUN_DIRECTORY        write the class of every statement of a run into the corpus files, as observed
    pg_differential.py pgcheck [GROUP ...]        run the corpus on a local PostgreSQL 18 only, to author statements
                                                  (uv run --with 'psycopg[binary]'; needs PGDIFF_DSN, a server where the
                                                  user may create databases)

RUN_DIRECTORY is postgresw/target/pg-differential, or the artifact `pg-differential` of a CI run: one `<group>.jsonl` per group,
written by PostgreSQLDifferentialTest, which judges nothing. Everything judged is here.
"""

import collections
import json
import math
import os
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
RESOURCES = ROOT / "postgresw/src/test/resources/differential"
BASELINE = RESOURCES / "baseline.tsv"
RUN = ROOT / "postgresw/target/pg-differential"

CLASSES = ("SAME", "KNOWN-DIFFERENT", "REFUSED-EXPECTED")
# kinds of a difference where both sides answered a success and the answers are not the same
WRONG_DATA = ("rows", "columns", "count", "shape")
FLOATS = ("float4", "float8")
UNKNOWN_TYPES = ("", "unknown", "null", None)


# ---------------------------------------------------------------------------------------------------------------------
# the corpus


class Item:
    def __init__(self, group, ident, cls, reason):
        self.group = group
        self.id = ident
        self.cls = cls
        self.reason = reason
        self.sql = ""
        self.flags = []
        self.params = []
        self.line = 0


class Group:
    def __init__(self, name, tier, source):
        self.name = name
        self.tier = tier
        self.source = source
        self.setup = ""
        self.items = []


def read_corpus(directory=RESOURCES):
    """The groups of the corpus, in the order of index.txt. The same format is read by PostgreSQLDifferentialTest."""
    groups = []
    names = [n.strip() for n in (directory / "index.txt").read_text().splitlines() if n.strip() and not n.startswith("#")]
    for name in names:
        group = None
        item = None
        block = None
        body = []

        def flush():
            text = "\n".join(body).strip()
            if block == "setup" and group is not None:
                group.setup = text
            elif block == "sql" and item is not None:
                item.sql = text
            body.clear()

        for number, line in enumerate((directory / name).read_text().splitlines(), 1):
            if line.startswith("--# group "):
                flush()
                words = line[len("--# group "):].split()
                group = Group(words[0], words[1] if len(words) > 1 else "fast", name)
                groups.append(group)
                item = None
                block = None
            elif line.startswith("--# setup-from "):
                group.setup = (directory / line[len("--# setup-from "):].strip()).read_text().strip()
            elif line.rstrip() == "--# setup":
                flush()
                item = None
                block = "setup"
            elif line.startswith("--@ "):
                flush()
                words = line[4:].split(None, 2)
                item = Item(group.name, words[0], words[1] if len(words) > 1 else "", words[2] if len(words) > 2 else "")
                item.line = number
                group.items.append(item)
                block = "sql"
            elif line.startswith("--! "):
                words = line[4:].split(None, 2)
                if item is None:
                    raise SystemExit(f"{name}:{number}: a directive outside an item")
                if words[0] == "param":
                    item.params.append((words[1], words[2] if len(words) > 2 else ""))
                else:
                    item.flags.append(words[0])
            else:
                body.append(line)
        flush()
    return groups


def lint(groups):
    problems = []
    seen = set()
    for group in groups:
        if group.tier not in ("fast", "slow"):
            problems.append(f"{group.name}: tier {group.tier!r}, expected fast or slow")
        if not group.items:
            problems.append(f"{group.name}: no statement")
        for item in group.items:
            where = f"{group.source}:{item.line} {item.id}"
            if item.id in seen:
                problems.append(f"{where}: id used twice")
            seen.add(item.id)
            if not item.id.startswith(group.name + "-"):
                problems.append(f"{where}: the id of a statement of group {group.name} starts with {group.name}-")
            if item.cls not in CLASSES:
                problems.append(f"{where}: class {item.cls!r}, expected one of {', '.join(CLASSES)}")
            if item.cls == "KNOWN-DIFFERENT" and not re.match(r"(diff|issue):\S", item.reason):
                problems.append(f"{where}: KNOWN-DIFFERENT needs a reason that starts with diff:<section of "
                                f"docs/postgresql-differences.md> or issue:#<number of a fork issue>")
            if item.cls == "REFUSED-EXPECTED" and not item.reason:
                problems.append(f"{where}: REFUSED-EXPECTED needs a reason")
            if not item.sql:
                problems.append(f"{where}: empty statement")
            if "TODO" in item.reason:
                problems.append(f"{where}: reason is a TODO")
            for flag in item.flags:
                if flag not in ("rollback", "extended", "ordered", "unordered"):
                    problems.append(f"{where}: unknown flag {flag}")
    return problems


def is_ordered(item):
    """Whether the row order is part of the answer: an ORDER BY outside every parenthesis, unless a flag says otherwise."""
    if "ordered" in item["flags"]:
        return True
    if "unordered" in item["flags"]:
        return False
    out = []
    depth = 0
    quote = None
    for c in item["sql"]:
        if quote:
            if c == quote:
                quote = None
            out.append(" ")
        elif c in "'\"":
            quote = c
            out.append(" ")
        elif c == "(":
            depth += 1
            out.append(" ")
        elif c == ")":
            depth -= 1
            out.append(" ")
        else:
            out.append(c if depth == 0 else " ")
    top = out
    return re.search(r"\border\s+by\b", "".join(top), re.IGNORECASE) is not None


# ---------------------------------------------------------------------------------------------------------------------
# the judgement of one statement


def cell(value, pg_type):
    """One value of a row in the form in which the two sides are compared."""
    if value is None:
        return None
    if pg_type in FLOATS:
        try:
            number = float(value)
            return "nan" if math.isnan(number) else "%.9g" % number
        except ValueError:
            return value
    if pg_type in ("json", "jsonb"):
        try:
            return json.dumps(json.loads(value), sort_keys=True)
        except ValueError:
            return value
    if pg_type == "bool":
        return {"t": "true", "f": "false"}.get(value.lower(), value.lower())
    return value


def compare(pg, arc, ordered):
    """None when the two answers are the same, else the kind of the difference."""
    if pg.get("ok") and arc.get("ok"):
        pg_rows, arc_rows = "columns" in pg, "columns" in arc
        if pg_rows != arc_rows:
            return "shape"
        if not pg_rows:
            return None if pg.get("count") == arc.get("count") else "count"
        if pg["columns"] != arc["columns"]:
            return "columns"
        if pg["count"] != arc["count"]:
            return "rows"
        pg_types = pg["types"]
        left = [tuple(cell(v, t) for v, t in zip(row, pg_types)) for row in pg["rows"]]
        right = [tuple(cell(v, t) for v, t in zip(row, pg_types)) for row in arc["rows"]]
        if not ordered:
            left.sort(key=lambda row: json.dumps(row))
            right.sort(key=lambda row: json.dumps(row))
        if left != right:
            return "rows"
        for want, got in zip(pg_types, arc["types"]):
            if got not in UNKNOWN_TYPES and got != want:
                return "types"
        return None
    if not pg.get("ok") and not arc.get("ok"):
        return None if pg.get("state") == arc.get("state") else "sqlstate"
    if pg.get("ok"):
        return "refused:" + str(arc.get("state"))
    return "accepted"


def observed(line):
    kind = compare(line["pg"], line["arc"], is_ordered(line))
    return ("SAME", "-") if kind is None else ("DIFFERENT", kind)


def refused(kind):
    return kind.startswith("refused:")


def status(cls, verdict, kind, base):
    """What the observation means for the gate: ok, regression, improved (the class is stale), or new (no baseline yet)."""
    if cls == "SETUP":
        return "ok" if verdict == "SAME" else "regression"
    if base is not None:
        base_verdict, base_kind = base
        if base_verdict == "SAME" and verdict != "SAME":
            return "regression"
        if refused(base_kind) and kind in WRONG_DATA:
            return "regression"
    if cls == "SAME" and verdict != "SAME":
        return "regression"
    if cls == "REFUSED-EXPECTED" and kind in WRONG_DATA:
        return "regression"
    if cls != "SAME" and verdict == "SAME":
        return "improved"
    if base is None:
        return "new"
    return "ok"


def read_baseline(path=BASELINE):
    baseline = {}
    if path.exists():
        for line in path.read_text().splitlines():
            if line and not line.startswith("#"):
                ident, verdict, kind = line.split("\t")
                baseline[ident] = (verdict, kind)
    return baseline


def write_baseline(baseline, path=BASELINE):
    head = ("# Baseline of the differential job (docs/postgresql-differential.md): what the last accepted run observed for each\n"
            "# statement. Written by `pg_differential.py baseline`; the job fails when a statement is worse than its line here.\n"
            "# id\tverdict\tkind\n")
    path.write_text(head + "".join(f"{i}\t{v}\t{k}\n" for i, (v, k) in sorted(baseline.items())))


def read_run(directory):
    lines = []
    for path in sorted(pathlib.Path(directory).glob("*.jsonl")):
        for text in path.read_text().splitlines():
            if text.strip():
                lines.append(json.loads(text))
    return lines


def judge(directory, groups, baseline, tier):
    run = read_run(directory)
    by_id = {line["id"]: line for line in run}
    problems = []
    rows = []
    wanted = [(g, i) for g in groups if tier == "all" or g.tier == "fast" for i in g.items]
    for group, item in wanted:
        line = by_id.get(item.id)
        if line is None:
            problems.append(f"{item.id}: not in the run (the group did not run to its end)")
            continue
        if line["sql"].strip() != item.sql.strip():
            problems.append(f"{item.id}: the runner read another statement than the corpus has")
        if line["class"] != item.cls:
            problems.append(f"{item.id}: the runner read class {line['class']}, the corpus has {item.cls}")
        verdict, kind = observed(line)
        rows.append(dict(id=item.id, group=group.name, cls=item.cls, reason=item.reason, verdict=verdict, kind=kind,
                         status=status(item.cls, verdict, kind, baseline.get(item.id)), sql=line["sql"],
                         pg=line["pg"], arc=line["arc"]))
    for group in groups:
        if tier == "all" or group.tier == "fast":
            for line in run:
                if line["group"] == group.name and line["class"] == "SETUP":
                    verdict, kind = observed(line)
                    rows.append(dict(id=line["id"], group=group.name, cls="SETUP", reason="", verdict=verdict, kind=kind,
                                     status=status("SETUP", verdict, kind, None), sql=line["sql"], pg=line["pg"],
                                     arc=line["arc"]))
    return rows, problems


def summary(rows, problems, about):
    out = ["# Differential run: PostgreSQL 18 and the postgresql language, over the wire", ""]
    if about:
        out += ["| | |", "| --- | --- |"] + [f"| {k} | {v} |" for k, v in about] + [""]
    statements = [r for r in rows if r["cls"] != "SETUP"]
    table = collections.Counter((r["cls"], r["verdict"]) for r in statements)
    out += [f"{len(statements)} statements.", "", "| class | same | different | all |", "| --- | ---: | ---: | ---: |"]
    for cls in CLASSES:
        same, different = table[(cls, "SAME")], table[(cls, "DIFFERENT")]
        out.append(f"| {cls} | {same} | {different} | {same + different} |")
    total_same = sum(1 for r in statements if r["verdict"] == "SAME")
    out.append(f"| all | {total_same} | {len(statements) - total_same} | {len(statements)} |")
    out.append("")
    kinds = collections.Counter(r["kind"] for r in statements if r["verdict"] == "DIFFERENT")
    if kinds:
        out += ["| kind of difference | statements |", "| --- | ---: |"] + [f"| `{k}` | {n} |" for k, n in sorted(kinds.items())]
        out.append("")
    for title, key in (("Regressions", "regression"), ("Improved, the class is stale", "improved"),
                       ("Not in the baseline yet", "new")):
        picked = [r for r in rows if r["status"] == key]
        if picked:
            out += [f"## {title} ({len(picked)})", "", "| id | class | observed | PostgreSQL | postgresql |", "| --- | --- | --- | --- | --- |"]
            for r in picked[:60]:
                out.append(f"| `{r['id']}` | {r['cls']} | {r['verdict']} {r['kind']} | {short(r['pg'])} | {short(r['arc'])} |")
            out.append("")
    if problems:
        out += ["## Harness problems", ""] + [f"- {p}" for p in problems] + [""]
    return "\n".join(out)


def short(answer):
    if not answer.get("ok"):
        return "`%s` %s" % (answer.get("state"), (answer.get("text") or answer.get("message") or "")[:60].replace("|", "/"))
    if "columns" in answer:
        return "%s rows" % answer["count"]
    return "count %s" % answer.get("count")


def command_judge(arguments):
    directory = pathlib.Path(arguments[0]) if arguments else RUN
    tier = os.environ.get("PGDIFF_TIER", "fast")
    groups = read_corpus()
    baseline = read_baseline()
    rows, problems = judge(directory, groups, baseline, tier)
    about = []
    if (directory / "about.tsv").exists():
        about = [tuple(line.split("\t", 1)) for line in (directory / "about.tsv").read_text().splitlines()[1:]]
    report = dict(about=about, tier=tier, statements=rows, problems=problems)
    (directory / "report.json").write_text(json.dumps(report, indent=1))
    text = summary(rows, problems, about)
    (directory / "summary.md").write_text(text)
    print(text)
    failed = [r for r in rows if r["status"] == "regression"]
    for r in failed:
        print(f"REGRESSION {r['id']}: class {r['cls']}, observed {r['verdict']} {r['kind']}", file=sys.stderr)
    for p in problems:
        print(f"PROBLEM {p}", file=sys.stderr)
    return 1 if failed or problems else 0


def command_baseline(arguments):
    directory = pathlib.Path(arguments[0]) if arguments else RUN
    baseline = read_baseline()
    for line in read_run(directory):
        if line["class"] != "SETUP":
            baseline[line["id"]] = observed(line)
    ids = {i.id for g in read_corpus() for i in g.items}
    baseline = {k: v for k, v in baseline.items() if k in ids}
    write_baseline(baseline)
    print(f"baseline: {len(baseline)} statements")
    return 0


def command_label(arguments):
    """Write the class of every observed statement into the corpus files: SAME, REFUSED-EXPECTED for a refusal where PostgreSQL
    answers, else KNOWN-DIFFERENT with the reason of the file or TODO. A reason that is already there stays."""
    directory = pathlib.Path(arguments[0]) if arguments else RUN
    seen = {line["id"]: observed(line) for line in read_run(directory) if line["class"] != "SETUP"}
    for name in sorted({g.source for g in read_corpus()}):
        path = RESOURCES / name
        out = []
        for text in path.read_text().splitlines():
            if text.startswith("--@ "):
                words = text[4:].split(None, 2)
                if words[0] in seen:
                    verdict, kind = seen[words[0]]
                    reason = words[2] if len(words) > 2 else ""
                    if verdict == "SAME":
                        cls, reason = "SAME", ""
                    elif refused(kind):
                        cls = "REFUSED-EXPECTED"
                        reason = reason if reason and not reason.startswith("TODO") else "TODO " + kind
                    else:
                        cls = "KNOWN-DIFFERENT"
                        reason = reason if reason and not reason.startswith("TODO") else "TODO " + kind
                    text = f"--@ {words[0]} {cls}" + (f" {reason}" if reason else "")
            out.append(text)
        path.write_text("\n".join(out) + "\n")
    return 0


# ---------------------------------------------------------------------------------------------------------------------
# a local PostgreSQL only, to write statements


def command_pgcheck(arguments):
    import psycopg  # noqa: only here, so that the judge needs no package

    dsn = os.environ["PGDIFF_DSN"]
    bad = 0
    for group in read_corpus():
        if arguments and group.name not in arguments:
            continue
        with psycopg.connect(dsn, autocommit=True) as admin:
            admin.execute("DROP DATABASE IF EXISTS pgdiff_check WITH (FORCE)")
            admin.execute("CREATE DATABASE pgdiff_check")
        with psycopg.connect(dsn.rsplit("/", 1)[0] + "/pgdiff_check", autocommit=True) as conn:
            for part in split_setup(group.setup):
                try:
                    conn.execute(part)
                except psycopg.Error as e:
                    bad += 1
                    print(f"{group.name} SETUP {part[:70]!r}: {e.sqlstate} {e}")
            for item in group.items:
                if item.params:
                    print(f"{item.id:28} skipped (parameters)")
                    continue
                try:
                    cur = conn.cursor()
                    if "rollback" in item.flags:
                        conn.execute("BEGIN")
                    cur.execute(item.sql)
                    note = f"rows={cur.rowcount}"
                    if cur.description:
                        cur.fetchall()
                    if "rollback" in item.flags:
                        conn.execute("ROLLBACK")
                    print(f"{item.id:28} ok {note}")
                except psycopg.Error as e:
                    if "rollback" in item.flags:
                        conn.execute("ROLLBACK")
                    print(f"{item.id:28} ERR {e.sqlstate} {str(e).splitlines()[0][:90]}")
    return 1 if bad else 0


def split_setup(text):
    parts = []
    current = []
    for line in text.splitlines():
        current.append(line)
        if line.rstrip().endswith(";"):
            parts.append("\n".join(current).strip())
            current = []
    if "".join(current).strip():
        parts.append("\n".join(current).strip())
    return parts


# ---------------------------------------------------------------------------------------------------------------------
# the judge on made-up answers


def selftest():
    def ok(rows=None, types=None, columns=None, count=0):
        if rows is None:
            return dict(ok=True, count=count)
        return dict(ok=True, columns=columns or ["a"], types=types or ["int4"], rows=rows, count=len(rows))

    def err(state):
        return dict(ok=False, state=state, message="x")

    def line(sql, pg, arc, flags=()):
        return dict(sql=sql, flags=list(flags), pg=pg, arc=arc)

    cases = [
        (line("select 1", ok([["1"]]), ok([["1"]])), "SAME"),
        (line("select a from t", ok([["1"], ["2"]]), ok([["2"], ["1"]])), "SAME"),
        (line("select a from t order by a", ok([["1"], ["2"]]), ok([["2"], ["1"]])), "rows"),
        (line("select a from t order by a", ok([["1"], ["2"]]), ok([["1"], ["2"]])), "SAME"),
        (line("select sum(a) over (order by a) from t", ok([["1"], ["2"]]), ok([["2"], ["1"]])), "SAME"),
        (line("select 'order by' from t", ok([["1"], ["2"]]), ok([["2"], ["1"]])), "SAME"),
        (line("select 1", ok([["1"]]), ok([["1"]], columns=["b"])), "columns"),
        (line("select 1", ok([["1"]]), ok([["1"]], types=["int8"])), "types"),
        (line("select 1", ok([["1"]]), ok([["1"]], types=["unknown"])), "SAME"),
        (line("select 1.0", ok([["0.1"]], types=["float8"]), ok([["0.10000000000000001"]], types=["float8"])), "SAME"),
        (line("select 1", ok([["1"]]), ok([["2"]])), "rows"),
        (line("update t", ok(count=2), ok(count=3)), "count"),
        (line("update t", ok(count=2), ok([["1"]])), "shape"),
        (line("select 1", err("42P01"), err("42P01")), "SAME"),
        (line("select 1", err("42P01"), err("42703")), "sqlstate"),
        (line("select 1", ok([["1"]]), err("0A000")), "refused:0A000"),
        (line("select 1", err("42P01"), ok([["1"]])), "accepted"),
        (line("select '{}'::jsonb", ok([['{"a":1,"b":2}']], types=["jsonb"]), ok([['{"b":2,"a":1}']], types=["jsonb"])), "SAME"),
    ]
    failures = []
    for entry, want in cases:
        verdict, kind = observed(entry)
        got = "SAME" if verdict == "SAME" else kind
        if got != want:
            failures.append(f"{entry['sql']!r}: wanted {want}, got {got}")
    gate = [
        (("SAME", "DIFFERENT", "rows", None), "regression"),
        (("SAME", "SAME", "-", ("SAME", "-")), "ok"),
        (("KNOWN-DIFFERENT", "DIFFERENT", "rows", ("DIFFERENT", "rows")), "ok"),
        (("KNOWN-DIFFERENT", "SAME", "-", ("DIFFERENT", "rows")), "improved"),
        (("REFUSED-EXPECTED", "DIFFERENT", "refused:0A000", ("DIFFERENT", "refused:0A000")), "ok"),
        (("REFUSED-EXPECTED", "DIFFERENT", "rows", ("DIFFERENT", "refused:0A000")), "regression"),
        (("REFUSED-EXPECTED", "SAME", "-", ("DIFFERENT", "refused:0A000")), "improved"),
        (("KNOWN-DIFFERENT", "DIFFERENT", "rows", ("SAME", "-")), "regression"),
        (("KNOWN-DIFFERENT", "DIFFERENT", "rows", None), "new"),
        (("SETUP", "DIFFERENT", "refused:0A000", None), "regression"),
    ]
    for (cls, verdict, kind, base), want in gate:
        got = status(cls, verdict, kind, base)
        if got != want:
            failures.append(f"gate {cls} {verdict} {kind} {base}: wanted {want}, got {got}")
    for failure in failures:
        print("FAIL", failure, file=sys.stderr)
    print(f"selftest: {len(cases)} answers and {len(gate)} gate cases, {len(failures)} failed")
    return 1 if failures else 0


def main(argv):
    if not argv:
        print(__doc__)
        return 2
    command, arguments = argv[0], argv[1:]
    if command == "lint":
        groups = read_corpus()
        problems = lint(groups)
        for p in problems:
            print("LINT", p, file=sys.stderr)
        print(f"lint: {len(groups)} groups, {sum(len(g.items) for g in groups)} statements, {len(problems)} problems")
        return 1 if problems else 0
    if command == "selftest":
        return selftest()
    if command == "judge":
        return command_judge(arguments)
    if command == "baseline":
        return command_baseline(arguments)
    if command == "label":
        return command_label(arguments)
    if command == "pgcheck":
        return command_pgcheck(arguments)
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
