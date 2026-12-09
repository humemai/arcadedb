# LLM fit test of the `postgresql` language (issue 35)

Does a model write correct statements for the `postgresql` language of the prototype, compared with ArcadeDB native `sql`, Cypher, and DuckDB SQL on the same questions and the same data. The registrations and results of all phases are comments on [issue 35](https://github.com/humemai/arcadedb/issues/35); the texts here are the copies.

## Phases

| phase | what the model does | registration and result | code |
| --- | --- | --- | --- |
| 1 and 2 | one statement for each of 40 read questions, one attempt | tables in `results/phase1/` and `results/phase2/` | `pgarm.py`, `pgengine.py` |
| 3 | one statement for each of 40 write tasks, one attempt | `protocol/phase3-*.md` | `pgarm3.py`, `pgengine3.py` |
| 3b | phase 3 again after engine fixes, with the baseline kept | `protocol/phase3b-*.md` | `pgarm3.py` |
| 4 | the same questions and tasks, with the database's error shown and a retry | `protocol/phase4-*.md` (two addenda) | `pgarm4.py`, `pgengine4.py` |
| 5 | a tool-use agent keeps a long-term memory over one to three sessions, 28 tasks, 3 runs each, four arms | `protocol/phase5-*.md` | `phase5.py`, `phase5_engine.py`, `phase5_store.py`, `phase5_tasks.py` |
| 5, addendum 2 | the `sql_script` arm, a sensitivity arm that runs a multi-statement call as one script | `protocol/phase5-addendum2*.md` | `phase5s.py` |
| 5, addendum 3 | a post hoc re-run of the `pg` arm on a newer head of the prototype | `protocol/phase5-addendum3*.md` | `phase5c.py` |
| 6 | the phase 5 agent on a newer head of the prototype, three arms (`pg`, `sql_script`, `cypher`), Haiku and Sonnet, 28 tasks, 3 runs each; Opus was dropped before any call | `protocol/phase6-prereg.md` (amendments 7.1 to 7.3 are in it) | `phase6.py` |
| 6, `sql_doc` arm | `sql_script` plus a short ArcadeDB SQL cheat sheet in the system prompt, a post hoc sensitivity arm | amendment 7.3 in `protocol/phase6-prereg.md` | `phase6doc.py`, `prompts/p6_arcadedb_sql_cheatsheet.md` |
| 7 | one query per question, no tool and no retry: 108 questions in three tiers, 3 samples each, four arms (`pg`, `sql`, `sql_doc`, `cypher`), Haiku and Sonnet | `protocol/phase7-prereg.md` | `phase7.py`, `phase7_lib.py`, `phase7_run.py`, `phase7_store.py`, `phase7_questions_src.py`, `phase7_refs_*.py`, `questions7.json` |
| 7b | the two `pg` cells of phase 7 again on the head that fixed the 12 refusals of the first run; the other six cells stay | section 14 of `protocol/phase7-prereg.md` | `combine7b.py` |

Each result text says which of its figures are registered and which were added after the fact. A re-run never replaces a registered cell.

## Protocol rules that hold in every phase

- The rules, the questions, the gold statements, the scoring, and the spend cap are written before any model call. The caps and the spend of each phase are in its registration and result.
- Models are called through the Batches API (phases 1 to 4) or a tool-use loop (phase 5). The prompts of phases 1 to 4 are quoted in the registrations; phase 5 prompts are in `prompts/`.
- The API key is read from the environment of one command (`ANTHROPIC_API_KEY`) and never printed, logged, or written. No key and no path of a key file is part of this folder.
- Scoring runs the generated statements on the engine under test and on a reference (DuckDB, or PostgreSQL 18), and compares the result rows or the final state of the store.

## Results

`results/phaseN/` holds the tables (`table.md`, `table.json`), the gold check, the engine record (`head.txt`, `engines.json`), the schema text given to the model (`ddl.sql`), and the generations and scored rows, compressed (`*.jsonl.gz`). `results/phase5/` has the runs of the registered cells, of the `sql_script` arm, and of the re-run. `results/phase6/`, `results/phase7/`, and `results/phase7b/` have the same kinds of files (`engine.json`, `catalogs.json` with the schema text of each arm, the gold check or the reference check, the estimate, the tables, the cost ledger of the phase, and the runs as `*.jsonl.gz`); phase 7 and 7b also keep `gold7.json` (the gold answers on PostgreSQL 18.7) and `refcheck7.json`. The `SHA256SUMS` of phases 6, 7, and 7b were computed from the run files named in them, so `tools/reproduce.py` checks the stored `.gz` files against them. The `SHA256SUMS` files in `results/phase5/` list the uncompressed files that were hashed at run time, so they match `gunzip` output and not the `.gz` files.

## Results of phases 6, 7, and 7b

All figures below are copied by script from the result files named in each heading. A re-run never replaces a registered cell; the void Haiku `pg` cell of phase 6 is kept as `runs6-void-haiku-pg-duplicate-driver.jsonl.gz` and its cost stays in the ledger.

### Phase 6 and its `sql_doc` arm: agent tasks, 28 tasks, 3 runs each (`results/phase6/table6.md`, `results/phase6/table6-doc.md`)

| model | arm | success (Wilson 95%) | calls/run | error rate per call |
|---|---|---|---|---|
| claude-haiku-5-5 | cypher | 81/84 = 96.4% [90.0, 98.8] | 2.85 | 5/239 = 2.1% |
| claude-haiku-5-5 | pg | 79/84 = 94.0% [86.8, 97.4] | 2.90 | 4/244 = 1.6% |
| claude-haiku-5-5 | sql_script | 79/84 = 94.0% [86.8, 97.4] | 4.65 | 32/391 = 8.2% |
| claude-sonnet-5-5 | cypher | 81/84 = 96.4% [90.0, 98.8] | 2.27 | 6/191 = 3.1% |
| claude-sonnet-5-5 | pg | 81/84 = 96.4% [90.0, 98.8] | 2.67 | 19/224 = 8.5% |
| claude-sonnet-5-5 | sql_script | 80/84 = 95.2% [88.4, 98.1] | 3.12 | 21/262 = 8.0% |
| claude-haiku-5-5 | sql_doc | 80/84 = 95.2% [88.4, 98.1] | 3.86 | 18/324 = 5.6% |
| claude-sonnet-5-5 | sql_doc | 81/84 = 96.4% [90.0, 98.8] | 2.98 | 6/250 = 2.4% |

Spend in the phase ledgers (`results/phase6/ledger6.json`, cap 20.0 USD, and `ledger6-doc.json`, cap 3.0 USD): 2.225328 USD and 0.778173 USD.

### Phase 7 and 7b: one query per question, all 108 questions, share correct in one shot (`results/phase7b/table7-combined.md`, full set; each `pg` row ran on engine `f5717f83f3`, the others on `b16ee4ce0a`)

| model | arm | easy | medium | hard | all |
|---|---|---|---|---|---|
| claude-haiku-5-5 | pg (f5717f83f3) | 100% [100, 100] | 98% [93, 100] | 98% [94, 100] | 98% [95, 100] |
| claude-haiku-5-5 | sql (b16ee4ce0a) | 100% [100, 100] | 66% [52, 78] | 43% [31, 57] | 65% [56, 73] |
| claude-haiku-5-5 | sql_doc (b16ee4ce0a) | 100% [100, 100] | 73% [59, 85] | 42% [30, 54] | 67% [58, 75] |
| claude-haiku-5-5 | cypher (b16ee4ce0a) | 100% [100, 100] | 98% [93, 100] | 99% [98, 100] | 99% [96, 100] |
| claude-sonnet-5-5 | pg (f5717f83f3) | 100% [100, 100] | 98% [93, 100] | 98% [94, 100] | 98% [96, 100] |
| claude-sonnet-5-5 | sql (b16ee4ce0a) | 100% [100, 100] | 85% [75, 94] | 46% [33, 60] | 73% [65, 80] |
| claude-sonnet-5-5 | sql_doc (b16ee4ce0a) | 100% [100, 100] | 87% [76, 96] | 48% [34, 61] | 74% [66, 82] |
| claude-sonnet-5-5 | cypher (b16ee4ce0a) | 100% [100, 100] | 98% [93, 100] | 99% [98, 100] | 99% [96, 100] |

Outcome classes of the same rows, in samples (`results/phase7b/table7-combined.md`):

| model | arm | ok | wrong | syntax | runtime | refused 0A000 | timeout | no query |
|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | pg (f5717f83f3) | 318 | 6 | 0 | 0 | 0 | 0 | 0 |
| claude-haiku-5-5 | sql (b16ee4ce0a) | 209 | 53 | 54 | 8 | 0 | 0 | 0 |
| claude-haiku-5-5 | sql_doc (b16ee4ce0a) | 216 | 68 | 36 | 4 | 0 | 0 | 0 |
| claude-haiku-5-5 | cypher (b16ee4ce0a) | 320 | 4 | 0 | 0 | 0 | 0 | 0 |
| claude-sonnet-5-5 | pg (f5717f83f3) | 318 | 4 | 0 | 2 | 0 | 0 | 0 |
| claude-sonnet-5-5 | sql (b16ee4ce0a) | 236 | 47 | 36 | 5 | 0 | 0 | 0 |
| claude-sonnet-5-5 | sql_doc (b16ee4ce0a) | 241 | 43 | 35 | 5 | 0 | 0 | 0 |
| claude-sonnet-5-5 | cypher (b16ee4ce0a) | 320 | 3 | 0 | 1 | 0 | 0 | 0 |

The first run of the `pg` cells on engine `b16ee4ce0a` (`results/phase7/table7.md`) had refusals that the head `f5717f83f3` fixed:

| model | arm | ok | wrong | syntax | runtime | refused 0A000 | timeout | no query |
|---|---|---|---|---|---|---|---|---|
| claude-haiku-5-5 | pg | 313 | 6 | 0 | 0 | 5 | 0 | 0 |
| claude-sonnet-5-5 | pg | 314 | 3 | 0 | 0 | 7 | 0 | 0 |

Spend in the ledgers: phase 7 2.530596 USD (cap 21.0 USD, `results/phase7/ledger7.json`), phase 7b 0.684135 USD (cap 3.0 USD, `results/phase7b/ledger7b.json`).

The shell drivers and build scripts of phases 6, 7, and 7b (`phase6*.sh`, `phase7*.sh`, `phase7b_build_engine.sh`) are copied; they differ from the ones that ran only in the lines that named my home folder (now `$HOME`) and in comments that showed how the key was read from a file (now `ANTHROPIC_API_KEY="<your key>"`). Each driver that calls the API stops with a message when `ANTHROPIC_API_KEY` is unset.

## What is not here

Run directories with logs (the phase 7 `driver.log` too), the base store directories of phases 6, 7, and 7b (the built database files, 1.9 MB each, rebuilt by the code from the seed), the dry-run files and the smoke runs of phases 6 and 7 (the smoke runs are a few calls of Haiku outside the tables; their cost is in the ledgers), the copy `runs6.before-void.jsonl` (the phase 6 run file as it was before the void, the same 93 rows as the void file), `make_prereg7.py` (it wrote the registration text), the build scripts of phases 1 to 5 for my machines, the generators that wrote the registration texts, the cost ledgers of phases 1 to 5, dry-run outputs, the DuckDB reference answers (3 MB, rebuilt by the code), and the vendored question runner of the earlier SQL evidence study. Code that reaches a path outside this folder (`vendor/`, `ldbc_subset`, a data directory) does not run from here; it is kept for reading. The test password in `pgarm4.py` and `refs3.py` is `CHANGE_ME`, the password of a throwaway database.
