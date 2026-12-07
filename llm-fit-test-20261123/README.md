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

Each result text says which of its figures are registered and which were added after the fact. A re-run never replaces a registered cell.

## Protocol rules that hold in every phase

- The rules, the questions, the gold statements, the scoring, and the spend cap are written before any model call. The caps and the spend of each phase are in its registration and result.
- Models are called through the Batches API (phases 1 to 4) or a tool-use loop (phase 5). The prompts of phases 1 to 4 are quoted in the registrations; phase 5 prompts are in `prompts/`.
- The API key is read from the environment of one command (`ANTHROPIC_API_KEY`) and never printed, logged, or written. No key and no path of a key file is part of this folder.
- Scoring runs the generated statements on the engine under test and on a reference (DuckDB, or PostgreSQL 18), and compares the result rows or the final state of the store.

## Results

`results/phaseN/` holds the tables (`table.md`, `table.json`), the gold check, the engine record (`head.txt`, `engines.json`), the schema text given to the model (`ddl.sql`), and the generations and scored rows, compressed (`*.jsonl.gz`). `results/phase5/` has the runs of the registered cells, of the `sql_script` arm, and of the re-run. The `SHA256SUMS` files in `results/phase5/` list the uncompressed files that were hashed at run time, so they match `gunzip` output and not the `.gz` files.

## What is not here

Run directories with logs, the engine build scripts for my machines, the generators that wrote the registration texts, the cost ledgers, dry-run outputs, the DuckDB reference answers (3 MB, rebuilt by the code), and the vendored question runner of the earlier SQL evidence study. Code that reaches a path outside this folder (`vendor/`, `ldbc_subset`, a data directory) does not run from here; it is kept for reading. The test password in `pgarm4.py` and `refs3.py` is `CHANGE_ME`, the password of a throwaway database.
