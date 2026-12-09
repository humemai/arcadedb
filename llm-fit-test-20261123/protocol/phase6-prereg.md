# Pre-registration, phase 6: the agentic memory-task study on the current head of the postgresql prototype

Written 2026-12-09 before any model call of this phase (the base store, the gold check and the dry runs call no model).

## 1. What this is

Same-engine, same-day numbers for three arms of the phase 5 task study, for an upstream issue. It is a new run on a new engine head, not a replacement of anything: phase 5 (head `7e390b4630`) and its addenda stay as they are.

- Engine: head `b16ee4ce0a51c6b7fc1a2b948f846af284b55556` of `humemai/arcadedb` branch `feat/postgresql-prototype` (read from GitHub 2026-12-09; subject: "regression harness: a DROP or ALTER whose dependency rests on a refused set-up is blocked, not wrong (#572) (#574)"). Engine jar built by `phase6_build_engine.sh` (docker, same recipe as `phase5c_build_engine.sh`), sha256 `1c71ac17406e53a73ab163ff651afc9bd92e1e65a7071e58a7d8003fb455e4e9`. The jar directory is the phase 2 one with this engine jar and lz4-java 1.15.0 (the engine pom moved from 1.14.1 to 1.15.0 since phase 2; nothing else in the engine pom changed). All three arms run on this one jar.
- Arms: `pg` (the postgresql language of the prototype), `sql_script` (ArcadeDB native SQL; a call with several statements runs as one `sqlscript`, a single statement as one `sql` command; addendum 2 of phase 5 found the multi-statement path necessary, so it is kept), `cypher` (openCypher). DuckDB is not run in this phase.
- Models: `claude-haiku-5-5`, `claude-sonnet-5-5`, `claude-opus-5-5`: the same ids phase 5 used, so this is a rerun on a new engine, not a new-model run. Order Haiku, Sonnet, Opus.
- Tasks: the same 28 tasks (`phase5_tasks.py`, frozen file `phase5_tasks_frozen.json` sha256 `682453bddf486b396000e372ab48aafc8bb3f2b33e53bc6f014c2bc02e6eb9fe`), same seed 20261124, same store (120 memories, 12 persons, 8 topics, 32 facts), 3 runs per task, model and arm: 28 x 3 x 3 x 3 = 756 runs. At most 12 tool calls per task. Prompts unchanged (`prompts/p5_system.txt`, `p5_tool.json`, `p5_language.json`), effort medium, max_tokens 8000, the registered loop `phase5.run_task`.
- Scoring: unchanged from phase 5 (state compared with the gold state after the registered normalisation of prose, plus the answers). Task C1 stays in the headline although its gold is ambiguous (known defect, phase 5 result); the table without C1 is reported next to it, post hoc.

## 2. Changes forced by the hard cuts (language: `id` only a declared column, `rid` the record id, real foreign keys, CREATE TABLE)

None to tasks, prompts or grading. Checked before any model call: the base store builds on the new jar; the catalog the engine reports is used as it is (vertex tables `rid text GENERATED ALWAYS AS IDENTITY` plus the declared `id`; edge tables now `rid` as primary key and real `FOREIGN KEY ... REFERENCES` on `source_id` and `target_id`); the registered gold operations reproduce the reference state on the new jar for pg, sql and cypher (28 of 28 each); the `sql_script` path is exercised by its dry run. If the smoke finds a harness-schema mismatch the fix is listed in section 6 before the full run.

## 3. Readings, fixed before the run

Per model and arm: success with the Wilson 95 percent interval and the task bootstrap (registered `table`), per family, error calls by class and SQLSTATE. pg against each other arm by the registered rule: disjoint Wilson intervals mean distinguishable, overlap means not distinguishable, never equal. The same three arms in phase 5 (pg on `7e390b4630`, pg on `d5cf2af42e`, `sql_script`, cypher) are shown beside as history, labelled with their heads.

## 4. Spend cap and stop rule

Hard cap for the whole phase: 20 USD, counted in its own ledger `ledger6.json` (smoke included). Per cell: the estimate is scenario B of the registered estimate, computed from the dry runs of this phase (`estimate6.json`: the stub's request sizes, twice the stub's calls, 500 output tokens per turn); the cell stops when its measured cost would pass 1.25 times that estimate, and a run does not start if the phase spend plus one pessimistic run would pass 20 USD. Scenario A (stub calls, 150 output tokens) is the likely case.

| model | arm | scenario A | scenario B = cell estimate | stop at 1.25 x B |
|---|---|---|---|---|
| Haiku 5.5 | pg / sql_script / cypher | 0.073 / 0.064 / 0.063 | 0.236 / 0.215 / 0.214 | 0.295 / 0.269 / 0.268 |
| Sonnet 5.5 | pg / sql_script / cypher | 1.308 / 1.179 / 1.171 | 4.435 / 4.094 / 4.079 | 5.544 / 5.118 / 5.099 |
| Opus 5.5 | pg / sql_script / cypher | 2.617 / 2.359 / 2.342 | 8.871 / 8.189 / 8.158 | 11.09 / 10.24 / 10.20 |

The caps B sum to 38.5 USD, more than the phase cap, so the 20 USD rule binds on actual spend; the expected spend is about 7.4 USD (the phase 5 measured costs of the same three arms, 0.05 to 0.10 USD per Haiku cell, 0.55 to 0.77 per Sonnet cell, 1.3 to 2.2 per Opus cell). A cell that ends early by a cap is reported as incomplete, never filled up or dropped silently.

## 5. Order and hosts

