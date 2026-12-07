POST HOC SENSITIVITY, phase 5: the `sql_script` arm (a call of several statements runs as one script)

This is the run that addendum 2 pre-registered. It is a post hoc sensitivity arm and it does not replace anything: the headline of phase 5 stays the 12 registered cells (4 arms x 3 models, 84 runs each). `sql_script` is the registered `sql` arm with one change in the tool: a call whose text holds several statements runs as one `sqlscript` script, a single statement still runs as one `sql` command. Same 28 tasks, same prompt and catalog text, same head and jar, 3 runs per task and model, 252 runs in all, scored by the registered rule (the normalised state plus the answers). I ran Haiku and Sonnet first; `claude-opus-5-5` ran because the registered stop rule applied to this arm said ALLOW (below).

## Success per model: `sql_script` against the registered `sql` and `pg` (Wilson 95% over runs; task bootstrap beside it)

| model | `sql_script` | task bootstrap | registered `sql` | registered `pg` | vs `sql` | vs `pg` |
|---|---|---|---|---|---|---|
| Haiku 5.5 | 78/84 = 92.9% [85.3, 96.7] | [82.1, 100.0] | 77/84 = 91.7% [83.8, 95.9] | 78/84 = 92.9% [85.3, 96.7] | overlap | overlap |
| Sonnet 5.5 | 80/84 = 95.2% [88.4, 98.1] | [86.9, 100.0] | 81/84 = 96.4% [90.0, 98.8] | 81/84 = 96.4% [90.0, 98.8] | overlap | overlap |
| Opus 5.5 | 81/84 = 96.4% [90.0, 98.8] | [89.3, 100.0] | 69/84 = 82.1% [72.6, 88.9] | 81/84 = 96.4% [90.0, 98.8] | disjoint | overlap |

Reading by the registered rule (disjoint Wilson intervals; overlap is not distinguishable, never equal). Opus: `sql_script` 81/84 = 96.4% [90.0, 98.8] against registered `sql` 69/84 = 82.1% [72.6, 88.9]: the intervals are disjoint, so the registered gap is gone; against registered `pg` 81/84 = 96.4% [90.0, 98.8]: overlapping, so the rule reads not distinguishable. With scripts, native SQL and pg are not distinguishable for Opus, and the registered gap between pg and native SQL for Opus came from how the registered tool executed calls of several statements. Haiku and Sonnet: Haiku 5.5 `sql_script` 78/84 against registered `sql` 77/84 and `pg` 78/84, both overlapping; Sonnet 5.5 `sql_script` 80/84 against registered `sql` 81/84 and `pg` 81/84, both overlapping. The table shows no change for them by the registered rule.

## Success per family

Successes of the runs of the family (k/n); the registered `sql` and `pg` cells are the registered runs.

| model | arm | remember | recall | correct | forget | consolidate | reason |
|---|---|---|---|---|---|---|---|
| Haiku 5.5 | `sql` | 14/15 | 15/15 | 12/15 | 15/15 | 9/12 | 12/12 |
| Haiku 5.5 | `sql_script` | 15/15 | 15/15 | 12/15 | 15/15 | 9/12 | 12/12 |
| Haiku 5.5 | `pg` | 14/15 | 15/15 | 12/15 | 15/15 | 12/12 | 10/12 |
| Sonnet 5.5 | `sql` | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |
| Sonnet 5.5 | `sql_script` | 15/15 | 15/15 | 12/15 | 14/15 | 12/12 | 12/12 |
| Sonnet 5.5 | `pg` | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |
| Opus 5.5 | `sql` | 4/15 | 15/15 | 11/15 | 15/15 | 12/12 | 12/12 |
| Opus 5.5 | `sql_script` | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |
| Opus 5.5 | `pg` | 15/15 | 15/15 | 12/15 | 15/15 | 12/12 | 12/12 |

For Opus the remember family goes from 4/15 in the registered `sql` to 15/15 in `sql_script`. Failed runs of `sql_script` by task: Haiku 5.5 C1 3, K1 3; Sonnet 5.5 C1 3, F3 1; Opus 5.5 C1 3.

## Error calls by class, registered `sql` against `sql_script`

| class | Haiku `sql` | Haiku `sql_script` | Sonnet `sql` | Sonnet `sql_script` | Opus `sql` | Opus `sql_script` |
|---|---|---|---|---|---|---|
| CommandSQLParsingException | 30 | 26 | 14 | 16 | 29 | 33 |
| UnknownFunctionException | 5 | 6 | 3 | 3 | 3 | 3 |
| NullPointerException | 2 | 0 | 0 | 0 | 14 | 0 |
| SchemaException | 1 | 1 | 0 | 0 | 1 | 1 |
| DuplicatedKeyException | 0 | 1 | 2 | 0 | 0 | 0 |
| error calls | 38 | 34 | 19 | 19 | 47 | 37 |
| all calls | 369 | 366 | 279 | 280 | 374 | 345 |

What changed, per model (class, registered `sql` calls to `sql_script` calls): Haiku 5.5: CommandSQLParsingException 30 to 26, NullPointerException 2 to 0, UnknownFunctionException 5 to 6, DuplicatedKeyException 0 to 1; Sonnet 5.5: CommandSQLParsingException 14 to 16, DuplicatedKeyException 2 to 0; Opus 5.5: NullPointerException 14 to 0, CommandSQLParsingException 29 to 33. `NullPointerException` is 14 to 0 for Opus and 16 to 0 over the three models. Parsing errors stay the largest class in both arms (counts in the table). Of the error calls, those whose error text names `DELETE VERTEX` or `DELETE EDGE` (the OrientDB style, a syntax error in this engine), registered `sql` to `sql_script`: Haiku 5.5 20 to 18, Sonnet 5.5 3 to 3, Opus 5.5 25 to 29. I did not look for a link between the other classes and the execution mode, and I do not claim one.

