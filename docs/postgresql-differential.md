# The differential job

Fork only (`humemai/arcadedb`, branch `feat/postgresql-prototype`). The same statements run on PostgreSQL 18 and on the `postgresql` language, both over the PostgreSQL wire protocol (pgjdbc), and the two answers are compared. The job fails only on a regression against a committed baseline, so a known difference never blocks a pull request and a new one is never hidden.

How it differs from the other jobs: the [parity corpus](postgresql-supported-syntax.md) compares answers in process and needs no wire, the [regression files](postgresql-regression.md) judge PostgreSQL's own tests, and the [agent measure](postgresql-agent-measure.md) judges what a model wrote. This job holds the statements an agent or an ORM writes against typical tables, labelled by the answer observed, and gates on them.

## Files

| file | what |
| --- | --- |
| `postgresw/src/test/resources/differential/*.sql` | the corpus: one group of statements per file, listed in `index.txt` |
| `postgresw/src/test/resources/differential/baseline.tsv` | what the last accepted run observed: `id`, `SAME` or `DIFFERENT`, and the kind of difference |
| `postgresw/src/test/java/com/arcadedb/postgres/PostgreSQLDifferentialTest.java` | the runner: runs both sides, judges nothing, writes `target/pg-differential/<group>.jsonl` |
| `.github/scripts/pg_differential.py` | the judge: `lint`, `selftest`, `judge`, `baseline`, `label`, and `pgcheck` (a local PostgreSQL only, to write statements) |
| `.github/scripts/pg_differential_import.py` | writes the groups `agent-fit` and `tpch` from the corpus files of the engine tests |
| `.github/workflows/pg-differential.yml` | the job |

## The corpus format

```
--# group crud fast                  a group: its name and its tier, fast or slow
--# setup-from shop-setup.sql        statements that run first on both sides (or `--# setup` and the statements below it)
--@ crud-09 SAME                     a statement: its id (the group name and a number), and its class
INSERT INTO ...                     the statement as written, up to the next directive
--@ crud-10 KNOWN-DIFFERENT diff:Errors the reason: diff:<section of docs/postgresql-differences.md> or issue:#<fork issue>
--! rollback                        flags: rollback (between BEGIN and ROLLBACK), extended (extended protocol), ordered, unordered
--! param long 3                    a parameter of the extended protocol: null, bool, int, long, double, string, timestamp, jsonb
```

Each group starts with an empty database on each side. The statements of a group run in order on one connection of each side, so a write is seen by the statements after it. A statement with `?` takes its parameters from the `--! param` lines.

| class | meaning |
| --- | --- |
| `SAME` | both sides give the same answer |
| `KNOWN-DIFFERENT` | the answers differ, and the reason names the difference |
| `REFUSED-EXPECTED` | the language refuses a statement that PostgreSQL runs, and must never answer it with other rows |

## What is compared

Rows (a multiset, unless the statement has an `ORDER BY` outside every parenthesis), the column names, the column types where the language gives one, the number of rows or of changed rows, and the SQLSTATE of an error. Not compared: the text of an error message, and time. Floating point values are compared to 9 digits, `json` and `jsonb` by value.

| kind | difference |
| --- | --- |
| `rows`, `columns`, `types`, `count`, `shape` | both succeed and the answers differ (`shape`: rows on one side, a count on the other) |
| `sqlstate` | both fail, with other codes |
| `refused:<code>` | PostgreSQL succeeds and the language fails |
| `accepted` | PostgreSQL fails and the language succeeds |

## What fails the job

A regression: a statement that the baseline has as `SAME` and that now differs, a statement of class `SAME` that differs, a refused statement (`refused:`) that now answers with other data (`rows`, `columns`, `count`, `shape`), a setup statement that differs, or a group that did not run to its end. A statement that is `KNOWN-DIFFERENT` and now the same is listed as improved: change its class to `SAME` and the baseline line with `pg_differential.py label` and `baseline`.

## Tiers

| tier | groups | statements | when |
| --- | ---: | ---: | --- |
| fast | 20 | 447 | every pull request into `feat/postgresql-prototype` |
| all | 22 | 600 | every push to `feat/postgresql-prototype` (after each merge), and a run by hand (`tier` input) |

The two slow groups are `windows` and `agent-fit` (139 statements that models wrote, 14 of window functions). The first full run of the job took 3 min 49 s in all, 3 min 15 s of it for the statements (CI run 47769189443), so the fast tier is far under the 15 minutes of a pull request check. GitHub starts a `schedule` only from the default branch, and this file is on the prototype branch, so "everything, every night" is the run after each merge. A failed run after a merge opens or comments on the issue "slow CI: PostgreSQL prototype - differential failed" (`.github/actions/pg-slow-ci-report`).

A pull request judges only the statements of the tier it ran; the baseline lines of the other groups stay as they are.

## Run it

The workflow runs it. By hand, with a Docker daemon: `./mvnw package -pl postgresw -am "-Dsurefire.includes=**/postgres/PostgreSQLDifferentialTest.java" -Dpgdiff.run=true -Dpgdiff.tier=fast`, then `uv run python .github/scripts/pg_differential.py judge postgresw/target/pg-differential`. `-Dpgdiff.groups=crud,joins` runs the named groups. After a run that was accepted, `uv run python .github/scripts/pg_differential.py baseline postgresw/target/pg-differential` writes the baseline.
