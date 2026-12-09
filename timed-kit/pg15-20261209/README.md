# pg15 kit (2026-12-09): the `postgresql` language on 22 TPC-H queries, pairs, core tasks, distributions, memory, agent statements

Status: registered, not run. No timed job of this kit has run on the mini, and no file of it was copied there. The only runs are laptop rehearsals at tiny scale (see `smoke-summary.md`), which test the kit and measure nothing. The registration is [`../../timed-prereg/pg15/PREREG.md`](../../timed-prereg/pg15/PREREG.md), the claims and run order are next to it. This is a new measurement of the same prototype on its head, under [issue 13](https://github.com/humemai/arcadedb/issues/13).

## Layout

| path | content |
| --- | --- |
| `study/pg15-tpch22`, `pg15-pairs`, `pg15-core`, `pg15-dist`, `pg15-agent` | the five studies; each folder is self-contained and its `SHA256SUMS` pins every file (the hashes are in the registration) |
| `build/` | recipe for the engine jar of the pinned commit (`build_engine.sh` for the mini, `build_engine_laptop.sh` for the rehearsal), `SOURCES.txt`, `SHA256SUMS` |
| `check_kit_all.py`, `check-result.txt` | the kit's own consistency check and its last output |
| `make_pins.py`, `make_prereg.py` | fill the pins after the build, regenerate the registration |
| `smoke_core_local.sh`, `smoke-results/`, `smoke-summary.md` | laptop rehearsals and the scale factor 1 parity table of the 22 queries (never timed) |

## Not copied

`build/src-head9.tgz` (31 MB) is a `git archive` of the tree of commit `b16ee4ce0a51c6b7fc1a2b948f846af284b55556` on `feat/postgresql-prototype`; regenerate it with `git archive` and check it against `build/SHA256SUMS`.

## Paths

The paths are `$HOME`-relative defaults (the kit has not run, so the pins were regenerated after this change). The rehearsal scripts (`smoke_local.sh`, `sf1_parity_local.sh`, `smoke_core_local.sh`) and the checkers (`check_kit_all.py`, `check_agent.py`, `make_dist.py`) default to `$HOME/build-scratch` and `$HOME/engine-builds-laptop`. They are only defaults: set `PG13_OUT_ROOT`, `PG13_TPCH_DIR` and `PG22_LOCAL_JAR` (or the study's own `*_LOCAL_JAR`) to your own directories. The timed runs use `run_ab.sh` of each study on the mini and do not read those paths. `check_kit_all.py` and `check_agent.py` also read the earlier pg13 head8 and pg14 head6 result folders, whose raw results are not part of this kit (the published runs are in [`../../timed-runs/`](../../timed-runs/)).

`make_prereg.py` reads the layout of the author's working folder (`registered/`, `prereg-parts/`, `CLAIMS.md` beside it), so run it only from a folder with that layout; `PREREG.md` in `timed-prereg/pg15/` is its output.
