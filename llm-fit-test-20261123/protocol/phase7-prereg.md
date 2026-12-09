# Pre-registration, phase 7: one-shot hard questions, one query per question and language

Written 2026-12-09 before any model call of the full run. The only model calls so far are the 16 smoke calls of section 11 (Haiku, 4 questions per arm).

## 1. What this measures

Whether a model writes a correct query in ONE try, per language. The model gets the system prompt (language line, the catalog as the database reports it, the store description, the answer rules) and ONE question. It answers with exactly one query (one script for a write question) and no prose. There is no tool, no result shown, no second try. The reply is reduced to a query by the fixed extraction rule, the query runs once, and the result is compared with the gold answer.

- Arms: `pg` (postgresql language of the prototype), `sql` (ArcadeDB native SQL; several statements run as one `sqlscript`, as the phase 6 `sql_script` arm), `sql_doc` (`sql` plus the frozen cheat sheet `prompts/p6_arcadedb_sql_cheatsheet.md`, sha256 `4a078abf1c9b96fc11d413f1b1b3ef6f4163c18ffd5823b5c8a87fede9e12225`, the same file as amendment 7.3 of phase 6; the code refuses to run if it differs), `cypher` (openCypher). `pg` and `cypher` run their statements one after the other, each in its own transaction, as the phase 6 tool does.
- Models: `claude-haiku-5-5` and `claude-sonnet-5-5`. No Opus.
- Engine: the phase 6 jar, head `b16ee4ce0a51` of `humemai/arcadedb` branch `feat/postgresql-prototype`, engine jar sha256 `1c71ac17406e53a73ab163ff651afc9bd92e1e65a7071e58a7d8003fb455e4e9` (jar directory `~/build-scratch/pg-llm-arm/art-p6-b16ee4ce0a/jars`). Reused harness code, unchanged: `phase5_engine.py` (run class, catalog reader, state read-back), `phase5s.py` (the script path), `phase5_store.py`, `armlib.py` (`extract_B`, prices, Wilson), `vendor/resultcmp.py` (row comparison).

## 2. Data

The phase 6 memory schema unchanged (Person, Topic, Memory, Fact; edges MENTIONS, ABOUT, DESCRIBES, SUPERSEDES), with a richer deterministic seed (`phase7_store.py`, seed 20261209) because the phase 6 store (120 memories, 12 persons) is too small for hard questions: persons 30, topics 12, memories 308, facts 121, MENTIONS 356, ABOUT 344, DESCRIBES 121, SUPERSEDES 50. Built in on purpose, not tuned to a language: persons never mentioned, memories with no person or no topic, a topic with no memory, NULL importance (12 memories), NULL person role (3), supersession chains of 1 to 3 facts, several memories on one day. The catalogs shown to the model are what the engine reports for this store (`catalogs.json`, same reader as phase 6). Each question runs on its own fresh copy of the store.

## 3. Questions

108 questions in plain English, neutral, no syntax named, written before any model call and before any language was probed for support (`phase7_questions_src.py`, frozen to `questions7.json`, sha256 `a6e560496a935098de32c30aacceb4e7581626e22321f28fc16a96ef8f92f928`; the code refuses to run if it differs). Each question lists the columns to return (in order) or, for a write, the change; an order is asked for only where the question says so (`ordered` flag in the file).

| tier | questions | of which writes |
|---|---|---|
| easy | 24 | 0 |
| medium | 41 | 11 |
| hard | 43 | 3 |
| all | 108 | 14 |

Tiers: easy = one table filter or aggregate; medium = one join or one hop, GROUP BY with a filter on the groups, ORDER BY with LIMIT, NULL handling, date ranges, and the simpler writes; hard = three or more tables or two or more hops, correlated or nested subqueries, latest-per-group and top-N per group, running totals and rank, anti-joins ("never mentioned"), EXISTS, set operations, supersession chains, and writes that need links or several steps (W08, W10, W14). Hard is 40 percent of the questions.

Families (question counts): agg 25, anti 9, date 2, exists 3, group 10, join 14, latest 5, nested 4, null 5, order 3, rank 1, setop 3, temporal 7, window 3, write-delete 4, write-insert 4, write-update 6.

## 4. Gold and reference queries

