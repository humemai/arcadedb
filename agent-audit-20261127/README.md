# Agent audit of the `postgresql` language, 2026-11-27

What an agent runs into when it writes ordinary PostgreSQL 18 against the `postgresql` language of the prototype. This folder holds the inputs, the harness, the analysis scripts, and the answers of both sides, statement by statement. The design note that uses the audit is [`../design/PG-DESIGN-20261127.md`](../design/PG-DESIGN-20261127.md), and the counts on [issue 248](https://github.com/humemai/arcadedb/issues/248) are the ones of record.

## Method

1. A blind corpus (`corpus-blind.sql`, 267 statements) was written by an agent that was told only "PostgreSQL 18", given a task and the database's own `information_schema`, and given no notes on the dialect. It has five scenarios: `memory` (an agent memory store), `web` (a web application), and three smaller web scenarios for schema discovery, usual mistakes, and transactions.
2. `extra.sql` adds probe groups that are not a frequency sample: `ddl-probes`, `features`, `design`, `followups`, and `followups2`.
3. `fallbacks.sql` holds my hand replacements, marked `--! fallback`, for statements the language refused. `merge_corpus.py` joins the three files into one corpus, with asserts that the blind statements stay unchanged.
4. The harness (a Java test class, a workflow, and an ORM script, all in the patch below) runs every statement over the PostgreSQL wire protocol on PostgreSQL 18 and on the language, against the same data, in two runs. The adapted run uses the replacements where there are any. The as-written run uses only the statements as the agent wrote them (`*-strict.jsonl`). Each statement records columns, rows, row count, the SQLSTATE, and the error text of each side.
5. `analyze.py` compares both sides and names each statement `same`, `different answer`, `succeeds where PostgreSQL refuses`, or `refused` with its SQLSTATE. `share.py` gives each of the 267 statements exactly one outcome; every judgement made by reading is a named set at the top of the file, and the script asserts that no statement is left unjudged. `show.py` prints chosen statements in full.
6. An ORM check (`results/orm-pg.txt` and `results/orm-arc.txt`) runs a typical SQLAlchemy and psycopg session on both sides.

The corpus was written by an agent for an audit, so it is a fit sample and not a held-out one. "Same" means the same columns, rows, and count, or the same SQLSTATE. Statements marked `volatile` (clock, version, schema name) are equal by shape only.

## Result, generated from `results/share-run4.json`

| outcome of the adapted run | statements |
| --- | ---: |
| same | 119 |
| refused, no way out | 82 |
| knock-on | 36 |
| refused, names a way out | 18 |
| confusing | 9 |
| answers another value | 3 |
| total | 267 |

| area | statements | same, adapted run | same, as written |
| --- | ---: | ---: | ---: |
| schema statements | 33 | 5 | 1 |
| writes | 42 | 14 | 0 |
| queries | 101 | 46 | 0 |
| transactions and session | 25 | 18 | 16 |
| schema discovery | 32 | 11 | 2 |
| usual mistakes | 34 | 25 | 5 |
| all | 267 | 119 | 24 |

A "knock-on" statement fails or differs because an earlier statement had to be replaced or was refused. "Confusing" is an error that points the wrong way. The as-written run only separates `same` from `not the same`.

## Files

| file | what it is |
| --- | --- |
| `corpus-blind.sql`, `extra.sql`, `fallbacks.sql` | the inputs described above |
| `harness-on-d88fa5c59b.patch` | the harness, as a patch on engine commit `d88fa5c59b` |
| `merge_corpus.py`, `analyze.py`, `share.py`, `show.py` | corpus merge, comparison, outcome counts, and printing |
| `results/*.jsonl` | the answers of both sides, one line per statement |
| `results/share-run4.json` | the counts above, with the statement ids of each outcome |

## Notes

- The harness ran on a temporary branch that is deleted. Apply the patch with `git apply`; the mail headers are stripped of the address. The test password is `CHANGE_ME` in this copy and belongs to a throwaway container.
- `write-conflicts-first-run.jsonl` is the first run of the conflict probes, kept next to the run that replaced it.
- The language has moved since this run. Read the issues and the [measure page](https://github.com/humemai/arcadedb/blob/feat/postgresql-prototype/docs/postgresql-agent-measure.md) for the present state, and do not compare their numbers directly with these.
