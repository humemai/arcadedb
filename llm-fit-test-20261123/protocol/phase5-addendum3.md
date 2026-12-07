# Pre-registration, phase 5, addendum 3: a post hoc re-run of the pg arm on a newer head

Written 2026-11-25 before any run of this arm. The 12 registered cells and the `sql_script` arm stay as they are; this re-run is reported next to them, labelled POST HOC, and never replaces them.

## 1. Why

In the registered result the pg arm had 209 error calls in 981: ILIKE (0A000) 139, correlated scalar subquery (42P01) 44, UPDATE of an edge column (0A000, by design) 12, string_agg (42883) 5, other (42804) 3, other (0A000) 2, other (22P02) 2, other (42703) 2. Fork PRs #81 to #84 (ILIKE and NOT ILIKE with ESCAPE, `string_agg`, correlated scalar and IN subqueries, NULL typing in `INSERT ... SELECT`, `VALUES` as a query) are merged into the prototype branch, head `d5cf2af42e5e1b5e36b5e6ef88e023cd48a08968` ("VALUES as a query: FROM (VALUES ...) AS t(a, b), IN (VALUES ...), WITH and a statement of its own (#77) (#84)"). The question of this re-run: do the same agents, tasks and prompts do better on the pg arm when those constructs work? It is the pg arm only.

## 2. The re-run (labelled POST HOC)

Same 28 tasks, same system prompt, same tool description, same catalog text, same models (`claude-haiku-5-5` and `claude-sonnet-5-5` first, `claude-opus-5-5` only under the registered stop rule applied to this re-run, never `claude-fable-5-2`), 3 runs per task and model, so 84 runs per model, scored by the registered rule (the normalised state plus the answers). The only change is the engine: a jar built from exactly commit `d5cf2af42e5e1b5e36b5e6ef88e023cd48a08968` (commit date 2026-11-25 02:15:15 +0900), engine jar sha256 `185d6a9e937efbc67458f1fdfe63a6fef46e8a9a96f7e5dd15ff9c1bcd672db2`, ArcadeDB `26.12.1-SNAPSHOT (build d5cf2af42e5e/1795540651582/UNKNOWN_BRANCH)`.

The prompt and catalog text are not changed. I read them for any statement that these constructs are unsupported: none of the system prompt, the tool description, the language text and the four catalog texts mentions `ILIKE`, subqueries or `string_agg`. The pg catalog text produced by the new jar is identical to the registered one, and so are the sql, cypher and duck texts: all identical. Registered files unchanged by hash: `phase5_store.py` yes, `phase5_tasks.py` yes, `phase5_engine.py` yes, `phase5.py` yes, `prompts/p5_system.txt` yes, `prompts/p5_tool.json` yes, `prompts/p5_language.json` yes.

New files: `phase5c.py` (probes, the estimate, the guard and the commands; it reuses the registered loop and ledger code), `phase5c.sh`, `phase5c_cells.sh`, `phase5c_build_engine.sh` (the jar build of one exact commit), `make_prereg5c.py`. The re-run has its own run directory (base store, catalog and engine record of the new jar), its own runs file (`runs-pg-d5cf2af42e.jsonl`) and its own ledger (`ledger5c.json`); `ledger5.json` is not touched.

## 3. Readings, fixed before the run

Per model: success with the Wilson 95 percent interval and the task bootstrap; the re-run against the registered pg arm and against the `sql_script` arm by the registered rule (disjoint Wilson intervals; overlap is not distinguishable, never equal); error calls per class before and after, with the classes named: `ILIKE` (0A000), correlated scalar subquery (42P01), `string_agg` (42883), `UPDATE` of an edge column (0A000, by design), and the others by SQLSTATE; calls per run and the error rate per call; cost per task; the same table without task C1 (post hoc, as in the registered result). The models are never pooled. The headline stays the 12 registered cells.

## 4. Estimate, caps and the stop rule