Smoke (Haiku only, tasks R1 and K1, one run each per arm) before the full run, in its own file `runs6-smoke.jsonl`; smoke runs do not count in the table, their cost counts in the ledger. Then the full run Haiku, Sonnet, Opus, each model the three arms one after the other. Everything on cores 0-3 at nice 10, one job at a time, 3 workers. No run on cores 4-11.

## 6. Amendments (before the full run)

(none yet)

## 7. Amendments during the run (2026-12-09, before any Sonnet or Opus call)

7.1 Opus is dropped (owner: too expensive). The phase reports Haiku and Sonnet only, six cells; driver `phase6_cells_hs.sh`. No Opus call was made.

7.2 The Haiku `pg` cell is void and rerun from scratch. The first driver kept running after its launcher exited, and a second driver started on the same cell, so 24 keys ran twice, partly at the same time. Its 93 rows are kept in `runs6-void-haiku-pg-duplicate-driver.jsonl` (copy of the whole file before: `runs6.before-void.jsonl`), and its spend (0.0887 USD) stays in the phase total under the ledger cell `claude-haiku-5-5|pg|void-duplicate-driver`. None of its rows is scored. Nothing else changes.

7.3 Extra arm `sql_doc`: ArcadeDB native SQL with a short cheat sheet (2026-12-09, written and frozen before any `sql_doc` result existed; the only model calls so far are the two smoke runs below). It answers the upstream question "what if the agent gets ArcadeDB SQL documentation?".

- Arm: `sql_doc` = the `sql_script` arm unchanged (same tool, same engine path, a call with several statements runs as one script, 12 calls, same 28 tasks, 3 runs, same scoring) with one change to the system prompt: after the catalog, the block `ArcadeDB SQL quick reference (from the ArcadeDB documentation):` and the text of `prompts/p6_arcadedb_sql_cheatsheet.md` (33 lines, 2,417 characters), sha256 `4a078abf1c9b96fc11d413f1b1b3ef6f4163c18ffd5823b5c8a87fede9e12225` (the code refuses to run if the file differs). The cheat sheet was written from the ArcadeDB documentation (https://docs.arcadedb.com/arcadedb/reference/sql/..., fetched 2026-12-09) before reading any `sql_doc` result and without reading any phase 5 or phase 6 transcript. It uses the documentation's own example types (Account, Profile, Person, City, Employee, Lives, Friend) and none of the task types or words.
- Pages followed: `sql-select` (WHERE with LIKE, ORDER BY, `@rid`, GROUP BY, projections), `sql-where` (IS NULL, IS NOT NULL, LIKE), `sql-pagination` (SKIP and LIMIT), `sql-functions` (`out()`, `in()`, `both()`, `expand()`, `count`, `max`, `format`, `ifnull`, `date`, `sysdate`, `duration`), `sql-methods` (`toLowerCase`, `substring`, `left`), `sql-traverse` (`expand(out('follow').out('follow')) FROM #10:1234`), `sql-match` (MATCH with `.out('Friend')`), `sql-create-vertex` (SET, CONTENT), `sql-create-edge` (`FROM (SELECT ...) TO (SELECT ...)`, `FROM #10:3 TO #11:4 SET`), `sql-update` (`SET ... WHERE nick IS NULL`, `stats.clicks += 1`), `sql-delete` (`DELETE FROM`, `DELETE [VERTEX] FROM`; a vertex goes with its edges), `sql-script` (BEGIN, LET, `$var`, `$x.size()`, COMMIT; the `Lives` script follows its `COMMIT RETRY` example). Examples are the documentation's or one-word variants of them (type names, literals); the lines on `DELETE FROM` on an edge type and on the `@rid` addressing are statements of the same pages put into one line each.
- Models: Haiku 5.5 and Sonnet 5.5 only (7.1). Two cells, `claude-haiku-5-5|sql_doc` and `claude-sonnet-5-5|sql_doc`, run AFTER the six main cells and never beside them (one driver at a time): driver `phase6doc_cells.sh`, which refuses to start while a phase 6 driver or cell is alive. Files of the arm: `phase6doc.py`, `phase6doc.sh`, `phase6doc_cells.sh`, rows in `runs6-doc.jsonl`, smoke in `runs6-doc-smoke.jsonl`, dry in `dry-sql-doc.jsonl`, estimate `estimate6-doc.json`, own ledger `ledger6-doc.json`. Nothing the main driver reads was changed.
- Spend: cap 3 USD for the whole arm, in `ledger6-doc.json` (the smoke counts). Per cell the estimate is scenario B of the registered estimate from this arm's dry run (Haiku 0.223 USD, Sonnet 4.174 USD; scenario A 0.069 and 1.231); a cell stops when its measured cost would pass 1.25 times its estimate, as in section 4, and a run does not start if the arm spend plus one pessimistic run would pass 3 USD. Sonnet's estimate B is above the arm cap, so for Sonnet the 3 USD cap is the binding limit on actual spend (expected spend is near scenario A, about 1.3 USD); the up-front "cell remainder" refusal of section 4 is therefore replaced by the per-run check against the arm cap. A cell that ends early by a cap is reported as incomplete.
- Dry run (no API): 27 of 28 scripted runs reach the gold state and answers; K3 fails by design, the same as the other arms. System prompt of the arm: 2,738 tokens (stub count) against 1,497 for `sql_script`.
- Smoke (Haiku, R1 and K1, one run each, 0.0034 USD, own file): both succeeded (R1: 4 calls, 0 errors; K1: 4 calls, 1 error call). Smoke rows do not count in the table.
- Reading: `sql_doc` against `sql_script` by the registered rule (disjoint Wilson intervals mean distinguishable, overlap not distinguishable), per model, with the per-family table and error classes; reported as a post hoc sensitivity arm next to the three registered arms, never replacing any of them.
