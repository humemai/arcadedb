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

