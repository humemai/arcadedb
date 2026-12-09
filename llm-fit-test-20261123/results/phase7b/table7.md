### Correct in one shot, COMMON set (share of all samples; 95% bootstrap over questions)

| model | arm | easy | medium | hard | all |
|---|---|---|---|---|---|
| claude-haiku-5-5 | pg | 100% [100, 100] | 98% [93, 100] | 98% [94, 100] | 98% [95, 100] |
| claude-haiku-5-5 | sql | - | - | - | - |
| claude-haiku-5-5 | sql_doc | - | - | - | - |
| claude-haiku-5-5 | cypher | - | - | - | - |
| claude-sonnet-5-5 | pg | 100% [100, 100] | 98% [93, 100] | 98% [94, 100] | 98% [96, 100] |
| claude-sonnet-5-5 | sql | - | - | - | - |
| claude-sonnet-5-5 | sql_doc | - | - | - | - |
| claude-sonnet-5-5 | cypher | - | - | - | - |

### Correct in one shot, FULL set (share of all samples; 95% bootstrap over questions)

| model | arm | easy | medium | hard | all |
|---|---|---|---|---|---|
| claude-haiku-5-5 | pg | 100% [100, 100] | 98% [93, 100] | 98% [94, 100] | 98% [95, 100] |
| claude-haiku-5-5 | sql | - | - | - | - |
| claude-haiku-5-5 | sql_doc | - | - | - | - |
| claude-haiku-5-5 | cypher | - | - | - | - |
| claude-sonnet-5-5 | pg | 100% [100, 100] | 98% [93, 100] | 98% [94, 100] | 98% [96, 100] |
| claude-sonnet-5-5 | sql | - | - | - | - |
| claude-sonnet-5-5 | sql_doc | - | - | - | - |
| claude-sonnet-5-5 | cypher | - | - | - | - |

### Outcome classes (all questions)

| model | arm | ok | wrong | syntax | runtime | refused 0A000 | timeout | no query |
|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | pg | 318 | 6 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | sql | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | sql_doc | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | cypher | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | pg | 318 | 4 | 0 | 2 | 0 | 0 | 0 |
| claude-sonnet-5-5 | sql | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | sql_doc | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | cypher | 0 | 0 | 0 | 0 | 0 | 0 | 0 |

### pg arm capability: the same query on PostgreSQL 18.7 and on the engine

| model | tier | correct on both | correct on PG18 only (gap of our language) | wrong on both | correct on ours only |
|---|---|---|---|---|---|
| claude-haiku-5-5 | easy | 72 | 0 | 0 | 0 |
| claude-haiku-5-5 | medium | 120 | 0 | 3 | 0 |
| claude-haiku-5-5 | hard | 126 | 0 | 3 | 0 |
| claude-sonnet-5-5 | easy | 72 | 0 | 0 | 0 |
| claude-sonnet-5-5 | medium | 120 | 0 | 3 | 0 |
| claude-sonnet-5-5 | hard | 126 | 0 | 3 | 0 |
