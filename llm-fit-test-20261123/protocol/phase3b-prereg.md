# Pre-registration, phase 3b of the PostgreSQL LLM arm: the same write tasks, with the identity catalog

Status of this text: FINAL, written after the gold check on the named head and before any model call of phase 3b. Phase 3 (`PREREG-phase3.md`, `RESULT-phase3.md`) is the baseline.

## Why a phase 3b

In phase 3, 67 of the 240 pg generations ended on SQLSTATE 428C9 (a supplied `rid` or edge `id`: the catalog showed them as plain `NOT NULL` columns without a default, the engine refuses a supplied value) and 8 more called `gen_random_uuid()` (42883). Of the 240: 23 correct, 3 wrong_state, 46 refused (0A000), 79 runtime_error, 6 syntax_error, 83 not_a_query. Behind that wall the upserts, insert-selects, edge inserts and most window tasks could not run, so the phase says little about ON CONFLICT and window functions in writes. Fork PR #71 makes those columns `GENERATED ALWAYS AS IDENTITY` in the catalog (`is_identity` YES, `identity_generation` ALWAYS, `column_default` NULL); `DEFAULT` is accepted, a supplied value is still 428C9, and `gen_random_uuid()` exists. Fork PRs #74 (subqueries in writes, UPDATE ... FROM, non-equality correlated EXISTS) and #75 (IS DISTINCT FROM, ROWS UNBOUNDED PRECEDING) were to merge before the run; the named head decides which of them are in.

## Question

With the catalog stating which columns are generated, and the head named below, how many of the generations that agents write for the 40 write tasks run on the prototype, give the reference state, and which constructs are still refused?

## What stays as in phase 3

The 40 tasks and their gold statements and read-backs (`p3_questions.yaml`), the memory store and graph seed (`seed3.py`), the prompt text of the pg arm (`prompts/pg3.txt`, unchanged: the fact is in the schema text, not in the prompt), the models `claude-sonnet-5-5` and `claude-haiku-5-5`, 3 samples, the request parameters, the extraction rule, the script screen, the job rules (a fresh copy per job, autocommit outside BEGIN, the first failing statement ends the script, an open transaction rolled back, fixed read-backs), the 60 s timeout, the comparison rule, the classes and their definitions, the Wilson intervals and the disjoint-interval reading rule. The reference is PostgreSQL 18 on the same rows. Each pg generation also runs on PostgreSQL 18 as a diagnostic that never changes a class. Phase 3 counts: upsert 5, update_delete 6, edge 5, insert_select 3, window_latest 4, window_running 4, dedup 4, transaction 5, join_aggregate 4 tasks per construct.

## What changes

