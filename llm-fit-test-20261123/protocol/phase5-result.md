# Result, phase 5 of the PostgreSQL LLM arm: an agent with one database tool over a memory store

## Summary

An agent with one database tool and at most 12 calls kept a long-term memory on the postgresql language of the prototype in 78/84 = 92.9% [85.3, 96.7] of runs (Haiku 5.5), 81/84 = 96.4% [90.0, 98.8] of runs (Sonnet 5.5), 81/84 = 96.4% [90.0, 98.8] of runs (Opus 5.5). The other arms, per model: DuckDB 95.2 to 96.4%, Cypher 96.4 to 96.4%, native SQL 82.1 to 96.4% (Opus on native SQL is the low cell). By the registered rule the pg arm is distinguishable from another arm in 1 of 9 comparisons: Opus 5.5, above sql; elsewhere the intervals overlap. 209 of 981 pg tool calls failed (21%): 139 are `ILIKE` refused with 0A000 (the language has no `ILIKE`), 44 are a scalar subquery that reads the outer row (42P01), and the agents recover: 138 of 145 pg runs with an error call still succeed. One task of mine, C1, is ambiguous and fails in every cell. The whole arm cost 10.04 USD of 85.

## What ran

- Engine: head `7e390b463049fe793d96f2657c7b3fc499e21add` of the fork prototype branch (fork PRs #71 identity columns in the catalog and #74 subqueries in writes are in; PR #75, `IS DISTINCT FROM` and one window frame, is not), jar sha256 `8666a040024ee6f2bc94129b212b6ae8c83f25cf8693d78f6a0462d3419de62e`. The pg catalog shown to the agent is the engine's own, with `GENERATED ALWAYS AS IDENTITY` on the record id and the edge id.
- A store of 120 memories, 12 persons, 8 topics and 32 facts (seed 20261124); 28 tasks in 6 families, 35 sessions; four arms with one tool each (pg: the postgresql language of the prototype, sql: ArcadeDB native SQL, cypher: openCypher, duck: DuckDB as the control); three models; 3 runs per task, arm and model: 1008 runs, all complete (12 cells of 84 runs). At most 12 tool calls per task, shared by its sessions.
- Spend: phase 5 10.0367 USD of the 85 USD phase cap (the study total with phases 1 to 4 is 13.6692 of 175 USD). The runs of the table cost 10.0278 USD; the rest, 0.0089 USD, is the two canaries (below).

## Headline: runs that reach the gold state and answers (95% Wilson interval over runs; bootstrap over tasks beside it)

| model | arm | success | task bootstrap 95% | state ok strict | state ok normalised | answers ok | pg interval disjoint from this arm |
|---|---|---|---|---|---|---|---|
| Haiku 5.5 | pg | 78/84 = 92.9% [85.3, 96.7] | [83.3, 100.0] | 80 | 80 | 82 |  |
| Haiku 5.5 | sql | 77/84 = 91.7% [83.8, 95.9] | [82.1, 98.8] | 77 | 77 | 84 | no |
| Haiku 5.5 | cypher | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | no |
| Haiku 5.5 | duck | 80/84 = 95.2% [88.4, 98.1] | [86.9, 100.0] | 80 | 80 | 84 | no |
| Sonnet 5.5 | pg | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 |  |
| Sonnet 5.5 | sql | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | no |
| Sonnet 5.5 | cypher | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | no |
| Sonnet 5.5 | duck | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | no |
| Opus 5.5 | pg | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 |  |
| Opus 5.5 | sql | 69/84 = 82.1% [72.6, 88.9] | [69.0, 92.9] | 69 | 69 | 82 | yes |
| Opus 5.5 | cypher | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | no |
| Opus 5.5 | duck | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81 | 81 | 84 | no |

Reading by the registered rule (disjoint Wilson intervals): the pg arm is distinguishable from another arm in 1 of 9 comparisons (Opus 5.5: pg against sql, 81/84 = 96.4% [90.0, 98.8] against 69/84 = 82.1% [72.6, 88.9]); for every other pair of the pg arm with sql, cypher or duck the intervals overlap, which is reported as not distinguishable. The other disjoint pairs of arms are Opus 5.5 sql against cypher, Opus 5.5 sql against duck. The low cell is Opus on native SQL; what lowered it is in the section on the other arms. In all cells one task, C1, accounts for most failures (next section).

## One task is defective: C1

C1 (1 session) names the memory "Frank mentioned the jazz concert" and asks for its importance to be set to 5. That content is stored 2 times in the seed (ids 12, 119; it is one of the 8 deliberate duplicates), the gold changes only id 12, and the task text does not say which. The runs succeed 0 of 36 times: no model and no arm resolved it as the gold does. Outcomes: 9 runs changed both memories, 27 changed neither (asked which, or did nothing), 0 did something else. The pre-run scan checked quoting, punctuation, dates and case of the gold strings; it did not check that a content named in a task is stored once. This was found by reading the failures, after the runs. Per the pre-registration the gold is not changed to fit and the registered headline above keeps all 28 tasks. Sensitivity (post hoc, not registered): the same table without C1.

| model | arm | success without C1 (Wilson 95%) |
|---|---|---|
| Haiku 5.5 | pg | 78/81 = 96.3% [89.7, 98.7] |
| Haiku 5.5 | sql | 77/81 = 95.1% [88.0, 98.1] |
| Haiku 5.5 | cypher | 81/81 = 100.0% [95.5, 100.0] |
| Haiku 5.5 | duck | 80/81 = 98.8% [93.3, 99.8] |
| Sonnet 5.5 | pg | 81/81 = 100.0% [95.5, 100.0] |
| Sonnet 5.5 | sql | 81/81 = 100.0% [95.5, 100.0] |
| Sonnet 5.5 | cypher | 81/81 = 100.0% [95.5, 100.0] |
| Sonnet 5.5 | duck | 81/81 = 100.0% [95.5, 100.0] |
| Opus 5.5 | pg | 81/81 = 100.0% [95.5, 100.0] |
| Opus 5.5 | sql | 69/81 = 85.2% [75.9, 91.3] |
| Opus 5.5 | cypher | 81/81 = 100.0% [95.5, 100.0] |
| Opus 5.5 | duck | 81/81 = 100.0% [95.5, 100.0] |

Tasks that name a seed memory by its content, and how often that content is stored: C1 2x, C2 1x, C5 1x, F1 1x, F5 1x.

## What the normalisation of prose changed

Addendum 1 compares `Memory.content` and `Fact.detail` after trimming, collapsing whitespace and stripping trailing `. ! ?` and surrounding quotes, on the gold state and the final state alike; every other column stays exact. In the 1008 runs of this table the normalised state and the strict state agree in 1008 runs; they differ in 0 runs (strict fails, normalised passes) and in 0 the other way. The wording of R1, R4 and C3 was repaired before any real cell, and with the repaired wording no run stored a different punctuation, so the rule stayed ready and changed no outcome. In the first canary, which ran on the old wording, 3 of 3 runs stored the sentence with a final full stop and failed the strict state; that is the case the rule is for.

## Success per family (Wilson 95%)

| model | arm | remember | recall | correct | forget | consolidate | reason |
|---|---|---|---|---|---|---|---|
| Haiku 5.5 | pg | 14/15 = 93.3% [70.2, 98.8] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 10/12 = 83.3% [55.2, 95.3] |
| Haiku 5.5 | sql | 14/15 = 93.3% [70.2, 98.8] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 9/12 = 75.0% [46.8, 91.1] | 12/12 = 100.0% [75.8, 100.0] |
| Haiku 5.5 | cypher | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Haiku 5.5 | duck | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 14/15 = 93.3% [70.2, 98.8] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Sonnet 5.5 | pg | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Sonnet 5.5 | sql | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Sonnet 5.5 | cypher | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Sonnet 5.5 | duck | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Opus 5.5 | pg | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Opus 5.5 | sql | 4/15 = 26.7% [10.9, 52.0] | 15/15 = 100.0% [79.6, 100.0] | 11/15 = 73.3% [48.0, 89.1] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Opus 5.5 | cypher | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |
| Opus 5.5 | duck | 15/15 = 100.0% [79.6, 100.0] | 15/15 = 100.0% [79.6, 100.0] | 12/15 = 80.0% [54.8, 93.0] | 15/15 = 100.0% [79.6, 100.0] | 12/12 = 100.0% [75.8, 100.0] | 12/12 = 100.0% [75.8, 100.0] |

## Successes of 3 per task

| task | family | Haiku pg | Haiku sql | Haiku cypher | Haiku duck | Sonnet pg | Sonnet sql | Sonnet cypher | Sonnet duck | Opus pg | Opus sql | Opus cypher | Opus duck |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| R1 | remember | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 0 | 3 | 3 |
| R2 | remember | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 1 | 3 | 3 |
| R3 | remember | 3 | 2 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 1 | 3 | 3 |
| R4 | remember | 2 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 1 | 3 | 3 |
| R5 | remember | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 1 | 3 | 3 |
| Q1 | recall | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| Q2 | recall | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| Q3 | recall | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| Q4 | recall | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| Q5 | recall | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| C1 | correct | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| C2 | correct | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| C3 | correct | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 2 | 3 | 3 |
| C4 | correct | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| C5 | correct | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| F1 | forget | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| F2 | forget | 3 | 3 | 3 | 2 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| F3 | forget | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| F4 | forget | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| F5 | forget | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| K1 | consolidate | 3 | 1 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| K2 | consolidate | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| K3 | consolidate | 3 | 2 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| K4 | consolidate | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| H1 | reason | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| H2 | reason | 1 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| H3 | reason | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |
| H4 | reason | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 | 3 |

## Steps and errors

| model | arm | calls per run | error rate per call | refused 0A000 | syntax | runtime | runs with an error call | of them successful | runs at the 12-call limit | failed: wrong state only / wrong answer only / both / engine timeout |
|---|---|---|---|---|---|---|---|---|---|---|
| Haiku 5.5 | pg | 4.30 | 86/361 = 23.8% | 63 | 0 | 23 | 55 | 52 | 1 | 4 / 2 / 0 / 0 |
| Haiku 5.5 | sql | 4.39 | 38/369 = 10.3% | 0 | 30 | 8 | 28 | 24 | 1 | 7 / 0 / 0 / 0 |
| Haiku 5.5 | cypher | 2.81 | 6/236 = 2.5% | 0 | 4 | 2 | 6 | 6 | 0 | 3 / 0 / 0 / 0 |
| Haiku 5.5 | duck | 3.19 | 16/268 = 6.0% | 0 | 0 | 16 | 11 | 11 | 0 | 4 / 0 / 0 / 0 |
| Sonnet 5.5 | pg | 2.93 | 39/246 = 15.9% | 23 | 0 | 16 | 32 | 31 | 0 | 3 / 0 / 0 / 0 |
| Sonnet 5.5 | sql | 3.32 | 19/279 = 6.8% | 0 | 14 | 5 | 17 | 17 | 0 | 3 / 0 / 0 / 0 |
| Sonnet 5.5 | cypher | 2.31 | 12/194 = 6.2% | 0 | 12 | 0 | 12 | 12 | 0 | 3 / 0 / 0 / 0 |
| Sonnet 5.5 | duck | 2.44 | 2/205 = 1.0% | 0 | 0 | 2 | 2 | 2 | 0 | 3 / 0 / 0 / 0 |
| Opus 5.5 | pg | 4.45 | 84/374 = 22.5% | 67 | 0 | 17 | 58 | 55 | 3 | 3 / 0 / 0 / 0 |
| Opus 5.5 | sql | 4.45 | 47/374 = 12.6% | 0 | 29 | 18 | 44 | 32 | 1 | 13 / 0 / 2 / 0 |
| Opus 5.5 | cypher | 2.58 | 0/217 = 0.0% | 0 | 0 | 0 | 0 | 0 | 0 | 3 / 0 / 0 / 0 |
| Opus 5.5 | duck | 2.88 | 4/242 = 1.7% | 0 | 0 | 4 | 4 | 4 | 0 | 3 / 0 / 0 / 0 |

On the pg arm 145 of 252 runs had at least one error call and 138 of those still succeeded: the error text let the agent recover, mostly by one rewritten statement. Of the 153 refusals (0A000) on the pg arm 139 are `ILIKE` (next sections). Syntax errors (42601 or a parse exception) are zero on the pg arm and the largest class on native SQL and Cypher; runtime errors are the largest class on DuckDB.

## Error calls by SQLSTATE (or exception class where the engine has no SQLSTATE), per arm, all models

| arm | SQLSTATE or class | calls | runs |
|---|---|---|---|
| pg | 0A000 | 153 | 125 |
| pg | 42P01 | 44 | 36 |
| pg | 42883 | 5 | 5 |
| pg | 42804 | 3 | 2 |
| pg | 22P02 | 2 | 2 |
| pg | 42703 | 2 | 2 |
| sql | CommandSQLParsingException | 73 | 61 |
| sql | NullPointerException | 16 | 16 |
| sql | UnknownFunctionException | 11 | 11 |
| sql | SchemaException | 2 | 2 |
| sql | DuplicatedKeyException | 2 | 2 |
| cypher | CommandParsingException | 16 | 16 |
| cypher | CommandSemanticException | 2 | 2 |
| duck | ConstraintException | 16 | 15 |
| duck | TransactionException | 4 | 4 |
| duck | CatalogException | 1 | 1 |
| duck | BinderException | 1 | 1 |

## What the pg language refused or failed on (error calls of the pg arm, ranked; I read the error rows)

| construct | SQLSTATE | calls | runs | models (calls) | tasks | reading | shape from a run |
|---|---|---|---|---|---|---|---|
| `ILIKE` (case-insensitive match) | 0A000 | 139 | 112 | Opus 63, Haiku 59, Sonnet 17 | C1, C3, C4, C5, F1, F2, F3, F4, F5, H1, H2, H3, H4, K3, Q1, Q2, Q3, Q4, Q5, R1, R2, R3, R4, R5 | language gap | `p.name ILIKE '%alice%'` |
| a scalar subquery that reads a column of the outer row | 42P01 | 44 | 36 | Opus 17, Sonnet 14, Haiku 13 | C1, C3, F4, H3, H4, K1, R1, R2, R3, R4, R5 | language gap | `, (SELECT count(*) FROM "DESCRIBES" d WHERE d.source_id = f.rid) AS describes_n,` |
| `UPDATE` of `source_id` or `target_id` of an edge table (the engine says: delete and insert the edge) | 0A000 | 12 | 12 | Sonnet 6, Haiku 3, Opus 3 | C5, K3 | language gap, by design | `UPDATE "ABOUT" SET target_id = '#5:6' WHERE id = '#18:0' AND source_id = '#9:0' AND target_id = '#5:` |
| `string_agg` | 42883 | 5 | 5 | Haiku 5 | R1, R2, R4, R5 | language gap | `string_agg(rid // ' ' // id // ':' // name, ', ')` |
| UNION or COALESCE branches of different types (bigint and text) | 42804 | 3 | 2 | Haiku 3 | C3, R3 | model error (PostgreSQL 18 raises the same class) | `SELECT ... id ... UNION ALL SELECT ... name ...` |
| a text record id or edge id cast to bigint | 22P02 | 2 | 2 | Haiku 2 | H4, R2 | model error (PostgreSQL 18 raises the same class) | `MAX(CAST(id AS bigint)) over an edge id` |
| a column the table does not have (`role` on Topic) in a UNION branch | 42703 | 2 | 2 | Sonnet 2 | R1 | model error (PostgreSQL 18 raises the same class) | `select ..., role from "Topic"` |
| the regex operator `!~` | 0A000 | 1 | 1 | Haiku 1 | K2 | language gap | `created !~ '...'` |
| `NOT SIMILAR TO` | 0A000 | 1 | 1 | Opus 1 | K2 | language gap | `created NOT SIMILAR TO '...'` |

209 error calls on the pg arm; 202 of them hit a language gap (the engine refuses or lacks the construct), the rest are errors that PostgreSQL 18 also raises for the same text by its rules (I did not run them on PostgreSQL 18 here). `ILIKE` alone is 139 calls in 112 runs; 107 of those runs succeeded, and the call after a refused `ILIKE` succeeded in 124 of 139 cases (the agent switches to `lower(x) LIKE`, one extra call). The scalar subquery that reads the outer row (42P01) is the one that costs more: it appears in select lists that count or aggregate edge rows per memory, and in one INSERT script that took a value from a subquery.

## Against the phase 3b list (the same head and catalog, one statement per task)

Phase 3b counted generations (one statement script per task and sample); phase 5 counts failed tool calls and the runs that contained them. The counts are not rates of the same thing and are not compared as numbers; only the constructs are.

| construct | phase 3b (generations) | phase 5 (error calls, runs) |
|---|---|---|
| scalar subquery that reads a column of the outer row (42P01) | 12 | 44, 36 |
| `IS DISTINCT FROM` (0A000; PR #75) | 3 | not written in any call (0 statements contain it) |
| `OVER` in the form of the running total (0A000) | 2 | not written in any call (0 statements contain `OVER (`) |
| `VALUES` in one position (0A000) | 1 | none |
| `COPY` (0A000) | 1 | none (0 statements start with it) |
| a `NULL` literal in an INSERT ... SELECT typed as text (42804) | 4 | none |
| `ILIKE` (0A000) | not in the list | 139, 112 |
| `UPDATE` of an edge's `target_id` (0A000, by design) | not in the list | 12, 12 |
| `string_agg` (42883) | not in the list | 5, 5 |
| `!~` and `NOT SIMILAR TO` (0A000) | not in the list | 2, 2 |

Agents with a tool and a loop met a different mix than agents that wrote one statement: the constructs that phase 3b wrote for window and DISTINCT tasks were not needed to finish these tasks, and the one that the list ranked first (the correlated scalar subquery) is still the one that costs a rewrite. `ILIKE` and `string_agg` are new to the list because the agents explore the store with text matches before they write.

## The other arms: what cost them runs

- Native SQL: 16 calls (16 runs, 14 of them Opus) ended in a `NullPointerException` with no message. They are calls of several statements (`BEGIN; LET m = CREATE VERTEX ...; CREATE EDGE ... FROM $m ...`) that the registered tool executed one statement at a time, each as its own command: a `LET` variable does not outlive its command, so `$m` was null in the next statement. 15 of the 16 calls are `CREATE EDGE ... FROM/TO` null for that reason (14 Opus) and 1 is `CONTAINS null`; the engine answers with a bare exception instead of a message (filed upstream as ArcadeData/arcadedb#13401, fix PR #13402). 13 of those runs failed. Of the 12 Opus native SQL failures outside C1, 12 contain such a call; the Opus runs of R1 to R5 are the bulk. In the R1 run I read, the final message said the memory was saved while the vertex was missing. 11 calls hit an unknown function (`substring` 8, `expand` 1, `any` 2). `DELETE VERTEX ...` (32 calls) and `DELETE EDGE ...` (16 calls), the OrientDB style, are syntax errors in this engine; `DELETE FROM Memory WHERE ...` is the form that works. Syntax errors are 73 of the 104 native SQL error calls.
- Cypher: 18 error calls in 252 runs; the largest class (8 calls, all Sonnet) is a `UNION` whose branches return different column names, then single syntax slips. No NullPointerException, no refusal.
- DuckDB: 22 error calls; 16 are the foreign key refusing a delete of a vertex that edges still reference (the agent deletes the edges first on the next call), and a few follow an aborted transaction.

## Cost

| model | arm | measured USD (84 runs) | per task run | estimate A | estimate B | estimate C | measured / A |
|---|---|---|---|---|---|---|---|
| Haiku 5.5 | pg | 0.0957 | 0.0011 | 0.073 | 0.236 | 0.591 | 1.31 |
| Haiku 5.5 | sql | 0.0872 | 0.0010 | 0.064 | 0.214 | 0.567 | 1.36 |
| Haiku 5.5 | cypher | 0.0516 | 0.0006 | 0.063 | 0.214 | 0.566 | 0.82 |
| Haiku 5.5 | duck | 0.0813 | 0.0010 | 0.070 | 0.232 | 0.586 | 1.16 |
| Haiku 5.5 | all | 0.3158 | 0.0009 | 0.270 | 0.896 | 2.310 | 1.17 |
| Sonnet 5.5 | pg | 0.7741 | 0.0092 | 1.308 | 4.435 | 11.397 | 0.59 |
| Sonnet 5.5 | sql | 0.6738 | 0.0080 | 1.174 | 4.083 | 11.016 | 0.57 |
| Sonnet 5.5 | cypher | 0.5485 | 0.0065 | 1.171 | 4.079 | 11.010 | 0.47 |
| Sonnet 5.5 | duck | 0.6086 | 0.0072 | 1.274 | 4.387 | 11.341 | 0.48 |
| Sonnet 5.5 | all | 2.6049 | 0.0078 | 4.927 | 16.984 | 44.764 | 0.53 |
| Opus 5.5 | pg | 2.2135 | 0.0264 | 2.616 | 8.870 | 22.795 | 0.85 |
| Opus 5.5 | sql | 1.9699 | 0.0235 | 2.348 | 8.166 | 22.032 | 0.84 |
| Opus 5.5 | cypher | 1.2792 | 0.0152 | 2.342 | 8.158 | 22.020 | 0.55 |
| Opus 5.5 | duck | 1.6445 | 0.0196 | 2.547 | 8.775 | 22.681 | 0.65 |
| Opus 5.5 | all | 7.1071 | 0.0212 | 9.853 | 33.969 | 89.528 | 0.72 |

Total of the runs 10.0278 USD against an estimate of 15.05 (A), 51.85 (B) and 136.60 (C): the measured cost is 67% of scenario A. The estimate assumed 150 to 1200 output tokens per turn and 1 to 3 times the scripted calls; the agents used 3.34 calls per run on average and short turns.
Opus is 71% of the measured cost (7.1071 USD), Sonnet 26%, Haiku 3%. No cell passed 1.25 times its scenario B estimate (largest ratio 0.41).

## Did Opus run, and why

Yes. The registered stop rule was evaluated on the state before the first Opus run (Haiku and Sonnet complete, the ledger at 2.9296 USD): ALLOW, projected phase total 9.44 USD <= 85.0. Largest measured / estimate B ratio over the eight Haiku and Sonnet cells: 0.41 (limit 1.25). Sonnet's token counts priced at Opus prices: 5.2100 USD, with the 25% margin 6.5125; the phase total projected 9.4420 USD against the 85 USD cap. Opus then cost 7.1071 USD, 136% of the Sonnet-priced projection and 109% of the margined one (Opus used more tokens per run than Sonnet); the phase total stayed far below the cap. `claude-fable-5-2` was never used.

## Canaries, kept apart from the data

The first canary (3 runs, Haiku, pg, task R1, 0.0038 USD) ran on the first wording of R1 and failed the strict state in 3 of 3 runs because the agent stored the sentence with a final full stop; it led to addendum 1. The second canary (3 runs, same cell, after the repair) succeeded in 3 of 3 runs; the ledger entry of the Haiku pg cell holds 87 runs because it includes them (their cost, 0.0050 USD by difference, is not in the table; the cell reran R1 and the table counts those new runs). Neither canary is in `runs.jsonl` or in any number above.

## Limits

- 28 tasks, 3 runs per task, arm and model, one seed and one store of 120 memories. The 3 runs of a task are not independent; the bootstrap over tasks is the interval to trust more, and it is wide.
- The tasks are mine. One of them (C1) is ambiguous (above), and the headline keeps it as registered.
- Prose columns are compared after normalisation (addendum 1); in these runs it changed no outcome.
- The runs went through the real API with the registered request shape; effort medium for every model, adaptive thinking at the model default, one tool call per turn, at most 12 calls per task.
- The arms differ in engine, in catalog text and in language at once. The DuckDB control accepts a supplied record id where the prototype refuses it.
- The registered native SQL arm executed every statement of a multi-statement call as its own command, so ArcadeDB SQL's script form (`LET`, `BEGIN` ... `COMMIT` as one script) could not work in it. That costs runs: 16 runs contain a call that ended in the `NullPointerException` (14 Opus), and 12 of the 12 Opus native SQL runs that failed outside C1 contain one. The registered comparison of pg against native SQL for Opus (81/84 = 96.4% [90.0, 98.8] against 69/84 = 82.1% [72.6, 88.9]) therefore measures a tool that runs statements one by one, not ArcadeDB SQL at its best; the arithmetic 69 + 12 = 81 of 84 is not a result. A labelled post hoc sensitivity arm that runs such a call as one script is pre-registered in addendum 2 and is reported next to the registered cells, never instead of them.
- No latency, throughput or memory claim: phase 5 measures success, steps, errors and cost.
- Head `7e390b4630` only; it lacks fork PR #75. The jar sha256 is above.

## What is NOT claimed

- That the pg language is better or worse than native SQL, Cypher or DuckDB for agents: the intervals overlap in all but one pg comparison (Opus, above native SQL, where native SQL loses runs to an engine exception on a script form), and overlap is reported as not distinguishable, never as equal.
- That Opus, Sonnet and Haiku rank in any order: the cells are close and the intervals overlap; the models are never pooled.
- That the errors are the whole cost of the language: error calls are counted, and the runs that had one mostly succeeded.
- That a language gap listed here is a bug: `UPDATE` of an edge column is refused by design, and the engine's message says what to do instead.
- That the native SQL `NullPointerException` is a property of agents or of ArcadeDB SQL: it comes from the registered tool running the statements of a call separately, and from an engine that answers with an exception instead of a message (filed upstream). The comparison of pg above native SQL for Opus carries that limit.
- That the numbers hold for larger stores, other tasks or another head.

