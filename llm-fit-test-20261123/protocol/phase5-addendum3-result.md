POST HOC RE-RUN, phase 5: the pg arm on head `d5cf2af42e`

This is the re-run that addendum 3 pre-registered. It is a post hoc re-run of the pg arm only, on the prototype branch at commit `d5cf2af42e5e1b5e36b5e6ef88e023cd48a08968` (jar sha256 `185d6a9e937efbc67458f1fdfe63a6fef46e8a9a96f7e5dd15ff9c1bcd672db2`), and it does not replace anything: the headline of phase 5 stays the 12 registered cells, which ran on head `7e390b4630`. Same 28 tasks, same system prompt, tool description and catalog text (the new jar produces the same catalog text), same models, 3 runs per task and model, 252 runs in all, scored by the registered rule. I ran Haiku and Sonnet first; `claude-opus-5-5` ran because the registered stop rule applied to this re-run said ALLOW (projected re-run total 2.633 USD <= 8.0). The re-run spent 2.7056 of the 8 USD cap of its own ledger.

## Success per model

| model | pg on `d5cf2af42e` | task bootstrap | registered pg (`7e390b4630`) |
|---|---|---|---|
| Haiku 5.5 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 78/84 = 92.9% [85.3, 96.7] |
| Sonnet 5.5 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81/84 = 96.4% [90.0, 98.8] |
| Opus 5.5 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 81/84 = 96.4% [90.0, 98.8] |

Readings by the registered rule (disjoint Wilson intervals; overlap means not distinguishable, never equal). Each cell: the other arm's successes, then the reading of the re-run against it.

| model | registered pg | `sql_script` | registered Cypher | registered DuckDB |
|---|---|---|---|---|
| Haiku 5.5 | 78/84: overlap | 78/84: overlap | 81/84: overlap | 80/84: overlap |
| Sonnet 5.5 | 81/84: overlap | 80/84: overlap | 81/84: overlap | 81/84: overlap |
| Opus 5.5 | 81/84: overlap | 81/84: overlap | 81/84: overlap | 81/84: overlap |

The success did not move except Haiku 5.5 78 to 81. By the registered rule that move is not distinguishable (Haiku 5.5: 81/84 = 96.4% [90.0, 98.8] against 78/84 = 92.9% [85.3, 96.7]). Against `sql_script`, Cypher and DuckDB every comparison reads overlap. The three models have 9 failed runs in all, and every one of them is task C1 (below).

## Success per family

Successes of the runs of the family (k/n).

| model | arm | remember | recall | correct | forget | consolidate | reason |
|---|---|---|---|---|---|---|---|
| Haiku 5.5 | registered pg | 14/15 | 15/15 | 12/15 | 15/15 | 12/12 | 10/12 |
| Haiku 5.5 | pg on `d5cf2af42e` | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |
| Sonnet 5.5 | registered pg | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |
| Sonnet 5.5 | pg on `d5cf2af42e` | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |
| Opus 5.5 | registered pg | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |
| Opus 5.5 | pg on `d5cf2af42e` | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |

Failed runs of the re-run by task: Haiku 5.5 C1 3; Sonnet 5.5 C1 3; Opus 5.5 C1 3. Task C1 names a memory whose content is stored twice and fails in every registered cell and every `sql_script` run; it fails here too. The same table without C1 (post hoc, as in the registered result):

| model | re-run without C1 | registered pg without C1 |
|---|---|---|
| Haiku 5.5 | 81/81 = 100.0% [95.5, 100.0] | 78/81 = 96.3% [89.7, 98.7] |
| Sonnet 5.5 | 81/81 = 100.0% [95.5, 100.0] | 81/81 = 100.0% [95.5, 100.0] |
| Opus 5.5 | 81/81 = 100.0% [95.5, 100.0] | 81/81 = 100.0% [95.5, 100.0] |

## Error calls before and after

| model | registered pg: error calls / calls | rate | re-run: error calls / calls | rate |
|---|---|---|---|---|
| Haiku 5.5 | 86/361 | 23.8% | 8/241 | 3.3% |
| Sonnet 5.5 | 39/246 | 15.9% | 9/221 | 4.1% |
| Opus 5.5 | 84/374 | 22.5% | 4/288 | 1.4% |
| all three | 209/981 | 21.3% | 21/750 | 2.8% |

The three constructs that the registered head refused, and the other classes, in error calls (registered pg, then the re-run):

| class | Haiku before | Haiku after | Sonnet before | Sonnet after | Opus before | Opus after |
|---|---|---|---|---|---|---|
| ILIKE (0A000) | 59 | 0 | 17 | 0 | 63 | 0 |
| correlated scalar subquery (42P01) | 13 | 0 | 14 | 0 | 17 | 0 |
| string_agg (42883) | 5 | 0 | 0 | 0 | 0 | 0 |
| UPDATE of an edge column (0A000, by design) | 3 | 4 | 6 | 6 | 3 | 3 |
| other | 6 | 4 | 2 | 3 | 1 | 1 |

