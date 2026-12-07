# Result, phase 3 of the PostgreSQL LLM arm: write tasks and advanced constructs

Rules: `PREREG-phase3.md` (committed before any model call; a first version for the older head fd839472d5 was superseded by the version for the fetched head, no model call between them). Run directory `~/build-scratch/pg-llm-arm/runs/phase3-cc8179ab49`; scored generations, table and gold check are copied to `results-phase3/`.

## What ran

- Engine: head `cc8179ab49a9fc31855cdfabf9a8cf124c0965ee` of `humemai/feat/postgresql-prototype` after a fresh fetch; it contains the default memory cap fix (#62) and CROSS JOIN (#63), not FULL or RIGHT JOIN. Jar sha256 `6402d97f625b45e3b6ad1a45dbdd411b7bf2e7406f15975cfa2796f6bcec19c7`, built on the laptop at nice 19 on cores 8-11 (the first jar, of the older head, was built on 12-15 before the coordinator's message that moved agents off those cores; the scoring JVM ran on cores 4-5 and the PostgreSQL 18 container on cores 6-7), schema text sha256 `de9ed50841b6c6fc81024c9d6963e05fb4468038e27eb6f98cc0714c3d374a84` (graph tables byte-identical to phase 2).
- Reference: PostgreSQL 18.6 (Debian 18.6-1.pgdg13+2); control: duckdb 1.5.6. 40 tasks, 9 constructs, 3 samples, 2 models, 2 arms = 480 generations. Gold check: all 40 golds run on PostgreSQL 18 and DuckDB with equal states; the prototype runs 29 of 40 and refuses 11 (9 subquery in a write, 2 UPDATE ... FROM).
- Spend: 0.7388 USD for phase 3 of the 6 USD cap (haiku 0.0548, sonnet 0.6840); study total 1.8146 of 25.

## Headline

| arm | haiku | sonnet |
|---|---|---|
| pg (prototype, state equals PostgreSQL 18) | 12/120 (10.0%) | 11/120 (9.2%) |
| sql_control (DuckDB) | 116/120 (96.7%) | 76/120 (63.3%) |

Intervals are in the table below; pg and control are disjoint for both models, the two models are not distinguishable on pg. Wrong states: 3 in the pg arm (all three are Haiku on W04, which also deleted from MemoryArchive; wrong on PostgreSQL 18 too, so a model error, none is an engine difference), 4 in the control arm. Not one generation of 240 was wrong because the prototype computed a different state than PostgreSQL 18 for the same statement.

## What decides the pg arm

1. **The catalog tells agents to supply the record id, and the engine refuses it.** `information_schema.columns` reports `rid` of every vertex table and `id` of every edge table as `NOT NULL`, `column_default` null, `is_identity` NO, `is_generated` NEVER (probe of the head). A client therefore writes `INSERT INTO ... (rid, ...)` or invents an edge id; the engine answers SQLSTATE 428C9 ("cannot insert a non-DEFAULT value into column rid: the record id is generated"). 67 of 240 pg generations (28%) died on this, and 8 more called `gen_random_uuid()` to make an id (42883, not available). On PostgreSQL 18 (where my reference tables carry a default for those columns) 74 of those 75 generations give the reference state. Every insert, upsert, insert-select, archive copy and edge insert is behind this wall, so the evidence for window functions in INSERT ... SELECT and for ON CONFLICT is mostly not readable in this run: of 0 generations with ON CONFLICT DO UPDATE none ran. The fix is in the catalog (report them as generated, or accept a supplied value) and a rerun of phase 3 costs about the same 0.74 USD.
2. **A subquery in a write is refused.** "A subquery is not supported in this clause": 36 generations, 34 correct on PostgreSQL 18, tasks E03 E04 J03 L03 L04 R04 W05 W06 X01 X02 X04 (delete by subquery, update by subquery, de-duplication). With the correlated-subquery rule ("supported in EXISTS and NOT EXISTS when each term ... is an equality", 5), `IS DISTINCT FROM` (2), `OVER` in one position (2) and `VALUES` in one position (1) these are all the 0A000 refusals: 46 generations.
3. **What ran:** only plain update and delete by key or predicate (W01, W02, W03) and the two-update transaction T02, 23 generations, all correct. Alias on a write target (`DELETE FROM "Memory" m`) gave 42P01 in 4 Haiku generations that PostgreSQL 18 runs.
4. **Sonnet lost 83 of 120 pg and 44 of 120 control generations to the frozen extraction rule** (prose plus a code fence; 114 of the 127 contain a fence and every one contains an SQL verb line). As in phase 2 this is the rule, not the engine; Sonnet's shares are lower bounds. Haiku answered with the SQL only.

## Counts per construct, pg arm (both models together)

| construct | n (2 models x 3 samples x tasks) | ran | correct | wrong_state | refused 0A000 | 428C9 (rid or id supplied) | other runtime | syntax 42601 | prose or failed |
|---|---|---|---|---|---|---|---|---|---|
| upsert | 30 | 0 | 0 | 0 | 1 | 14 | 0 | 2 | 13 |
| update_delete | 36 | 20 | 17 | 3 | 10 | 0 | 0 | 0 | 6 |
| edge | 30 | 0 | 0 | 0 | 6 | 1 | 8 | 0 | 15 |
| insert_select | 18 | 0 | 0 | 0 | 0 | 15 | 0 | 0 | 3 |
| window_latest | 24 | 0 | 0 | 0 | 9 | 5 | 1 | 3 | 6 |
| window_running | 24 | 0 | 0 | 0 | 5 | 5 | 3 | 1 | 10 |
| dedup | 24 | 0 | 0 | 0 | 12 | 0 | 0 | 0 | 12 |
| transaction | 30 | 6 | 6 | 0 | 0 | 18 | 0 | 0 | 6 |
| join_aggregate | 24 | 0 | 0 | 0 | 3 | 9 | 0 | 0 | 12 |

## Constructs agents wrote that the language does not support, ranked by count (generations; the engine's own message)

1. Supplying the record id (`rid`, or the edge `id`) in an INSERT: 428C9, 67 (not a 0A000; a catalog and engine mismatch).
2. Subquery in a write's WHERE, SET or VALUES: 0A000, 36.
3. `gen_random_uuid()`: 42883, 8.
4. Correlated subquery that is not an equality EXISTS: 0A000, 5.
5. Alias on a write target: 42P01, 4.
6. `IS DISTINCT FROM`: 0A000, 2; `OVER` in one position: 0A000, 2; `VALUES` in one position: 0A000, 1.
Not measured because of item 1: ON CONFLICT, window functions in INSERT ... SELECT, MERGE (written by nobody), DISTINCT ON (6 generations, none reached it).

## Full table of the run

## Correct final state (95% Wilson interval, generations)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 12/120 = 10.0% [5.8, 16.7] | 11/120 = 9.2% [5.2, 15.7] |
| sql_control | 116/120 = 96.7% [91.7, 98.7] | 76/120 = 63.3% [54.4, 71.4] |

## pass@3 (a task counts when any of its 3 samples is correct)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 4/40 | 4/40 |
| sql_control | 39/40 | 29/40 |

## Per construct, pg arm: what the prototype did with the generations (counts)

| model | construct | n | ran (correct + wrong_state) | correct | wrong_state | refused | syntax_error | runtime_error | other |
|---|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | upsert | 15 | 0 | 0 | 0 | 1 | 0 | 14 | 0 |
| claude-haiku-5-5 | update_delete | 18 | 12 | 9 | 3 | 6 | 0 | 0 | 0 |
| claude-haiku-5-5 | edge | 15 | 0 | 0 | 0 | 6 | 0 | 9 | 0 |
| claude-haiku-5-5 | insert_select | 9 | 0 | 0 | 0 | 0 | 0 | 9 | 0 |
| claude-haiku-5-5 | window_latest | 12 | 0 | 0 | 0 | 9 | 0 | 3 | 0 |
| claude-haiku-5-5 | window_running | 12 | 0 | 0 | 0 | 5 | 0 | 7 | 0 |
| claude-haiku-5-5 | dedup | 12 | 0 | 0 | 0 | 12 | 0 | 0 | 0 |
| claude-haiku-5-5 | transaction | 15 | 3 | 3 | 0 | 0 | 0 | 12 | 0 |
| claude-haiku-5-5 | join_aggregate | 12 | 0 | 0 | 0 | 3 | 0 | 9 | 0 |
| claude-haiku-5-5 | ALL | 120 | 15 | 12 | 3 | 42 | 0 | 63 | 0 |
| claude-sonnet-5-5 | upsert | 15 | 0 | 0 | 0 | 0 | 2 | 0 | 13 |
| claude-sonnet-5-5 | update_delete | 18 | 8 | 8 | 0 | 4 | 0 | 0 | 6 |
| claude-sonnet-5-5 | edge | 15 | 0 | 0 | 0 | 0 | 0 | 0 | 15 |
| claude-sonnet-5-5 | insert_select | 9 | 0 | 0 | 0 | 0 | 0 | 6 | 3 |
| claude-sonnet-5-5 | window_latest | 12 | 0 | 0 | 0 | 0 | 3 | 3 | 6 |
| claude-sonnet-5-5 | window_running | 12 | 0 | 0 | 0 | 0 | 1 | 1 | 10 |
| claude-sonnet-5-5 | dedup | 12 | 0 | 0 | 0 | 0 | 0 | 0 | 12 |
| claude-sonnet-5-5 | transaction | 15 | 3 | 3 | 0 | 0 | 0 | 6 | 6 |
| claude-sonnet-5-5 | join_aggregate | 12 | 0 | 0 | 0 | 0 | 0 | 0 | 12 |
| claude-sonnet-5-5 | ALL | 120 | 11 | 11 | 0 | 4 | 6 | 16 | 83 |

## Per construct, control arm (ANSI SQL on DuckDB)

| model | construct | n | correct | wrong_state | syntax_error | runtime_error | other |
|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | upsert | 15 | 15 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | update_delete | 18 | 14 | 4 | 0 | 0 | 0 |
| claude-haiku-5-5 | edge | 15 | 15 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | insert_select | 9 | 9 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | window_latest | 12 | 12 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | window_running | 12 | 12 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | dedup | 12 | 12 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | transaction | 15 | 15 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | join_aggregate | 12 | 12 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | ALL | 120 | 116 | 4 | 0 | 0 | 0 |
| claude-sonnet-5-5 | upsert | 15 | 3 | 0 | 0 | 0 | 12 |
| claude-sonnet-5-5 | update_delete | 18 | 15 | 0 | 0 | 0 | 3 |
| claude-sonnet-5-5 | edge | 15 | 11 | 0 | 0 | 0 | 4 |
| claude-sonnet-5-5 | insert_select | 9 | 9 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | window_latest | 12 | 8 | 0 | 0 | 0 | 4 |
| claude-sonnet-5-5 | window_running | 12 | 11 | 0 | 0 | 0 | 1 |
| claude-sonnet-5-5 | dedup | 12 | 1 | 0 | 0 | 0 | 11 |
| claude-sonnet-5-5 | transaction | 15 | 12 | 0 | 0 | 0 | 3 |
| claude-sonnet-5-5 | join_aggregate | 12 | 6 | 0 | 0 | 0 | 6 |
| claude-sonnet-5-5 | ALL | 120 | 76 | 0 | 0 | 0 | 44 |

## SQLSTATE of the pg arm's failed generations (model, class, SQLSTATE: count)

{"claude-haiku-5-5|refused|0A000": 42, "claude-haiku-5-5|runtime_error|42883": 8, "claude-haiku-5-5|runtime_error|428C9": 51, "claude-haiku-5-5|runtime_error|42P01": 4, "claude-sonnet-5-5|refused|0A000": 4, "claude-sonnet-5-5|runtime_error|428C9": 16, "claude-sonnet-5-5|syntax_error|42601": 6}

## Refused by the prototype (0A000), ranked by count: the engine's own message

| message stem | generations | of them correct on PostgreSQL 18 | ran on PostgreSQL 18 | tasks |
|---|---|---|---|---|
| A subquery is not supported in this clause | 36 | 34 | 36 | E03, E04, J03, L03, L04, R04, W05, W06, X01, X02, X04 |
| A correlated subquery is supported in EXISTS and NOT EXISTS when each term of its WHERE clause that reads a column of th | 5 | 5 | 5 | L01, X03 |
| IS DISTINCT FROM is not supported by the postgresql language | 2 | 2 | 2 | L03, X03 |
| OVER is not supported by the postgresql language | 2 | 2 | 2 | R01 |
| VALUES is not supported by the postgresql language | 1 | 1 | 1 | U05 |

## What the pg-arm generations contain (a lexical read; outcome of the generations that contain it)

| feature | generations | correct | wrong_state | refused | syntax_error | runtime_error |
|---|---|---|---|---|---|---|
| on_conflict_do_update | 18 | 0 | 0 | 0 | 0 | 7 |
| on_conflict_do_nothing | 6 | 0 | 0 | 0 | 2 | 3 |
| insert_select | 116 | 0 | 0 | 9 | 1 | 66 |
| window_over | 24 | 0 | 0 | 2 | 3 | 10 |
| row_number | 9 | 0 | 0 | 0 | 2 | 5 |
| rank_dense_rank | 5 | 0 | 0 | 0 | 0 | 3 |
| lag_lead | 5 | 0 | 0 | 0 | 0 | 2 |
| sum_over | 5 | 0 | 0 | 2 | 1 | 0 |
| distinct_on | 6 | 0 | 0 | 0 | 1 | 0 |
| update_from | 30 | 0 | 0 | 16 | 1 | 0 |
| exists_subquery | 66 | 0 | 0 | 19 | 1 | 13 |
| in_subquery | 30 | 0 | 0 | 15 | 2 | 3 |
| scalar_subquery_in_set_or_values | 22 | 0 | 0 | 13 | 0 | 0 |
| begin_commit | 41 | 6 | 2 | 4 | 0 | 22 |
| rollback | 6 | 0 | 0 | 0 | 0 | 3 |
| cast_or_double_colon | 38 | 0 | 0 | 1 | 1 | 19 |
| least_greatest | 3 | 0 | 0 | 0 | 0 | 0 |
| coalesce | 7 | 0 | 0 | 1 | 0 | 3 |
| concat_bars | 25 | 0 | 0 | 1 | 0 | 9 |
| cross_join_or_comma_from | 7 | 0 | 0 | 0 | 0 | 5 |
| not_in_subquery | 5 | 0 | 0 | 3 | 0 | 0 |

## Wrong states of the pg arm: 3; of them the same statement gives the reference state on PostgreSQL 18 (an engine difference): 0

- claude-haiku-5-5::pg::W04::3: PostgreSQL 18 correct = False
- claude-haiku-5-5::pg::W04::2: PostgreSQL 18 correct = False
- claude-haiku-5-5::pg::W04::1: PostgreSQL 18 correct = False

## Sensitivity: only the 29 tasks whose gold runs on this prototype

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 12/87 = 13.8% [8.1, 22.6] | 11/87 = 12.6% [7.2, 21.2] |
| sql_control | 83/87 = 95.4% [88.8, 98.2] | 57/87 = 65.5% [55.1, 74.7] |

## Reading rule (pre-registered)

Two arms differ when their Wilson intervals are disjoint; overlapping intervals are reported as not distinguishable.


## Could not do

- The reference tables of PostgreSQL 18 carry a default on `rid` and the edge `id` (a store needs one to take inserts); that is why PostgreSQL 18 runs the generations that the prototype refuses with 428C9. Without it those generations would run too, since they supply a value.
- A post-hoc rescoring of Sonnet's prose answers (take the fenced block) was not done; the registered rule stands.
- FULL and RIGHT JOIN are not on the head, so nothing was measured for them.
