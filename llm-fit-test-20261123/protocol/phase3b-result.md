# Result, phase 3b of the PostgreSQL LLM arm: the same 40 write tasks, with the identity catalog

Rules: `PREREG-phase3b.md` (final version committed before any model call, `d969ea89f`). Baseline: `RESULT-phase3.md`. Run `~/build-scratch/pg-llm-arm/runs/phase3b`, copied to `results-phase3b/`.

## What ran

- Engine head `7e390b463049fe793d96f2657c7b3fc499e21add` of `humemai/feat/postgresql-prototype` (fork PRs #71 generated columns and #74 subqueries in writes are in, #75 is not), jar sha256 `8666a040024ee6f2bc94129b212b6ae8c83f25cf8693d78f6a0462d3419de62e` (recorded in `engine-builds.tsv`), schema text sha256 `15d809ee2889621ebca9c80356039b3d79d288451f1341c946545dd2bfe40c81` (the phase 3 text with `GENERATED ALWAYS AS IDENTITY` on the record id and the edge id, nothing else changed).
- Gold check before any call: the prototype runs 40 of 40 golds with the reference state (phase 3: 29); DuckDB equals PostgreSQL 18.6 for all 40; the reference rows equal phase 3's; a supplied `rid` or edge `id` is 428C9 and `DEFAULT` is accepted on the prototype and on PostgreSQL 18.
- pg arm only, 2 models x 40 tasks x 3 samples = 240 generations. The control arm was not rerun (its prompt and schema are byte-identical to phase 3): phase 3's control stands, Haiku 116/120 = 96.7% [91.7, 98.7], Sonnet 76/120 = 63.3% [54.4, 71.4].
- Spend: phase 3b 0.5122 USD of the 3 USD cap (haiku 0.0354, sonnet 0.4768); study total 2.3268 of the 175 USD working cap.

## Headline (pg arm, correct final state, 95% Wilson interval over generations)

| model | phase 3 | phase 3b | intervals disjoint |
|---|---|---|---|
| Haiku | 12/120 (10.0%) [5.8, 16.7] | 100/120 (83.3%) [75.7, 88.9] | yes |
| Sonnet | 11/120 (9.2%) [5.2, 15.7] | 44/120 (36.7%) [28.6, 45.6] | yes |

pass@3 per task: Haiku 37/40, Sonnet 15/40 (phase 3: 4/40 each). Haiku's pg arm is still below its phase 3 control (disjoint intervals). Sonnet lost 68 of 120 generations to the frozen extraction rule (prose before or around the statements, `not_a_query`), as in phases 2 and 3; 44 of the 52 Sonnet generations that were SQL are correct (post-hoc, not the registered reading, shown so the rule's weight is visible). Tasks with no correct generation from either model: R01, R04, W05. Wrong states: 2 (both Haiku on W04, as in phase 3: an extra DELETE from MemoryArchive, wrong on PostgreSQL 18 too, so a model error), engine differences 0.

## What the identity flag and the head changed together

The head changed with the schema text, so the comparison measures both. The direct readings:

| count of pg generations | phase 3 | phase 3b |
|---|---|---|
| SQLSTATE 428C9 (a supplied `rid` or edge `id`) | 67 | 0 |
| 42883 (`gen_random_uuid()` missing) | 8 | 0 |
| refused 0A000 | 46 | 7 |
| of them "A subquery is not supported in this clause" | 36 | 0 |
| gold statements the prototype runs | 29 of 40 | 40 of 40 |

The 428C9 wall is gone and no agent supplied an id once the text said the column is generated; the subquery refusals went with #74. Which share of the gain is the catalog text and which is the new head cannot be separated by this run (the 428C9 and 42883 failures are the catalog text, the subquery refusals are #74; both were in the way of the same tasks).

## Counts per construct, phase 3 against 3b (pg arm, 95% Wilson interval, both tables in the full output below)

Haiku, correct of 12 to 18 generations per construct: upsert 0/15 to 14/15, edge 0/15 to 15/15, insert_select 0/9 to 9/9, window_latest 0/12 to 9/12, dedup 0/12 to 11/12, transaction 3/15 to 15/15, join_aggregate 0/12 to 10/12 (all disjoint); update_delete 9/18 to 13/18 and window_running 0/12 to 4/12 (not distinguishable). Sonnet: insert_select 0/9 to 9/9 and transaction 3/15 to 12/15 (disjoint); update_delete 8/18 to 15/18, upsert 0/15 to 6/15, dedup 0/12 to 2/12 (not distinguishable); edge, window_latest, window_running and join_aggregate stay at 0 correct, where 68 prose answers sit (14, 10, 11 and 10 of 15, 12, 12 and 12).