Over the three models: `ILIKE` 139 to 0, the correlated scalar subquery 44 to 0, `string_agg` 5 to 0. The `UPDATE` of an edge column, which the engine refuses by design, is 12 to 13.

## Calls and cost per task, before and after

| model | arm | calls per run | USD per task run | USD for the 84 runs |
|---|---|---|---|---|
| Haiku 5.5 | registered pg | 4.30 | 0.0011 | 0.0957 |
| Haiku 5.5 | pg on `d5cf2af42e` | 2.87 | 0.0009 | 0.0782 |
| Sonnet 5.5 | registered pg | 2.93 | 0.0092 | 0.7741 |
| Sonnet 5.5 | pg on `d5cf2af42e` | 2.63 | 0.0087 | 0.7298 |
| Opus 5.5 | registered pg | 4.45 | 0.0264 | 2.2135 |
| Opus 5.5 | pg on `d5cf2af42e` | 3.43 | 0.0226 | 1.8975 |

| model | measured USD | estimate USD (the registered pg cell) | ratio | limit |
|---|---|---|---|---|
| Haiku 5.5 | 0.0782 | 0.0957 | 0.82 | 1.25 |
| Sonnet 5.5 | 0.7298 | 0.7741 | 0.94 | 1.25 |
| Opus 5.5 | 1.8975 | 2.2135 | 0.86 | 1.25 |

Every cell was complete and none passed 1.25 times its estimate. Before the Opus cell the stop rule was evaluated on the state at that time: ALLOW; Sonnet's token counts priced as Opus: 1.4597 USD, projected re-run total 2.6326 of 8.0 USD. `claude-fable-5-2` was not used.

## What is still refused or failing on the re-run

21 error calls remain in 750. By SQLSTATE: 0A000 15, 42601 2, 42804 2, 23505 1, 42703 1. The 0A000 refusals by model: Haiku 5.5 5, Sonnet 5.5 6, Opus 5.5 4. Ranked by calls (construct names only):

| construct | SQLSTATE | calls | runs | models (calls) | tasks | reading |
|---|---|---|---|---|---|---|
| `UPDATE` of an edge column (`source_id` or `target_id`) | 0A000 | 13 | 13 | Sonnet 6, Haiku 4, Opus 3 | C5, K3 | by design: the engine's message says to delete the edge and insert it again |
| a syntax error at or near a double quote | 42601 | 2 | 2 | Haiku 2 | F3, R2 | not classified: I did not check it on PostgreSQL 18 |
| `UNION` branches of different types (text and bigint) | 42804 | 2 | 2 | Sonnet 2 | R1 | an error PostgreSQL 18 also raises for such text (not run there) |
| a duplicate `id` in `INSERT` (the unique key) | 23505 | 1 | 1 | Haiku 1 | R2 | an error PostgreSQL 18 also raises for such text (not run there) |
| the aggregate `json_agg` | 0A000 | 1 | 1 | Haiku 1 | R3 | a gap |
| a column the table does not have (`role` on Topic) | 42703 | 1 | 1 | Sonnet 1 | R1 | an error PostgreSQL 18 also raises for such text (not run there) |
| `CREATE` (a temporary table) in the pg language | 0A000 | 1 | 1 | Opus 1 | F4 | by design: DDL belongs to the sql language |

The one construct that agents still hit often is `UPDATE` of an edge column (`source_id` or `target_id`): 13 of the 21 error calls, and the engine refuses it by design. Of the others, one is a gap (`json_agg`, 1 call), one is by design (`CREATE`), and the rest are errors in the text the agents wrote. No `ILIKE`, no correlated subquery and no `string_agg` call failed on this head.

## The head range

`git log 7e390b4630..d5cf2af42e` holds 5 commits: VALUES as a query: FROM (VALUES ...) AS t(a, b), IN (VALUES ...), WITH and a statement of its own (#77) (#84); INSERT ... SELECT: a NULL or string literal in the select list takes the type of the target column (#80) (#83); Correlated scalar and IN subqueries (#82); ILIKE, NOT ILIKE and string_agg (#81); IS DISTINCT FROM and the ROWS UNBOUNDED PRECEDING frame (#75). So the change of head is not only the four gap PRs: it also carries PR #75 (`IS DISTINCT FROM` and a `ROWS UNBOUNDED PRECEDING` window frame). 0 of the 750 calls of the re-run use `IS DISTINCT FROM`, a window frame or `OVER`.

## Limits and what is not claimed

- That this re-run replaces or corrects a registered cell: the headline stays the 12 registered cells on head `7e390b4630`.
- That the change in the number of error calls comes from the four PRs alone: the range holds 5 commits (above), the engine is the only change I made, and 28 tasks with 3 runs per task and one prompt cannot separate the constructs from run to run variation. I read the error calls by class for that.
- Anything about heads other than `d5cf2af42e`, other prompts, other tasks or a larger store.
- That the pg language is complete or that nothing is by design: the table above says which of the remaining refusals are by design.
- That success rose: by the registered rule the intervals overlap for every model; the claim is about error calls and calls per run, which fell.
- Anything about speed: phase 5 measures success, steps, errors and cost.

