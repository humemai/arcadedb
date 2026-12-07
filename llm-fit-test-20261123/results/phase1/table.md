## Correct answers (95% Wilson interval)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 80/117 = 68.4% [59.5, 76.1] | 74/117 = 63.2% [54.2, 71.4] |
| sql_control | 114/117 = 97.4% [92.7, 99.1] | 109/117 = 93.2% [87.1, 96.5] |
| sql_original | 116/117 = 99.1% [95.3, 99.8] | 112/117 = 95.7% [90.4, 98.2] |
| cypher_original | 115/117 = 98.3% [94.0, 99.5] | 108/117 = 92.3% [86.0, 95.9] |

## By question group

| arm | model | single | join | multi_join | graph |
|---|---|---|---|---|---|
| pg | claude-haiku-5-5 | 30/30 = 100.0% [88.6, 100.0] | 24/30 = 80.0% [62.7, 90.5] | 23/30 = 76.7% [59.1, 88.2] | 3/27 = 11.1% [3.9, 28.1] |
| pg | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 21/30 = 70.0% [52.1, 83.3] | 23/30 = 76.7% [59.1, 88.2] | 0/27 = 0.0% [0.0, 12.5] |
| sql_control | claude-haiku-5-5 | 30/30 = 100.0% [88.6, 100.0] | 27/30 = 90.0% [74.4, 96.5] | 30/30 = 100.0% [88.6, 100.0] | 27/27 = 100.0% [87.5, 100.0] |
| sql_control | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 19/27 = 70.4% [51.5, 84.1] |
| sql_original | claude-haiku-5-5 | 30/30 = 100.0% [88.6, 100.0] | 29/30 = 96.7% [83.3, 99.4] | 30/30 = 100.0% [88.6, 100.0] | 27/27 = 100.0% [87.5, 100.0] |
| sql_original | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 22/27 = 81.5% [63.3, 91.8] |
| cypher_original | claude-haiku-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 25/27 = 92.6% [76.6, 97.9] |
| cypher_original | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 27/30 = 90.0% [74.4, 96.5] | 21/27 = 77.8% [59.2, 89.4] |

## pass@3 (a question counts when any of its 3 samples is correct)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 27/39 | 25/39 |
| sql_control | 39/39 | 37/39 |
| sql_original | 39/39 | 38/39 |
| cypher_original | 39/39 | 36/39 |

## Where the pg arm loses its answers: classes per model and group (generations)

| model | group | n | correct | wrong_answer | syntax_error | outside_subset | runtime_error | timeout | not_a_query | failed_generation | engine_killed |
|---|---|---|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | single | 30 | 30 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | join | 30 | 24 | 0 | 0 | 6 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | multi_join | 30 | 23 | 0 | 0 | 7 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | graph | 27 | 3 | 0 | 0 | 24 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | all | 117 | 80 | 0 | 0 | 37 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | single | 30 | 30 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | join | 30 | 21 | 0 | 0 | 3 | 0 | 0 | 6 | 0 | 0 |
| claude-sonnet-5-5 | multi_join | 30 | 23 | 0 | 0 | 3 | 0 | 0 | 4 | 0 | 0 |
| claude-sonnet-5-5 | graph | 27 | 0 | 0 | 0 | 5 | 0 | 0 | 22 | 0 | 0 |
| claude-sonnet-5-5 | all | 117 | 74 | 0 | 0 | 11 | 0 | 0 | 32 | 0 | 0 |

runtime errors of the pg arm by SQLSTATE (or exception class when none): {}

## Sensitivity: only the questions whose PG gold runs on this engine

questions: ['A01', 'A02', 'A03', 'A04', 'A05', 'A06', 'A07', 'A08', 'A09', 'A10', 'B01', 'B02', 'B03', 'B04', 'B05', 'B06', 'B09', 'B10', 'C01', 'C02', 'C03', 'C04', 'C05', 'C06', 'C07', 'C08', 'C10', 'D01', 'D04']

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 80/87 = 92.0% [84.3, 96.0] | 74/87 = 85.1% [76.1, 91.1] |
| sql_control | 84/87 = 96.6% [90.3, 98.8] | 84/87 = 96.6% [90.3, 98.8] |
| sql_original | 86/87 = 98.9% [93.8, 99.8] | 85/87 = 97.7% [92.0, 99.4] |
| cypher_original | 87/87 = 100.0% [95.8, 100.0] | 81/87 = 93.1% [85.8, 96.8] |

## Reading rule (pre-registered)

Two arms differ when their Wilson intervals are disjoint; overlapping intervals are reported as not distinguishable.
