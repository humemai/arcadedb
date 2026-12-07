## Correct answers (95% Wilson interval)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 107/117 = 91.5% [85.0, 95.3] | 86/117 = 73.5% [64.9, 80.7] |
| sql_control | 116/117 = 99.1% [95.3, 99.8] | 107/117 = 91.5% [85.0, 95.3] |
| sql_original | 116/117 = 99.1% [95.3, 99.8] | 112/117 = 95.7% [90.4, 98.2] |
| cypher_original | 115/117 = 98.3% [94.0, 99.5] | 108/117 = 92.3% [86.0, 95.9] |

## By question group

| arm | model | single | join | multi_join | graph |
|---|---|---|---|---|---|
| pg | claude-haiku-5-5 | 30/30 = 100.0% [88.6, 100.0] | 29/30 = 96.7% [83.3, 99.4] | 30/30 = 100.0% [88.6, 100.0] | 18/27 = 66.7% [47.8, 81.4] |
| pg | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 28/30 = 93.3% [78.7, 98.2] | 27/30 = 90.0% [74.4, 96.5] | 1/27 = 3.7% [0.7, 18.3] |
| sql_control | claude-haiku-5-5 | 29/30 = 96.7% [83.3, 99.4] | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 27/27 = 100.0% [87.5, 100.0] |
| sql_control | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 17/27 = 63.0% [44.2, 78.5] |
| sql_original | claude-haiku-5-5 | 30/30 = 100.0% [88.6, 100.0] | 29/30 = 96.7% [83.3, 99.4] | 30/30 = 100.0% [88.6, 100.0] | 27/27 = 100.0% [87.5, 100.0] |
| sql_original | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 22/27 = 81.5% [63.3, 91.8] |
| cypher_original | claude-haiku-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 25/27 = 92.6% [76.6, 97.9] |
| cypher_original | claude-sonnet-5-5 | 30/30 = 100.0% [88.6, 100.0] | 30/30 = 100.0% [88.6, 100.0] | 27/30 = 90.0% [74.4, 96.5] | 21/27 = 77.8% [59.2, 89.4] |

## pass@3 (a question counts when any of its 3 samples is correct)

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 37/39 | 30/39 |
| sql_control | 39/39 | 37/39 |
| sql_original | 39/39 | 38/39 |
| cypher_original | 39/39 | 36/39 |

## Where the pg arm loses its answers: classes per model and group (generations)

| model | group | n | correct | wrong_answer | syntax_error | outside_subset | runtime_error | timeout | not_a_query | failed_generation | engine_killed |
|---|---|---|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | single | 30 | 30 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | join | 30 | 29 | 0 | 0 | 0 | 1 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | multi_join | 30 | 30 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | graph | 27 | 18 | 0 | 0 | 1 | 8 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | all | 117 | 107 | 0 | 0 | 1 | 9 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | single | 30 | 30 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | join | 30 | 28 | 0 | 0 | 0 | 0 | 0 | 2 | 0 | 0 |
| claude-sonnet-5-5 | multi_join | 30 | 27 | 0 | 0 | 0 | 0 | 0 | 3 | 0 | 0 |
| claude-sonnet-5-5 | graph | 27 | 1 | 0 | 0 | 0 | 3 | 0 | 23 | 0 | 0 |
| claude-sonnet-5-5 | all | 117 | 86 | 0 | 0 | 0 | 3 | 0 | 28 | 0 | 0 |

runtime errors of the pg arm by SQLSTATE (or exception class when none): {"claude-haiku-5-5:53200": 9, "claude-sonnet-5-5:53200": 3}

## Sensitivity: only the questions whose PG gold runs on this engine

questions: ['A01', 'A02', 'A03', 'A04', 'A05', 'A06', 'A07', 'A08', 'A09', 'A10', 'B01', 'B02', 'B03', 'B04', 'B05', 'B06', 'B09', 'B10', 'C01', 'C02', 'C03', 'C04', 'C05', 'C06', 'C07', 'C08', 'C10', 'D01', 'D04', 'D08']

| arm | claude-haiku-5-5 | claude-sonnet-5-5 |
|---|---|---|
| pg | 87/90 = 96.7% [90.7, 98.9] | 81/90 = 90.0% [82.1, 94.6] |
| sql_control | 89/90 = 98.9% [94.0, 99.8] | 87/90 = 96.7% [90.7, 98.9] |
| sql_original | 89/90 = 98.9% [94.0, 99.8] | 88/90 = 97.8% [92.3, 99.4] |
| cypher_original | 88/90 = 97.8% [92.3, 99.4] | 84/90 = 93.3% [86.2, 96.9] |

## Reading rule (pre-registered)

Two arms differ when their Wilson intervals are disjoint; overlapping intervals are reported as not distinguishable.
