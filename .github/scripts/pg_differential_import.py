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

"""Writes the groups agent-fit and tpch of the differential corpus from the corpus files of the engine tests.

Fork only (humemai/arcadedb, PostgreSQL-style SQL prototype). Run once, and again when those files change:

    uv run python .github/scripts/pg_differential_import.py

agent-fit.sql: the statements of engine/src/test/resources/postgresql/corpus/agent-sql.tsv (fork issue #34), each text once, over
the eight tables of agent-sql-schema.sql with a few rows (snb-setup.sql). tpch.sql: Q1, Q6, Q14 and Q19 of tpch.tsv (fork issue
#13) over tpch-setup.sql, a small deterministic data set of the two tables lineitem and part. The classes are written by
`pg_differential.py label` after a run, never typed.
"""

import pathlib
import random

ROOT = pathlib.Path(__file__).resolve().parents[2]
CORPUS = ROOT / "engine/src/test/resources/postgresql/corpus"
OUT = ROOT / "postgresw/src/test/resources/differential"


def unescape(text):
    out = []
    i = 0
    while i < len(text):
        c = text[i]
        if c == "\\" and i + 1 < len(text):
            n = text[i + 1]
            if n in "ntr\\":
                out.append({"n": "\n", "t": "\t", "r": "\r", "\\": "\\"}[n])
                i += 2
                continue
        out.append(c)
        i += 1
    return "".join(out)


def rows(path):
    for line in path.read_text().splitlines():
        if line and not line.startswith("#") and not line.startswith("id\t"):
            yield line.split("\t")


def agent_fit():
    seen = {}
    for columns in rows(CORPUS / "agent-sql.tsv"):
        statement = unescape(columns[4]).strip().rstrip(";").strip()
        seen.setdefault(statement, columns[0])
    out = [
        "-- The agent-fit group: the ANSI SQL that two models wrote for 40 questions about an LDBC SNB slice (agent-sql.tsv of the",
        "-- engine tests, fork issue #34), each text once (%d of the 240 generations differ). Written by" % len(seen),
        "-- .github/scripts/pg_differential_import.py. Slow tier.",
        "--# group agent-fit slow",
        "--# setup-from snb-setup.sql",
    ]
    for number, (statement, ident) in enumerate(seen.items(), 1):
        out += [f"--@ agent-fit-{number:03d} SAME", statement]
    (OUT / "agent-fit.sql").write_text("\n".join(out) + "\n")
    return len(seen)


def snb_setup():
    schema = (CORPUS / "agent-sql-schema.sql").read_text()
    ddl = [l for l in schema.splitlines() if l.startswith("CREATE TABLE")]
    rng = random.Random(7)
    sql = list(ddl)
    sql.append("INSERT INTO Country VALUES (1, 'India'), (2, 'China'), (3, 'Germany'), (4, 'Brazil');")
    sql.append("INSERT INTO City VALUES (10, 'Mumbai', 1), (11, 'Delhi', 1), (12, 'Beijing', 2), (13, 'Berlin', 3), (14, 'Sao Paulo', 4);")
    sql.append("INSERT INTO TagClass VALUES (1, 'Person'), (2, 'OfficeHolder'), (3, 'MusicalArtist'), (4, 'Place');")
    sql.append("INSERT INTO Tag VALUES (100, 'Mahatma_Gandhi', 2), (101, 'Angela_Merkel', 2), (102, 'The_Beatles', 3), (103, 'Madonna', 3), (104, 'Paris', 4), (105, 'Lula', 2);")
    persons = []
    first = ["Ana", "Bo", "Chen", "Dev", "Eli", "Fay", "Gita", "Hans", "Ivo", "Jun", "Kim", "Lena"]
    last = ["Rao", "Li", "Silva", "Kumar", "Muller", "Wang", "Singh", "Costa", "Zhang", "Patel", "Ng", "Roy"]
    for i in range(12):
        pid = 933 + i if i < 4 else 1000 + i
        persons.append(f"({pid}, '{first[i]}', '{last[i]}', '{'female' if i % 2 else 'male'}', {1975 + rng.randrange(0, 30)}, "
                       f"{2010 + rng.randrange(0, 3)}, {10 + i % 5})")
    sql.append("INSERT INTO Person VALUES " + ", ".join(persons) + ";")
    ids = [933 + i if i < 4 else 1000 + i for i in range(12)]
    knows = set()
    while len(knows) < 18:
        a, b = rng.sample(ids, 2)
        knows.add((min(a, b), max(a, b)))
    sql.append("INSERT INTO Knows VALUES " + ", ".join(f"({a}, {b}, {2010 + rng.randrange(0, 3)})" for a, b in sorted(knows)) + ";")
    interests = sorted({(rng.choice(ids), rng.choice([100, 101, 102, 103, 104, 105])) for _ in range(20)})
    sql.append("INSERT INTO HasInterest VALUES " + ", ".join(f"({p}, {t})" for p, t in interests) + ";")
    sql.append("INSERT INTO Forum VALUES (1, 'Wall of Ana', 933), (2, 'Group about Madonna', 934), (3, 'Album 3 of Lula', 1005);")
    (OUT / "snb-setup.sql").write_text("\n".join(sql) + "\n")


