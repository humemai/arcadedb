# Pre-registration, phase 5, addendum 2: a post hoc sensitivity arm, `sql_script`

Written 2026-11-25 before any run of this arm. The 12 registered cells (4 arms x 3 models) are the headline and are never replaced by anything here.

## 1. Why

The registered `sql` arm ran every statement of a call that held several statements as its own `sql` command (`seed3.split_statements`, the rule of the arms of phases 3 and later), so ArcadeDB SQL's script form could not work in it: a `LET` variable does not outlive its command and the next statement sees null. 15 of the 16 `NullPointerException` calls of the arm (14 of them Opus) are `CREATE EDGE ... FROM/TO $m` with `$m` null for that reason, and 1 is `CONTAINS null`. The engine answers with an exception that has no message; this is filed upstream (ArcadeData/arcadedb#13401, fix PR #13402). The cost in the registered result: of the 12 Opus native SQL runs that failed outside task C1, 12 contain such a call, and Opus on native SQL is 69/84 = 82.1% [72.6, 88.9] against 81/84 = 96.4% [90.0, 98.8] on pg. The registered comparison therefore measures a tool that executes statements one by one, not ArcadeDB SQL at its best.

## 2. The arm (labelled POST HOC SENSITIVITY)

`sql_script` is the registered `sql` arm with one change in the tool. The 28 tasks, the system prompt, the tool description, the catalog text and the models are the same, byte for byte (`phase5_store.py` equal to the registered hash: True; `phase5_tasks.py` equal to the registered hash: True; `phase5_engine.py` equal to the registered hash: True; `phase5.py` equal to the registered hash: True; `prompts/p5_system.txt` equal to the registered hash: True; `prompts/p5_tool.json` equal to the registered hash: True; `prompts/p5_language.json` equal to the registered hash: True; the system text and tool of the new arm are produced by the registered functions for `sql`, 2409 and 585 characters). The change: a tool call whose text holds several statements (the same splitter as before) runs as ONE script in the `sqlscript` language, the statements joined with semicolons; a call with a single statement runs as one `sql` command exactly as registered. The tool opens a transaction first when none is open, because the engine refuses a script's writes without one ("Transaction not begun", probed); a script's own `BEGIN` and `COMMIT` work inside it. Probed on the engine of the registered head: a script that does not parse runs nothing, and a script that fails at run time is rolled back as a whole, where the registered arm leaves the statements before the failing one committed.

The registered code is untouched: `phase5_store.py` unchanged, `phase5_tasks.py` unchanged, `phase5_engine.py` unchanged, `phase5.py` unchanged, `prompts/p5_system.txt` unchanged, `prompts/p5_tool.json` unchanged, `prompts/p5_language.json` unchanged. New files: `phase5s.py` (the run class, the stub, the guard and the commands), `phase5s.sh`, `phase5s_cells.sh`, `make_prereg5s.py`. Results of this arm go to their own file (`runs-sql-script.jsonl`), never into `runs.jsonl`.

## 3. Scoring and stop rules, fixed before the run

As registered: a run succeeds on the normalised state (addendum 1) plus its answers; the same tables, Wilson intervals, task bootstrap, error classes and cost per task. Per model, three readings are added: `sql_script` against registered `sql` and against registered `pg`, each by the registered reading rule (disjoint Wilson intervals). The models are never pooled. 3 runs per task, 28 tasks, so a cell is 84 runs. Models: `claude-haiku-5-5` and `claude-sonnet-5-5` first; `claude-opus-5-5` only under the registered stop rule applied to this arm (below); never `claude-fable-5-2`. The arm is reported next to the headline with its own intervals and its own label.

## 4. Estimate, caps and the stop rule

The estimate of a cell is the measured cost of the registered `sql` cell of the same model (same tasks, prompts and models, so the best predictor there is). The cap of a cell is 2 times that. The scenario columns come from a dry run of this arm through the real SDK client over a mock transport (the registered scenarios A, B and C), for the record; they are planning numbers, not the estimate of the rule.

| model | registered sql cell, measured USD (= estimate) | cell cap USD | scenario A | scenario B | scenario C |
|---|---|---|---|---|---|
| Haiku 5.5 | 0.0872 | 0.1744 | 0.064 | 0.214 | 0.567 |
| Sonnet 5.5 | 0.6738 | 1.3476 | 1.174 | 4.083 | 11.016 |
| Opus 5.5 | 1.9699 | 3.9398 | 2.348 | 8.166 | 22.032 |

Cap of the whole variant: 6 USD, in `ledger5.json` (`variant_caps`), inside the 85 USD phase cap and the 175 USD working cap of the arm. The three cell caps sum to 5.4618 USD (1.5220 for Haiku and Sonnet). Before every run the guard refuses to start it if the variant spend plus the pessimistic cost of one run would pass the variant cap, if the cell would pass 1.25 times its cap, or if the phase or study cap would be passed. After every cell, `cell-check` stops the chain if the cell is incomplete or more than 25 percent over its estimate. Opus runs only if (1) the Haiku and Sonnet cells are complete, (2) no measured cell cost passes 1.25 times its estimate, and (3) the variant spend plus the Sonnet token counts of this arm priced at Opus prices, with a margin of 25 percent, stay under the variant cap (and the phase and study caps); if any holds not, Opus is dropped and the result says so. The rule is enforced in code (`opus-check`, and the guard of `run`) and tested on synthetic runs.

## 5. Checks made before any run (no model call)

- Gold check: the gold operations of a session, rendered in ArcadeDB SQL and sent as one tool call (a script when the session has several statements: 16 script calls), reach the reference state for 28 of 28 tasks.
- Script probes through the tool path: script with BEGIN, LET, CREATE EDGE FROM $m, COMMIT: as expected (vertex and edge); script with LET and no BEGIN (the tool opens the transaction): as expected (vertex and edge); script whose second statement does not parse: as expected (nothing); script whose second statement breaks the unique id at run time: as expected (nothing).
- Replay of the registered `NullPointerException` calls as scripts: 15 of the 16 are multi-statement calls; 13 of them run without an error as a script; the other 2 fail with a different, ordinary error (2x ERROR (RecordNotFoundException): Record #5:8 not found), a record id that the agent guessed.
- Dry run with the stub model: 27 of 28 scripted runs reach the gold state and answers (the other is task K3 with one statement per call, run out of calls on purpose); script calls in the trace: 17.
- Gates: `compile`, `pyflakes`, `bash -n` on the new files; the registered files are byte for byte the same (section 2).

## 6. Commands

The cells are run with my key in the environment of one command at a time; the scripts are `phase5s_cells.sh` and `phase5s.sh`.

    bash phase5s.sh opus-check          # only on ALLOW:
    bash phase5s.sh table               # the arm next to the registered sql and pg arms

## 7. What is NOT claimed

- That this arm replaces or corrects a registered cell: the headline stays the 12 registered cells, and a reader who wants the registered comparison reads those.
- That it shows ArcadeDB SQL at its best: it changes only how a call with several statements is executed; the prompt, the catalog text and the tasks are the registered ones.
- That a difference between `sql_script` and `sql` is a property of the agents: it is a property of the tool's execution of statements, the engine bug aside.
- Anything from this arm about the pg language beyond the three readings of section 3; the pg arm is not rerun.
- Anything about Opus if the stop rule drops it.