1. **Engine head.** Engine `26.12.1-SNAPSHOT (build 7e390b463049/1795534184520/UNKNOWN_BRANCH)`, built by `build_engine_sha.sh` from commit `7e390b463049fe793d96f2657c7b3fc499e21add` of `humemai/feat/postgresql-prototype`; engine jar sha256 `8666a040024ee6f2bc94129b212b6ae8c83f25cf8693d78f6a0462d3419de62e` (build file `8666a040024ee6f2bc94129b212b6ae8c83f25cf8693d78f6a0462d3419de62e`); dependencies unchanged since the phase 2 commit (`engine pom and root pom: identical to phase 2 commit`). First-parent log lines of that head that name the identity flags, subqueries in writes, UPDATE FROM, IS DISTINCT FROM, frames, the memory cap or the join forms: 7e390b4630 2026-11-25 00:28:19 +0900 Subqueries in writes, UPDATE ... FROM, and EXISTS with a correlation that is not an equality (#74); d57874c330 2026-11-25 00:10:43 +0900 The record id and the id of an edge are generated columns in the catalog, gen_random_uuid() (#71); a3c1ed62de 2026-11-24 23:38:56 +0900 RIGHT JOIN and FULL JOIN, with ON and USING (#69); cc8179ab49 2026-11-24 23:17:18 +0900 CROSS JOIN, as a nested loop under the join memory cap (#63); e9636558ea 2026-11-24 22:51:38 +0900 The default memory cap is a sixteenth of the heap, at least 64 MiB, at most 1 GiB (#62); 8bb9057b4c 2026-11-24 02:13:54 +0900 Merge pull request #46 from humemai/feat/pg-c3-scalar-subquery; 8dc6d2bf76 2026-11-24 01:58:28 +0900 Merge pull request #47 from humemai/feat/pg-c2-in-subquery; cffbec94b7 2026-11-23 23:40:10 +0900 Merge pull request #37 from humemai/feat/pg-capability-matrix; d6b48767cb 2026-11-22 08:48:09 -0800 fix(#13087): a group resultSetLimit caps the rows Gremlin and the MongoDB wire protocol answer (#13101); 68b7147468 2026-11-22 08:20:38 -0800 fix(#12828): a full vector rebuild keeps the location of a record whose commit was between its index replay and its page flush (#1284. The schema text of the pg arm carries 14 `GENERATED ALWAYS AS IDENTITY` columns; with that clause removed it is byte-identical to the phase 3 text: yes. Schema text sha256 `15d809ee2889621ebca9c80356039b3d79d288451f1341c946545dd2bfe40c81`.
2. **The schema text of the pg arm** is written by the same script from `information_schema` and now prints the identity flag of a column the way PostgreSQL's own DDL names it: `rid text GENERATED ALWAYS AS IDENTITY NOT NULL` for the record id (`id` in a type with no `id` of its own, the edge types) and nothing else changes. If a column were `BY DEFAULT` the text would say `GENERATED BY DEFAULT AS IDENTITY`. With no identity column in the catalog the writer gives the phase 3 text byte for byte (a gate: checked on the phase 3 jar).
3. **What each arm's text is.** pg arm: the text above. Reference PostgreSQL 18: PostgreSQL allows an identity only on integer types and these columns are text, so its tables carry the same column and type without the clause and a `BEFORE INSERT` trigger that raises 428C9 (with PostgreSQL's detail and hint) for a supplied value and generates a uuid text otherwise; in phase 3 the reference carried a default, so it accepted a supplied value. Control arm (ANSI SQL on DuckDB): its schema has no record id column (`Person.id`, `Memory.id` and the other ids are the user's own), so there is no fact to add; its prompt and schema are byte-identical to phase 3 and the control arm is not rerun: phase 3's control results stand (claude-haiku-5-5 116/120, claude-sonnet-5-5 76/120).
4. **Only the pg arm runs**, 240 requests (2 models x 40 tasks x 3 samples). A rerun of the control would change nothing but its sampling noise, and the pessimistic estimate of both arms in phase 3 was above the cap of this phase.
5. **Cap.** Phase 3b cap 3 USD, enforced in the ledger before each submission (the guard of `pgarm3.py` with `PGARM3_PHASE=3b`: phase spend plus the pessimistic estimate of the batch, 4000 output tokens per request, must stay at or below 3 USD, and the study total at or below the working cap of the arm, 175 USD; the Sonnet batch is guarded with the larger of that figure and the largest Haiku answer). Haiku first. The ledger shows 1.8146 USD spent before this phase.

## Gold check on the named head (before any model call)

- PostgreSQL 18 (PostgreSQL 18.6 (Debian 18.6-1.pgdg13+2)) runs every gold and changes the read-back state (except the `unchanged` tasks), and DuckDB equals it: the script stops otherwise. The reference rows equal those of phase 3 for all 40 tasks: yes.
- Identity probes, prototype and PostgreSQL 18: a supplied `rid` gives ['runtime', '428C9'] and ['runtime', '428C9']; `DEFAULT` gives ['ok', None] and ['ok', None]; a supplied edge `id` gives ['runtime', '428C9'] and ['runtime', '428C9'] (status, SQLSTATE).
- The prototype runs 40 of the 40 golds and gets the reference state with each; it refuses or fails 0: none. Phase 3 on the earlier head: 29 ran, 11 refused.


## Cost

| model | requests | input tokens (estimate) | USD at the mean output of the original run | USD at the pessimistic output |
|---|---|---|---|---|
| claude-haiku-5-5 | 120 | 316,140 | 0.030 | 0.136 |
| claude-sonnet-5-5 | 120 | 316,140 | 0.418 | 2.716 |

Whole phase: 0.448 USD at the observed mean, 2.852 USD pessimistic.

Frozen files of the run manifest (sha256; a change is a new run):

- `p3_questions.yaml`: `b2a28aa1ec9aaddac6c08bb5296857768f4dc2f1fb567140151264e99ea707c2`
- `prompts/pg3.txt`: `687b4911724c87b3ce9b660f58b46d925763e0110bad27e37d745fcae0323815`
- `prompts/sql3.txt`: `5a34c0ae0511af01ddb945a909c8375f11fe9b771126ff9c1d59ad55b5ff1b21`
- `seed3.py`: `6747c164f252cfac01b5797bcfe88d884930d5df30407dc6fcbfe4d007576444`
- `goldcheck/ref.json`: `d7a95b5b86d32dd4f947faec5c981de36fefd9745d3d336525580f69f0502577`
- schema text: `15d809ee2889621ebca9c80356039b3d79d288451f1341c946545dd2bfe40c81`; 240 requests.

## Readings fixed in advance

1. The same counts per construct as in phase 3: per model and construct, n, ran (correct plus wrong_state), correct, wrong_state, refused (0A000), syntax_error, runtime_error with SQLSTATE counts, other; the SQLSTATE counts of the failures; the refused generations grouped by the engine's own message with how many of them are correct on PostgreSQL 18; the lexical feature table (`ON CONFLICT`, `OVER (`, `MERGE`, `DISTINCT ON`, `RETURNING`, `UPDATE ... FROM`, subqueries and so on) with the outcomes of the generations that contain each feature; wrong states with the PostgreSQL 18 attribution (engine difference or model error); pass@3 per task; the sensitivity row for the tasks whose gold runs.
2. A comparison table, phase 3 against phase 3b, pg arm only, per model and per construct and overall: correct generations with a 95 percent Wilson interval, and whether the two intervals are disjoint (the reading rule of phases 1 to 3); and the class counts of both phases side by side. The phase 3 numbers are read from `scored.jsonl` of phase 3 (sha256 in the notes).
3. 428C9 is reported as a count, not tested: zero would show the catalog text works for agents, any other number says what remains.
4. Generations that contain ON CONFLICT or a window function are reported separately, since phase 3 could not read them.

## Not claimed

- That a change between phase 3 and 3b is the effect of the identity flag alone: the head also changes (everything merged since `cc8179ab49`), so the comparison measures the new head and the new schema text together. The count of 428C9 and the gold check are the only direct reading of the catalog change.
- Anything about the control arm beyond phase 3 (it is not rerun), about speed, or about heads other than the one named. The shares are shares of these 40 tasks, 3 samples each, written by me, not of all agent SQL.
- That Sonnet's prose answers are errors of the engine: they are lost to the frozen extraction rule, as in phase 3 (a lower bound for Sonnet).