Gold = the answer of PostgreSQL 18.7 (docker `postgres:18.7`, `--cpuset-cpus 0-3`, removed after) on the same data in the same table layout (`rid` text key, edge tables with `source_id` and `target_id` referencing `rid`), run from `phase7_refs_pg.py` inside a transaction that is rolled back. Reads: the rows; writes: the final state of all tables (vertex rows and edge pairs by declared id). `gold7.json` holds both.

Every question also has a reference query written by me in each language: pg (`phase7_refs_pg.py`), ArcadeDB SQL (`phase7_refs_sql.py`, also the reference of `sql_doc`, which runs on the same path), openCypher (`phase7_refs_cy.py`). Each was run on the engine and compared with the gold by the comparison rule of section 5 (`refcheck7.json`, and again through the full scoring path in the dry run, section 10). Result, questions whose reference matches the gold:

| tier | questions | pg | sql | sql_doc | cypher |
|---|---|---|---|---|---|
| easy | 24 | 24 | 24 | 24 | 24 |
| medium | 41 | 41 | 41 | 41 | 41 |
| hard | 43 | 43 | 43 | 43 | 43 |

PostgreSQL 18.7 answered all questions. **No question is dropped**: every question has a matching reference in all four arms. Per the owner's rule, a question is dropped only if no arm has a correct reference or PostgreSQL 18 itself cannot answer it; neither happened. Where a reference exists but is not the most direct form, it is recorded here, not hidden (informational, no effect on scoring):
- `sql` (and `sql_doc`): H06, H07, H08, H09, H14, H15, H19, H21, H22, H23, H24, H29, H30, H35, H39 need a per-row `LET` subquery with `$parent.$current` (no window functions, no HAVING); H25 needs `MATCH` inside a subquery; H37 needs `unionall` in a `LET`.
- `cypher`: H08, H09, H29, H30 need `collect`, list slicing, `reduce` or a list comprehension (no window functions); M05 needs `coalesce` to put missing importance last (a descending sort puts it first).
- `pg`: W14 needs delete-and-insert on the edge table: `UPDATE` of an edge column is refused by the engine (0A000, "delete the edge and insert it again"), PostgreSQL 18 allows it. This is a known gap of the language, recorded here; the reference uses the engine's own advice.

## 5. Sets, extraction, comparison

- COMMON set: questions with a verified reference in all four arms: 108 of 108 (easy 24, medium 41, hard 43). The primary comparison between arms is on this set.
- FULL set: all 108 questions, reported per arm as a secondary figure. A question not expressible in an arm would count as not answered for that arm, while the model still gets it and one try (if it finds a correct query anyway it counts as correct). Here both sets are equal because every question is expressible in every arm; both tables are still produced.
- Extraction (fixed): the first fenced code block of the reply (`armlib.extract_B`), its content trimmed; if the reply has no fence, the whole reply trimmed. A reply with no text or a refusal is recorded as `refused_model` and counts as wrong.
- Execution: the extracted text runs once on a fresh copy of the store; call timeout 30 s; several statements as described in section 1.
- Comparison, reads: rows by column position (names ignored), column count must match, row order counts only when the question sets `ordered`, integers and floats compare numerically with absolute tolerance 0.01 or relative 1e-6, strings exactly, NULL equals only NULL, no truncation (`vendor/resultcmp.rows_equal`). Writes: the final state of all tables, vertex rows compared after the phase 5 text normalisation (`norm_state`: trim, collapse blanks, strip trailing full stops and enclosing quotes) and edges as pairs of declared ids, against the gold state. A write whose script ends in an error counts as an error of that class, whatever state it left behind.

## 6. Metrics

Primary: correct in one shot, per arm, model and tier, with the Wilson 95 percent interval (`armlib.wilson`); arms are distinguishable when their intervals are disjoint, never "equal" when they overlap. Secondary: executes without error, wrong answer, syntax error (SQLSTATE 42601 or a parser error), runtime error, refused by the engine (SQLSTATE 0A000), timeout, no query. Tables: `phase7_run.py table` (`table7.md`).

## 7. pg arm capability table (run on PostgreSQL 18.7 as well)