The estimate of a cell is the measured cost of the registered pg cell of the same model; the cap of a cell is 2 times that. Scenario columns (A, B, C of the registered estimate, from a dry run of this arm) are for the record.

| model | registered pg cell, measured USD (= estimate) | cell cap USD | scenario A | scenario B | scenario C |
|---|---|---|---|---|---|
| Haiku 5.5 | 0.0957 | 0.1914 | 0.073 | 0.236 | 0.591 |
| Sonnet 5.5 | 0.7741 | 1.5481 | 1.308 | 4.435 | 11.397 |
| Opus 5.5 | 2.2135 | 4.4269 | 2.616 | 8.870 | 22.795 |

Cap of the whole re-run: 8 USD in its own ledger file; the three cell caps sum to 6.1664 USD. Before every run the guard refuses to start it if the re-run spend plus the pessimistic cost of one run would pass the re-run cap, if the cell would pass 1.25 times its cap, or if the study cap (175 USD, counting phases 1 to 4 and everything phase 5 spent) would be passed. After every cell, `cell-check` stops the chain if the cell is incomplete or more than 25 percent over its estimate. Opus runs only if (1) the Haiku and Sonnet cells are complete, (2) no measured cell cost passes 1.25 times its estimate, and (3) the re-run spend plus the Sonnet token counts priced at Opus prices, with a margin of 25 percent, stay under the re-run cap (and the study cap); if any holds not, Opus is dropped and the result says so.

## 5. Checks made before any run (no model call)

- Gold check on the new jar, registered code: pg 28 of 28, sql 28 of 28, cypher 28 of 28, duck 28 of 28 tasks reproduce the reference state.
- Probes of constructs that the registered head refused (the same statement text on both heads, with a reference result computed by a join or `lower(x) LIKE` for each):

| construct | registered head 7e390b4630 | head d5cf2af42e |
|---|---|---|
| ILIKE | refused 0A000 | ok |
| NOT ILIKE with ESCAPE | refused 0A000 | ok |
| string_agg | refused 42883 | ok |
| string_agg in a correlated scalar subquery | refused 42P01 | ok |
| correlated scalar subquery (count) | refused 42P01 | ok |
| correlated IN subquery | refused 42P01 | ok |
| NULL typing in INSERT ... SELECT | refused 42804 | ok |
| VALUES as a query | refused 0A000 | ok |

- Catalog text and prompts: identical to the registered ones (section 2).
- Dry run with the stub model on the registered harness: 27 of 28 scripted pg runs reach the gold state and answers (the other is K3 with one statement per call, run out of calls on purpose); 1 scripted run succeeds only after the normalisation of addendum 1.
- Gates: `compile`, `pyflakes` and `bash -n` on the new files. The guard, the stop rule on synthetic runs and a dry run of `run` were tested.
- The fork's parity corpus (`PgParityIT`, workflow `pg-parity-tests.yml`) is not run here: it is not one command: its harness runs the corpus on the engine and on a PostgreSQL 18 started through Testcontainers, after an install of the e2e modules, in the fork's workflow; I did not run it on the laptop, which runs one heavy job at a time.

## 6. Commands

I run the cells with my key in the environment of one command at a time; the scripts are `phase5c_cells.sh` and `phase5c.sh`.

    bash phase5c.sh opus-check          # only on ALLOW:
    bash phase5c.sh table               # the re-run next to the registered pg arm and sql_script

## 7. What is NOT claimed

- That this re-run replaces or corrects a registered cell: the headline stays the 12 registered cells.
- That a change in success is caused by the new constructs alone: the engine is the only change, but three runs per task, 28 tasks and one prompt cannot separate the constructs from run to run variation; I read the error calls by class for that.
- Anything about heads other than `d5cf2af42e`, other prompts or other tasks.
- That the pg language is complete: the probes cover only the constructs listed.
- Anything about Opus if the stop rule drops it.
