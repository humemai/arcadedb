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

"""Merges the shards of one run of the regression harness into the folder that a one-job run writes.

Fork only (humemai/arcadedb, PostgreSQL-style SQL prototype, fork issue #121).

    pg_regress_merge.py OUT ORDER SHARD...

Each SHARD is the folder e2e/target/pgregress of one job (it holds the folders arcadedb and postgresql). ORDER is the files in the
order of the one-job run, comma separated. OUT gets the same folders, with the file of every shard and a summary.md that has the
header of the first shard, the counts of every file in ORDER, the sum, the out-of-scope table summed by entry, and the `psql` table.
The method is unchanged: every file ran on its own fresh databases, so a shard's verdicts do not depend on the other shards.
"""

import pathlib
import shutil
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
REGISTRY = ROOT / "e2e/src/test/resources/pgregress/out-of-scope.tsv"


def fail(message):
    print("pg_regress_merge: " + message, file=sys.stderr)
    sys.exit(1)


def split_summary(text):
    """The header lines and the three tables (list of rows of cells) of one summary.md."""
    about, tables, current = [], [], []
    for line in text.split("\n"):
        if line.startswith("|"):
            current.append([cell.strip() for cell in line.strip().strip("|").split("|")])
            continue
        if current:
            tables.append(current)
            current = []
        if line.startswith("- "):
            about.append(line)
    if current:
        tables.append(current)
    if len(tables) != 3:
        fail(f"a summary.md has {len(tables)} tables, not 3")
    return about, tables


def row(cells):
    return "| " + " | ".join(cells) + " |"


def merge(subject, out, order, shards):
    about, heads, counts, commands, scope = None, None, {}, {}, {}
    for shard in shards:
        directory = shard / subject
        if not (directory / "summary.md").exists():
            fail(f"{directory}/summary.md is missing")
        header, tables = split_summary((directory / "summary.md").read_text(encoding="utf-8"))
        if about is None:
            about, heads = header, [tables[0][0], tables[1][0], tables[2][0]]
        for cells in tables[0][2:]:
            if cells[0] != "all":
                counts[cells[0].strip("`")] = cells
        for cells in tables[1][2:]:
            entry = cells[0].strip("`")
            scope.setdefault(entry, [cells[1], 0])[1] += int(cells[2])
        for cells in tables[2][2:]:
            commands[cells[0].strip("`")] = cells
        for path in directory.glob("*.tsv"):
            shutil.copy(path, out / subject / path.name)
    missing = [name for name in order if name not in commands]
    extra = [name for name in commands if name not in order]
    if missing or extra:
        fail(f"{subject}: files missing {missing}, files not in the order {extra}")

    registry = [line.split("\t")[0] for line in REGISTRY.read_text(encoding="utf-8").split("\n")
                if line and not line.startswith("#")][1:]
    lines = list(about) + [""]
    lines.append(row(heads[0]))
    lines.append("| --- |" + " ---: |" * (len(heads[0]) - 1))
    finished = [name for name in order if name in counts]
    for name in finished:
        lines.append(row(counts[name]))
    totals = [sum(int(counts[name][column]) for name in finished) for column in range(1, len(heads[0]))]
    lines.append(row(["all", *map(str, totals)]))
    lines += ["", row(heads[1]), "| --- | ---: | ---: |"]
    unknown = [entry for entry in scope if entry not in registry]
    if unknown:
        fail(f"entries that the registry does not have: {unknown}")
    for entry in registry:
        if entry in scope:
            lines.append(row([f"`{entry}`", scope[entry][0], str(scope[entry][1])]))
    lines += ["", row(heads[2]), "| --- | ---: | ---: | ---: | ---: | --- |"]
    for name in order:
        lines.append(row(commands[name]))
    (out / subject / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def main(arguments):
    if len(arguments) < 3:
        fail("usage: pg_regress_merge.py OUT ORDER SHARD...")
    out = pathlib.Path(arguments[0])
    order = [name for name in arguments[1].split(",") if name]
    shards = [pathlib.Path(argument) for argument in arguments[2:]]
    for subject in ("arcadedb", "postgresql"):
        (out / subject).mkdir(parents=True, exist_ok=True)
        merge(subject, out, order, shards)
    for shard in shards:
        # the self-tests run in one shard only
        if (shard / "self-test").is_dir():
            shutil.copytree(shard / "self-test", out / "self-test", dirs_exist_ok=True)


if __name__ == "__main__":
    main(sys.argv[1:])
