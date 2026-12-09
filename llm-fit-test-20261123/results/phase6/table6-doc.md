| model | arm | runs | success (Wilson 95%) | task bootstrap 95% | state ok strict | state ok normalised | answers ok | lenient state ok | calls/run | error rate per call | refused 0A000 | syntax | runtime | budget exhausted | runs with a 0A000 refusal | failed: wrong state only / wrong answer only / both / engine timeout | USD per task |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | sql_doc | 84 | 80/84 = 95.2% [88.4, 98.1] | [86.9, 100.0] | 80 | 80 | 84 | 80 | 3.86 | 18/324 = 5.6% | 0 | 15 | 3 | 0 | 0 | 4 / 0 / 0 / 0 | 0.0009 |
| claude-sonnet-5-5 | sql_doc | 84 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | 81 | 2.98 | 6/250 = 2.4% | 0 | 4 | 2 | 0 | 0 | 3 / 0 / 0 / 0 | 0.0083 |

Success per family (Wilson 95%)

| model | arm | remember | recall | correct | forget | consolidate | reason |
|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | sql_doc | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 11/12 = 91.7% [64.6, 98.5] | 12/12 = 100.0% [75.8, 100.0] |
| claude-sonnet-5-5 | sql_doc | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |

Error calls by SQLSTATE (or exception class when the engine has none)

| model | arm | SQLSTATE or class | calls |
|---|---|---|---|
| claude-haiku-5-5 | sql_doc | CommandSQLParsingException | 15 |
| claude-haiku-5-5 | sql_doc | UnknownFunctionException | 3 |
| claude-sonnet-5-5 | sql_doc | CommandSQLParsingException | 4 |
| claude-sonnet-5-5 | sql_doc | UnknownFunctionException | 2 |

Stop reasons of the requests (refusal = a safety classifier; max_tokens = a cut answer)

| model | arm | stop reason | requests |
|---|---|---|---|
| claude-haiku-5-5 | sql_doc | end_turn | 105 |
| claude-haiku-5-5 | sql_doc | tool_use | 324 |
| claude-sonnet-5-5 | sql_doc | end_turn | 105 |
| claude-sonnet-5-5 | sql_doc | tool_use | 250 |