Every query a model writes in the `pg` arm is also executed once on the same PostgreSQL 18.7 container, same data, same scoring (statement timeout 30 s). Both results are recorded per question (`status` and `pg18`). The table per model and tier has four outcomes: correct on both; correct on PG18 but wrong or refused on our engine (a gap of our language: each listed with the statement and our error); wrong on both (the model's mistake); correct on ours but wrong on PG18 (expected about 0: every case listed). PG18 gets the same text, so a model that uses a table or column of the catalog works on both.

## 8. Repeats: 3 samples per question

The API of these models no longer accepts a `temperature` parameter (the SDK call fails with an unexpected-argument error; checked before any call), so "1 at temperature 0" is not available. Choice (owner, 2026-12-09, before any main-cell call): 3 independent samples per question and cell at the default sampling, `effort` low, `max_tokens` 3000 (`prompts/p7_params.json`); each sample is one separate one-shot call, never shown another sample. Reported: the share correct over all samples, with a 95% interval from a bootstrap over questions (2000 resamples, seed 7), because the samples of one question are not independent; a Wilson interval over all calls would be too narrow. `runs7.jsonl` keeps every sample with its index, so run-to-run variation per question is measured.

## 9. Cost cap and stop rule

Hard cap for the phase 21.0 USD in its own ledger `ledger7.json` (smoke counted: 0.0118 USD so far). Standard (non-batch) prices from `armlib.PRICE`. The estimate per cell comes from the smoke's measured input tokens per arm (mean pg 2083, sql 888, sql_doc 2029, cypher 866) and 324 calls per cell: scenario A = 450 output tokens per call (the Haiku mean of the smoke), scenario B = 1200 (the cell estimate). A cell stops when its measured cost would pass 1.25 x its estimate B, and no call starts if the phase spend plus one call would pass 21.0 USD. A cell that stops early is reported as incomplete, never filled up. The system prompt (language, catalog, cheat sheet) is sent with prompt caching, as in phases 5 and 6; the model sees the same text, only the bill changes. The estimate ignores the cache and the scenario A output length is the Haiku smoke mean, so both scenarios are upper bounds. A two-call Sonnet check (ledger cell `cachecheck`, not in any table) confirmed the second call read the system prompt from the cache.

| cell | scenario A | estimate B | stop at 1.25 x B |
|---|---|---|---|
| claude-haiku-5-5|pg | 0.140 | 0.262 | 0.327 |
| claude-haiku-5-5|sql | 0.102 | 0.223 | 0.279 |
| claude-haiku-5-5|sql_doc | 0.139 | 0.260 | 0.325 |
| claude-haiku-5-5|cypher | 0.101 | 0.223 | 0.278 |
| claude-sonnet-5-5|pg | 2.808 | 5.238 | 6.547 |
| claude-sonnet-5-5|sql | 2.033 | 4.463 | 5.579 |
| claude-sonnet-5-5|sql_doc | 2.773 | 5.203 | 6.503 |
| claude-sonnet-5-5|cypher | 2.019 | 4.449 | 5.562 |

Sum A 10.12 USD (the likely case), sum B 20.32 USD. The cap covers sum B, so no cell is cut short by the phase cap alone (a cell cut short would leave the arms on different questions). The Sonnet cells carry nearly all of the spend.

## 10. Dry run and smoke

Dry run (no API): the reference queries stand in for the model, the reply is a fenced block, and every record goes through extraction, execution, scoring and (pg) the PG18 run: correct 432 of 432 (pg 108, sql 108, sql_doc 108, cypher 108); pg also correct on PG18 in every case (`dry7.jsonl`).
Smoke (Haiku, questions E01, M07, H07, W01, one call per arm each, own file `runs7-smoke.jsonl`, own ledger entries, not in any table): correct 16 of 16 (pg 4, sql 4, sql_doc 4, cypher 4); cost 0.0058 USD.

## 11. Files and hashes

- `questions7.json` sha256 `a6e560496a935098de32c30aacceb4e7581626e22321f28fc16a96ef8f92f928`
- `phase7_questions_src.py` sha256 `5831301b5f42bd5558cde9e42c17b94fbd005f9606488a48f7d7f8f90605822c`
- `phase7_refs_pg.py` sha256 `c00fcbb9da459ffe9b1e494755d9b1f966618f0aa7ffea99187300ecaa78ed0d`
- `phase7_refs_sql.py` sha256 `da4f80c74604ad27588bc1aed52224e2978389faaf5b8e456f32bd0164f77cd2`
- `phase7_refs_cy.py` sha256 `a7aa2328cb6f488f73711f71f190a4be2d782d5312e39af8225d31fb4cdebd7b`
- `prompts/p7_system.txt` sha256 `3926e60eac56ff180655d947f803ff4be64a9a89df8239e743ac006d232f926a`
- `prompts/p7_params.json` sha256 `cd8e4bf26e4e76c5badc1e2ab5d7498980e9d12e80a448cb0b88482ce284004d`
- `phase7_store.py` sha256 `6bf404510540200e0343517570637a96e6f63be7cb2115b618f481921aa0dd1f`
- `phase7_lib.py` sha256 `71aa085444bac30cc25a1066418509d0f0f48b6007c2d4188458063534d362f5`
- `phase7.py` sha256 `b2fdd25bf165d96fc2e8ac54d8ad9c3a9b044193a4525811a4c4c68d1b2a5362`
- `phase7_run.py` sha256 `c3e2c0d6d0730ab92c05e2c674ab172a34c661ea805e36f6d5fa25120a876796`
- `phase7.sh` sha256 `4daaf892a62d4d4666c541489113fb713df50eba899b4101f198cfaa5c41452a`
- `phase7_cells.sh` sha256 `d6d83127dfcf6c3d33ecb621337f8cdaefaa8dc03ea0fe8717b0c270a743c47b`
- Run directory `~/build-scratch/pg-llm-arm/runs/phase7/` (base store, catalogs, gold7.json, refcheck7.json, dry7.jsonl, runs7-smoke.jsonl, estimate7.json).

## 12. Driver

`taskset -c 0-3 nice -n 10 bash phase7_cells.sh` with the key in `ANTHROPIC_API_KEY` of that one command (never printed, logged, or written), in the notes directory. It refuses to start while any phase 6 or phase 7 driver or cell runs, runs Haiku then Sonnet, per model pg, sql, sql_doc, cypher, 3 workers, and ends with the table. Not started: the owner reviews the questions first.

## 13. Amendments

(none yet)

## 14. Rerun of the pg cells on f5717f83f3 (written as "12" in the order; section 12 is the Driver)

Why: all 12 pg refusals of the first run hit two gaps that humemai/arcadedb#579 fixed (UPDATE of an edge end, #576; min and max of record ids, #577; and #578, DROP TABLE in a block). #579 is merged into `feat/postgresql-prototype` as merge commit `f5717f83f3bbf76ee8a3dab255d9cce7f3373dce`. It touches only the postgresql language path, so the sql, sql_doc and cypher cells are not rerun.

What reruns: the two pg cells (`claude-haiku-5-5|pg`, `claude-sonnet-5-5|pg`), with the same questions (`questions7.json`, sha256 unchanged `a6e560496a935098de32c30aacceb4e7581626e22321f28fc16a96ef8f92f928`, not re-frozen), prompts, parameters and 3 samples per question.

What stays: the other six cells keep their results on engine `b16ee4ce0a` (jar sha256 `1c71ac17406e53a73ab163ff651afc9bd92e1e65a7071e58a7d8003fb455e4e9`). Every row of the combined table is labelled with its engine.

New engine: built by `phase7b_build_engine.sh` (a copy of `phase6_build_engine.sh` with only the output directory changed, same docker recipe and lz4-java 1.15.0 swap), through `build-slot.sh`. Jar directory `~/build-scratch/pg-llm-arm/art-p7b-f5717f83f3/jars` (selected with `PHASE7_JARS`). sha256 of `arcadedb-engine-26.12.1-SNAPSHOT.jar`: `b5c00953bbc6cf63404348738c6b5619471da86a0734a37e3e7093cf5c63978a`; of `lz4-java-1.15.0.jar`: `4f0a8d784f069573b983cb96309d1edf1ecb23e48ff2b39a684c37621407ab19` (identical to the first run).

Run directory: `~/build-scratch/pg-llm-arm/runs/phase7b/` (`PHASE7_RUN`). `build`, `gold` and `refcheck` were rerun there (PostgreSQL 18.7 as before); `freeze` was not run.

Dry run on the new jar (no API): correct 432 of 432 (pg 108, sql 108, sql_doc 108, cypher 108); pg also correct on PostgreSQL 18.7 in all 108 (`dry7.jsonl` in the run directory).

Cost: its own ledger `ledger7b.json` (`PHASE7_LEDGER`), phase cap 3.0 USD (`PHASE7_CAP=3.0`), cell caps for the two pg cells copied from the estimate of the first run (same method, same prompts). The first run spent 2.53 USD in total for all eight cells.

Code change (no effect on the first run): the jar folder, ledger file and phase cap are read from `PHASE7_JARS`, `PHASE7_LEDGER` and `PHASE7_CAP`, each defaulting to the old value.
