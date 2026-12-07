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