## ON CONFLICT and window functions, read separately (they could not run in phase 3)

- ON CONFLICT: 25 generations contain it; 16 correct (10 Haiku, 6 Sonnet), the rest 9 Sonnet prose; none was refused or failed on the engine. DO UPDATE and DO NOTHING both run (the lexical table lists 19 and 6 generations, 10 and 6 correct, the others prose).
- Window functions: 26 generations contain `OVER (`; 8 correct (all Haiku), 3 refused (0A000: 2 Haiku in R01, 1 Sonnet), 2 syntax errors (Sonnet, prose inside the statement text), 13 prose. row_number, rank and lag/lead run; the running total of R01 is refused (2 generations, 2 with an explicit ROWS or RANGE frame; #75 is not on this head).
- In several of the window tasks Haiku wrote a correlated count or sum subquery instead of a window function (item 1 below); that form is refused or fails on this head, and window_running stays low for Haiku.

## Constructs agents wrote that the language still does not support, ranked by generations

1. A correlated scalar subquery (the subquery reads a column of the row of the statement: a count of newer rows in a WHERE, a SUM or MAX over earlier rows in a select list, or the written table's own name inside the subquery): SQLSTATE 42P01 "missing FROM-clause entry", 12 generations, all Haiku, 11 correct on PostgreSQL 18, tasks L02 L03 R01 R03 R04 W05. #74 covers EXISTS only.
2. A `NULL` literal in the select list of an INSERT ... SELECT is typed text: 42804 "column subject is of type bigint but expression is of type text", 4 generations (2 models), all correct on PostgreSQL 18, task J02.
3. `IS DISTINCT FROM`: 0A000, 3 generations (X03), correct on PostgreSQL 18; #75.
4. `OVER` in the form of R01 (the running total): 0A000, 2 generations, correct on PostgreSQL 18.
5. `VALUES` in one position (U05): 0A000, 1, correct on PostgreSQL 18. `COPY` (L02, Sonnet): 0A000, 1, not valid there either.

Syntax errors (3, all Sonnet) are prose that reached the engine inside a statement, not language gaps.

## Not claimed

- That the gain is the identity flag alone, or #74 alone (above). Nothing about heads other than `7e390b4630`, nothing about speed. The shares are shares of these 40 tasks with 3 samples each, written by me. Sonnet's shares are lower bounds under the frozen extraction rule. The control arm was not rerun.

## Full output of the run

## Correct final state (95% Wilson interval, generations)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 100/120 = 83.3% [75.7, 88.9] | 44/120 = 36.7% [28.6, 45.6] |

## pass@3 (a task counts when any of its 3 samples is correct)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 37/40 | 15/40 |

## Per construct, pg arm: what the prototype did with the generations (counts)

| model | construct | n | ran (correct + wrong_state) | correct | wrong_state | refused | syntax_error | runtime_error | other |
|---|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | upsert | 15 | 14 | 14 | 0 | 1 | 0 | 0 | 0 |
| claude-haiku-5-5 | update_delete | 18 | 15 | 13 | 2 | 0 | 0 | 3 | 0 |
| claude-haiku-5-5 | edge | 15 | 15 | 15 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | insert_select | 9 | 9 | 9 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | window_latest | 12 | 9 | 9 | 0 | 0 | 0 | 3 | 0 |
| claude-haiku-5-5 | window_running | 12 | 4 | 4 | 0 | 2 | 0 | 6 | 0 |
| claude-haiku-5-5 | dedup | 12 | 11 | 11 | 0 | 1 | 0 | 0 | 0 |
| claude-haiku-5-5 | transaction | 15 | 15 | 15 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | join_aggregate | 12 | 10 | 10 | 0 | 0 | 0 | 2 | 0 |
| claude-haiku-5-5 | ALL | 120 | 102 | 100 | 2 | 4 | 0 | 14 | 0 |
| claude-sonnet-5-5 | upsert | 15 | 6 | 6 | 0 | 0 | 0 | 0 | 9 |
| claude-sonnet-5-5 | update_delete | 18 | 15 | 15 | 0 | 0 | 0 | 0 | 3 |
| claude-sonnet-5-5 | edge | 15 | 0 | 0 | 0 | 0 | 1 | 0 | 14 |
| claude-sonnet-5-5 | insert_select | 9 | 9 | 9 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | window_latest | 12 | 0 | 0 | 0 | 1 | 1 | 0 | 10 |
| claude-sonnet-5-5 | window_running | 12 | 0 | 0 | 0 | 0 | 1 | 0 | 11 |
| claude-sonnet-5-5 | dedup | 12 | 2 | 2 | 0 | 2 | 0 | 0 | 8 |
| claude-sonnet-5-5 | transaction | 15 | 12 | 12 | 0 | 0 | 0 | 0 | 3 |
| claude-sonnet-5-5 | join_aggregate | 12 | 0 | 0 | 0 | 0 | 0 | 2 | 10 |
| claude-sonnet-5-5 | ALL | 120 | 44 | 44 | 0 | 3 | 3 | 2 | 68 |

## Phase 3 against phase 3b, pg arm (95% Wilson interval over generations; the control arm of phase 3 stands, it was not rerun)

| model | construct | phase 3 correct | phase 3b correct | intervals disjoint |
|---|---|---|---|---|
| claude-haiku-5-5 | upsert | 0/15 = 0.0% [0.0, 20.4] | 14/15 = 93.3% [70.2, 98.8] | yes |
| claude-haiku-5-5 | update_delete | 9/18 = 50.0% [29.0, 71.0] | 13/18 = 72.2% [49.1, 87.5] | no |
| claude-haiku-5-5 | edge | 0/15 = 0.0% [0.0, 20.4] | 15/15 = 100.0% [79.6, 100.0] | yes |
| claude-haiku-5-5 | insert_select | 0/9 = 0.0% [0.0, 29.9] | 9/9 = 100.0% [70.1, 100.0] | yes |
| claude-haiku-5-5 | window_latest | 0/12 = 0.0% [0.0, 24.3] | 9/12 = 75.0% [46.8, 91.1] | yes |
| claude-haiku-5-5 | window_running | 0/12 = 0.0% [0.0, 24.3] | 4/12 = 33.3% [13.8, 60.9] | no |
| claude-haiku-5-5 | dedup | 0/12 = 0.0% [0.0, 24.3] | 11/12 = 91.7% [64.6, 98.5] | yes |
| claude-haiku-5-5 | transaction | 3/15 = 20.0% [7.0, 45.2] | 15/15 = 100.0% [79.6, 100.0] | yes |
| claude-haiku-5-5 | join_aggregate | 0/12 = 0.0% [0.0, 24.3] | 10/12 = 83.3% [55.2, 95.3] | yes |
| claude-haiku-5-5 | ALL | 12/120 = 10.0% [5.8, 16.7] | 100/120 = 83.3% [75.7, 88.9] | yes |
| claude-sonnet-5-5 | upsert | 0/15 = 0.0% [0.0, 20.4] | 6/15 = 40.0% [19.8, 64.3] | no |
| claude-sonnet-5-5 | update_delete | 8/18 = 44.4% [24.6, 66.3] | 15/18 = 83.3% [60.8, 94.2] | no |
| claude-sonnet-5-5 | edge | 0/15 = 0.0% [0.0, 20.4] | 0/15 = 0.0% [0.0, 20.4] | no |
| claude-sonnet-5-5 | insert_select | 0/9 = 0.0% [0.0, 29.9] | 9/9 = 100.0% [70.1, 100.0] | yes |
| claude-sonnet-5-5 | window_latest | 0/12 = 0.0% [0.0, 24.3] | 0/12 = 0.0% [0.0, 24.3] | no |
| claude-sonnet-5-5 | window_running | 0/12 = 0.0% [0.0, 24.3] | 0/12 = 0.0% [0.0, 24.3] | no |
| claude-sonnet-5-5 | dedup | 0/12 = 0.0% [0.0, 24.3] | 2/12 = 16.7% [4.7, 44.8] | no |
| claude-sonnet-5-5 | transaction | 3/15 = 20.0% [7.0, 45.2] | 12/15 = 80.0% [54.8, 93.0] | yes |
| claude-sonnet-5-5 | join_aggregate | 0/12 = 0.0% [0.0, 24.3] | 0/12 = 0.0% [0.0, 24.3] | no |
| claude-sonnet-5-5 | ALL | 11/120 = 9.2% [5.2, 15.7] | 44/120 = 36.7% [28.6, 45.6] | yes |

Control arm of phase 3 (reference line, not rerun): claude-haiku-5-5 116/120 = 96.7% [91.7, 98.7]; claude-sonnet-5-5 76/120 = 63.3% [54.4, 71.4]

## Classes of the pg arm, phase 3 against phase 3b (generations)

| model | phase | correct | wrong_state | refused | syntax_error | runtime_error | timeout | not_a_query | failed_generation | engine_killed |
|---|---|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | 3 | 12 | 3 | 42 | 0 | 63 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | 3b | 100 | 2 | 4 | 0 | 14 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | 3 | 11 | 0 | 4 | 6 | 16 | 0 | 83 | 0 | 0 |
| claude-sonnet-5-5 | 3b | 44 | 0 | 3 | 3 | 2 | 0 | 68 | 0 | 0 |

## SQLSTATE of the pg arm's failed generations (model, class, SQLSTATE: count)

{"claude-haiku-5-5|refused|0A000": 4, "claude-haiku-5-5|runtime_error|42804": 2, "claude-haiku-5-5|runtime_error|42P01": 12, "claude-sonnet-5-5|refused|0A000": 3, "claude-sonnet-5-5|runtime_error|42804": 2, "claude-sonnet-5-5|syntax_error|42601": 3}

## Refused by the prototype (0A000), ranked by count: the engine's own message

| message stem | generations | of them correct on PostgreSQL 18 | ran on PostgreSQL 18 | tasks |
|---|---|---|---|---|
| IS DISTINCT FROM is not supported by the postgresql language | 3 | 3 | 3 | X03 |
| OVER is not supported by the postgresql language | 2 | 2 | 2 | R01 |
| VALUES is not supported by the postgresql language | 1 | 1 | 1 | U05 |
| COPY is not supported by the postgresql language | 1 | 0 | 0 | L02 |

## What the pg-arm generations contain (a lexical read; outcome of the generations that contain it)

| feature | generations | correct | wrong_state | refused | syntax_error | runtime_error |
|---|---|---|---|---|---|---|
| on_conflict_do_update | 19 | 10 | 0 | 0 | 0 | 0 |
| on_conflict_do_nothing | 6 | 6 | 0 | 0 | 0 | 0 |
| insert_select | 115 | 63 | 0 | 7 | 3 | 9 |
| window_over | 26 | 8 | 0 | 3 | 2 | 0 |
| row_number | 12 | 4 | 0 | 1 | 1 | 0 |
| rank_dense_rank | 6 | 3 | 0 | 0 | 0 | 0 |
| lag_lead | 3 | 1 | 0 | 0 | 1 | 0 |
| sum_over | 5 | 0 | 0 | 2 | 0 | 0 |
| distinct_on | 2 | 0 | 0 | 0 | 0 | 0 |
| update_from | 30 | 11 | 0 | 0 | 0 | 6 |
| delete_using | 1 | 0 | 0 | 0 | 0 | 0 |
| exists_subquery | 66 | 32 | 0 | 4 | 1 | 2 |
| in_subquery | 30 | 17 | 0 | 0 | 0 | 1 |
| scalar_subquery_in_set_or_values | 23 | 6 | 0 | 0 | 0 | 5 |
| begin_commit | 39 | 31 | 1 | 1 | 0 | 1 |
| rollback | 6 | 6 | 0 | 0 | 0 | 0 |
| cast_or_double_colon | 14 | 4 | 0 | 0 | 0 | 2 |
| least_greatest | 3 | 0 | 0 | 0 | 0 | 0 |
| coalesce | 7 | 1 | 0 | 0 | 1 | 2 |
| concat_bars | 6 | 6 | 0 | 0 | 0 | 0 |
| cross_join_or_comma_from | 5 | 4 | 0 | 0 | 0 | 0 |
| not_in_subquery | 4 | 3 | 0 | 0 | 0 | 0 |

## Wrong states of the pg arm: 2; of them the same statement gives the reference state on PostgreSQL 18 (an engine difference): 0

- claude-haiku-5-5::pg::W04::2: PostgreSQL 18 correct = False
- claude-haiku-5-5::pg::W04::3: PostgreSQL 18 correct = False

## Sensitivity: only the 40 tasks whose gold runs on this prototype

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 100/120 = 83.3% [75.7, 88.9] | 44/120 = 36.7% [28.6, 45.6] |

## Reading rule (pre-registered)

Two arms differ when their Wilson intervals are disjoint; overlapping intervals are reported as not distinguishable.