## Calls and cost, next to the registered arms

| model | arm | calls per run | error rate per call | USD per task run | USD for the 84 runs |
|---|---|---|---|---|---|
| Haiku 5.5 | `sql` | 4.39 | 38/369 = 10.3% | 0.0010 | 0.0872 |
| Haiku 5.5 | `sql_script` | 4.36 | 34/366 = 9.3% | 0.0010 | 0.0837 |
| Haiku 5.5 | `pg` | 4.30 | 86/361 = 23.8% | 0.0011 | 0.0957 |
| Sonnet 5.5 | `sql` | 3.32 | 19/279 = 6.8% | 0.0080 | 0.6738 |
| Sonnet 5.5 | `sql_script` | 3.33 | 19/280 = 6.8% | 0.0080 | 0.6751 |
| Sonnet 5.5 | `pg` | 2.93 | 39/246 = 15.9% | 0.0092 | 0.7741 |
| Opus 5.5 | `sql` | 4.45 | 47/374 = 12.6% | 0.0235 | 1.9699 |
| Opus 5.5 | `sql_script` | 4.11 | 37/345 = 10.7% | 0.0205 | 1.7228 |
| Opus 5.5 | `pg` | 4.45 | 84/374 = 22.5% | 0.0264 | 2.2135 |

Calls of `sql_script` that held more than one statement and ran as a script (by the same statement splitter; the record keeps the first 1500 characters of a call): Haiku 5.5 145, Sonnet 5.5 118, Opus 5.5 108.

## Cell checks and the stop rule

| model | measured USD | estimate USD (the registered `sql` cell) | ratio | limit |
|---|---|---|---|---|
| Haiku 5.5 | 0.0837 | 0.0872 | 0.96 | 1.25 |
| Sonnet 5.5 | 0.6751 | 0.6738 | 1.00 | 1.25 |
| Opus 5.5 | 1.7228 | 1.9699 | 0.87 | 1.25 |

Every cell was complete (84 runs) and none passed 1.25 times its estimate. Before the Opus cell the stop rule (Haiku and Sonnet complete, no cell more than 25 percent over its estimate, the variant spend plus the Sonnet token counts priced as Opus with a 25 percent margin under the variant cap) was evaluated on the state at that time: ALLOW, projected variant total 2.446 USD <= 6.0. Sonnet's token counts priced as Opus: 1.3501 USD. The variant spent 2.4816 of the 6.0 USD variant cap; phase 5 in all spent 12.5184 of 85 USD. `claude-fable-5-2` was not used.

## Task C1, once more

C1 names a memory whose content is stored twice and fails in every registered cell. The same table without C1 (post hoc, as in the registered result):

| model | `sql_script` without C1 | registered `sql` without C1 | registered `pg` without C1 |
|---|---|---|---|
| Haiku 5.5 | 78/81 = 96.3% [89.7, 98.7] | 77/81 = 95.1% [88.0, 98.1] | 78/81 = 96.3% [89.7, 98.7] |
| Sonnet 5.5 | 80/81 = 98.8% [93.3, 99.8] | 81/81 = 100.0% [95.5, 100.0] | 81/81 = 100.0% [95.5, 100.0] |
| Opus 5.5 | 81/81 = 100.0% [95.5, 100.0] | 69/81 = 85.2% [75.9, 91.3] | 81/81 = 100.0% [95.5, 100.0] |

C1 still fails in every `sql_script` run (0 of 9 succeed). Without C1 the reading by the registered rule is: Haiku 5.5, `sql_script` against registered `sql` overlapping and against `pg` overlapping; Sonnet 5.5, `sql_script` against registered `sql` overlapping and against `pg` overlapping; Opus 5.5, `sql_script` against registered `sql` disjoint and against `pg` overlapping.

## What this changes and what it does not

The headline stays the 12 registered cells, and a reader who wants the registered comparison reads those. What changes is how to read one number in it: the registered gap between pg (81/84 = 96.4% [90.0, 98.8]) and native SQL (69/84 = 82.1% [72.6, 88.9]) for Opus came from how the registered tool executed calls of several statements (each statement as its own command, so a `LET` variable did not outlive its command), not from ArcadeDB SQL or from the agent. The evidence: 12 registered Opus `sql` runs failed outside C1 and 12 of those contain a call that ended in the `NullPointerException`; with the call run as a script, Opus has 0 such calls (registered: 14), the remember family goes from 4/15 to 15/15, and the only tasks that Opus still fails in `sql_script` are C1. With the same calls run as scripts, native SQL is 81/84 = 96.4% [90.0, 98.8] for Opus, and the registered rule cannot tell it from pg. For Haiku and Sonnet the table shows overlapping intervals in every comparison, as in the registered result.

## Not claimed

- That this arm replaces or corrects a registered cell.
- That the gap is a property of agents or of Opus: it is a property of how the tool executed the statements of a call (and of an engine that answered with a bare exception, filed upstream).
- That pg is not needed, or that native SQL is as good as pg in general: with 28 tasks, 3 runs per task and one store the intervals overlap, and overlap is not equality.
- Anything about other heads, other prompts or other tasks: one head, one prompt, one seed, 28 tasks, 3 runs per task and model.
- Anything from this arm about Haiku and Sonnet beyond what the table shows.
- That C1 is repaired: it is not, and it fails here too.