def tpch():
    rng = random.Random(19)
    ddl = (ROOT / "e2e/src/test/resources/pgparity/tpch-schema.sql").read_text()
    body = "\n".join(l for l in ddl.splitlines() if not l.startswith("--"))
    tables = [t.strip().replace("\n", " ") + ";" for t in body.split(";") if t.strip()]
    types = ["PROMO ANODIZED TIN", "STANDARD POLISHED BRASS", "PROMO BURNISHED COPPER", "MEDIUM PLATED STEEL", "ECONOMY BRUSHED NICKEL"]
    brands = ["Brand#12", "Brand#23", "Brand#34", "Brand#12", "Brand#23"]
    containers = ["SM CASE", "SM BOX", "MED BAG", "LG CASE", "SM PACK", "WRAP PKG", "SM PKG", "MED BOX", "LG BOX"]
    parts = []
    for key in range(1, 21):
        parts.append(f"({key}, {round(900 + key * 1.5, 2)}, 100, '{rng.choice(types)}', '{rng.choice(brands)}', "
                     f"'{rng.choice(containers)}', {rng.randrange(1, 16)})")
    items = []
    modes = ["AIR", "AIR REG", "TRUCK", "RAIL", "SHIP"]
    instructs = ["DELIVER IN PERSON", "COLLECT COD", "NONE", "TAKE BACK RETURN"]
    for order in range(1, 121):
        year = rng.choice([1993, 1994, 1994, 1995, 1995, 1996, 1997, 1998])
        month = 9 if rng.random() < 0.25 and year == 1995 else rng.randrange(1, 13)
        day = rng.randrange(1, 29)
        flag = rng.choice(["A", "N", "R"])
        status = "F" if (year, month) < (1995, 6) else "O"
        qty = rng.randrange(1, 51)
        price = round(qty * rng.uniform(900, 2000), 2)
        discount = rng.randrange(0, 11) / 100
        tax = rng.randrange(0, 9) / 100
        items.append(f"({order}, {rng.randrange(1, 21)}, {qty}, {price}, {discount}, '{flag}', '{status}', "
                     f"'{year}-{month:02d}-{day:02d}', '{rng.choice(modes)}', {tax}, '{rng.choice(instructs)}')")
    sql = tables + ["INSERT INTO part VALUES\n  " + ",\n  ".join(parts) + ";",
                    "INSERT INTO lineitem VALUES\n  " + ",\n  ".join(items) + ";"]
    (OUT / "tpch-setup.sql").write_text("\n".join(sql) + "\n")
    out = [
        "-- TPC-H Q1, Q6, Q14 and Q19 of tpch.tsv of the engine tests (fork issue #13), unchanged, over a small data set of",
        "-- the two tables (tpch-setup.sql, seeded: 20 parts and 120 line items). Written by .github/scripts/pg_differential_import.py.",
        "--# group tpch fast",
        "--# setup-from tpch-setup.sql",
    ]
    for columns in rows(CORPUS / "tpch.tsv"):
        out += [f"--@ {columns[0]} SAME", unescape(columns[4]).strip().rstrip(";").strip()]
    (OUT / "tpch.sql").write_text("\n".join(out) + "\n")


if __name__ == "__main__":
    snb_setup()
    print("agent-fit statements:", agent_fit())
    tpch()
