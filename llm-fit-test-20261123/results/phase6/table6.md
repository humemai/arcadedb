| model | arm | runs | success (Wilson 95%) | task bootstrap 95% | state ok strict | state ok normalised | answers ok | lenient state ok | calls/run | error rate per call | refused 0A000 | syntax | runtime | budget exhausted | runs with a 0A000 refusal | failed: wrong state only / wrong answer only / both / engine timeout | USD per task |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | cypher | 84 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | 81 | 2.85 | 5/239 = 2.1% | 0 | 4 | 1 | 0 | 0 | 3 / 0 / 0 / 0 | 0.0007 |
| claude-haiku-5-5 | pg | 84 | 79/84 = 94.0% [86.8, 97.4] | [85.7, 100.0] | 79 | 79 | 84 | 79 | 2.90 | 4/244 = 1.6% | 4 | 0 | 0 | 0 | 4 | 5 / 0 / 0 / 0 | 0.0009 |
| claude-haiku-5-5 | sql_script | 84 | 79/84 = 94.0% [86.8, 97.4] | [85.7, 100.0] | 79 | 79 | 84 | 79 | 4.65 | 32/391 = 8.2% | 0 | 27 | 5 | 1 | 0 | 5 / 0 / 0 / 0 | 0.0011 |
| claude-sonnet-5-5 | cypher | 84 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | 81 | 2.27 | 6/191 = 3.1% | 0 | 6 | 0 | 0 | 0 | 3 / 0 / 0 / 0 | 0.0064 |
| claude-sonnet-5-5 | pg | 84 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | 81 | 2.67 | 19/224 = 8.5% | 17 | 0 | 2 | 0 | 14 | 3 / 0 / 0 / 0 | 0.0088 |
| claude-sonnet-5-5 | sql_script | 84 | 80/84 = 95.2% [88.4, 98.1] | [86.9, 100.0] | 80 | 80 | 84 | 80 | 3.12 | 21/262 = 8.0% | 0 | 17 | 4 | 0 | 0 | 4 / 0 / 0 / 0 | 0.0076 |

Success per family (Wilson 95%)

| model | arm | remember | recall | correct | forget | consolidate | reason |
|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | cypher | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| claude-haiku-5-5 | pg | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 13/15 = 86.7% [62.1, 96.3] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| claude-haiku-5-5 | sql_script | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 14/15 = 93.3% [70.2, 98.8] | 11/12 = 91.7% [64.6, 98.5] | 12/12 = 100.0% [75.8, 100.0] |
| claude-sonnet-5-5 | cypher | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| claude-sonnet-5-5 | pg | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| claude-sonnet-5-5 | sql_script | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 11/12 = 91.7% [64.6, 98.5] | 12/12 = 100.0% [75.8, 100.0] |

Error calls by SQLSTATE (or exception class when the engine has none)

| model | arm | SQLSTATE or class | calls |
|---|---|---|---|
| claude-haiku-5-5 | cypher | CommandParsingException | 4 |
| claude-haiku-5-5 | cypher | CommandSemanticException | 1 |
| claude-haiku-5-5 | pg | 0A000 | 4 |
| claude-haiku-5-5 | sql_script | CommandSQLParsingException | 27 |
| claude-haiku-5-5 | sql_script | UnknownFunctionException | 5 |
| claude-sonnet-5-5 | cypher | CommandParsingException | 6 |
| claude-sonnet-5-5 | pg | 0A000 | 17 |
| claude-sonnet-5-5 | pg | 42804 | 1 |
| claude-sonnet-5-5 | pg | 42P01 | 1 |
| claude-sonnet-5-5 | sql_script | CommandSQLParsingException | 17 |
| claude-sonnet-5-5 | sql_script | UnknownFunctionException | 4 |

Stop reasons of the requests (refusal = a safety classifier; max_tokens = a cut answer)

| model | arm | stop reason | requests |
|---|---|---|---|
| claude-haiku-5-5 | cypher | end_turn | 105 |
| claude-haiku-5-5 | cypher | tool_use | 239 |
| claude-haiku-5-5 | pg | end_turn | 105 |
| claude-haiku-5-5 | pg | tool_use | 244 |
| claude-haiku-5-5 | sql_script | end_turn | 105 |
| claude-haiku-5-5 | sql_script | tool_use | 391 |
| claude-sonnet-5-5 | cypher | end_turn | 105 |
| claude-sonnet-5-5 | cypher | tool_use | 191 |
| claude-sonnet-5-5 | pg | end_turn | 105 |
| claude-sonnet-5-5 | pg | tool_use | 224 |
| claude-sonnet-5-5 | sql_script | end_turn | 105 |
| claude-sonnet-5-5 | sql_script | tool_use | 262 |
