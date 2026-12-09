### Correct in one shot, COMMON set (share of all samples; 95% bootstrap over questions)

| model | arm | easy | medium | hard | all |
|---|---|---|---|---|---|
| claude-haiku-5-5 | pg | 100% [100, 100] | 98% [93, 100] | 94% [87, 98] | 97% [93, 99] |
| claude-haiku-5-5 | sql | 100% [100, 100] | 66% [52, 78] | 43% [31, 57] | 65% [56, 73] |
| claude-haiku-5-5 | sql_doc | 100% [100, 100] | 73% [59, 85] | 42% [30, 54] | 67% [58, 75] |
| claude-haiku-5-5 | cypher | 100% [100, 100] | 98% [93, 100] | 99% [98, 100] | 99% [96, 100] |
| claude-sonnet-5-5 | pg | 100% [100, 100] | 96% [89, 100] | 96% [90, 100] | 97% [94, 99] |
| claude-sonnet-5-5 | sql | 100% [100, 100] | 85% [75, 94] | 46% [33, 60] | 73% [65, 80] |
| claude-sonnet-5-5 | sql_doc | 100% [100, 100] | 87% [76, 96] | 48% [34, 61] | 74% [66, 82] |
| claude-sonnet-5-5 | cypher | 100% [100, 100] | 98% [93, 100] | 99% [98, 100] | 99% [96, 100] |

### Correct in one shot, FULL set (share of all samples; 95% bootstrap over questions)

| model | arm | easy | medium | hard | all |
|---|---|---|---|---|---|
| claude-haiku-5-5 | pg | 100% [100, 100] | 98% [93, 100] | 94% [87, 98] | 97% [93, 99] |
| claude-haiku-5-5 | sql | 100% [100, 100] | 66% [52, 78] | 43% [31, 57] | 65% [56, 73] |
| claude-haiku-5-5 | sql_doc | 100% [100, 100] | 73% [59, 85] | 42% [30, 54] | 67% [58, 75] |
| claude-haiku-5-5 | cypher | 100% [100, 100] | 98% [93, 100] | 99% [98, 100] | 99% [96, 100] |
| claude-sonnet-5-5 | pg | 100% [100, 100] | 96% [89, 100] | 96% [90, 100] | 97% [94, 99] |
| claude-sonnet-5-5 | sql | 100% [100, 100] | 85% [75, 94] | 46% [33, 60] | 73% [65, 80] |
| claude-sonnet-5-5 | sql_doc | 100% [100, 100] | 87% [76, 96] | 48% [34, 61] | 74% [66, 82] |
| claude-sonnet-5-5 | cypher | 100% [100, 100] | 98% [93, 100] | 99% [98, 100] | 99% [96, 100] |

### Outcome classes (all questions)

| model | arm | ok | wrong | syntax | runtime | refused 0A000 | timeout | no query |
|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | pg | 313 | 6 | 0 | 0 | 5 | 0 | 0 |
| claude-haiku-5-5 | sql | 209 | 53 | 54 | 8 | 0 | 0 | 0 |
| claude-haiku-5-5 | sql_doc | 216 | 68 | 36 | 4 | 0 | 0 | 0 |
| claude-haiku-5-5 | cypher | 320 | 4 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | pg | 314 | 3 | 0 | 0 | 7 | 0 | 0 |
| claude-sonnet-5-5 | sql | 236 | 47 | 36 | 5 | 0 | 0 | 0 |
| claude-sonnet-5-5 | sql_doc | 241 | 43 | 35 | 5 | 0 | 0 | 0 |
| claude-sonnet-5-5 | cypher | 320 | 3 | 0 | 1 | 0 | 0 | 0 |

### pg arm capability: the same query on PostgreSQL 18.7 and on the engine

| model | tier | correct on both | correct on PG18 only (gap of our language) | wrong on both | correct on ours only |
|---|---|---|---|---|---|
| claude-haiku-5-5 | easy | 72 | 0 | 0 | 0 |
| claude-haiku-5-5 | medium | 120 | 0 | 3 | 0 |
| claude-haiku-5-5 | hard | 121 | 5 | 3 | 0 |
| claude-sonnet-5-5 | easy | 72 | 0 | 0 | 0 |
| claude-sonnet-5-5 | medium | 118 | 2 | 3 | 0 |
| claude-sonnet-5-5 | hard | 124 | 5 | 0 | 0 |
