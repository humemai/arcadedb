Laptop rehearsals of 2026-12-09, one repetition at a tiny scale, each run through `~/repos/tae898/humem-ops/scripts/build-slot.sh` (a 4-core slot: the JVM on its first two cores, the PostgreSQL container on its last two, nice 10; never cores 4-11), with the laptop jar of the pinned commit (sha256 in the pins table), PostgreSQL 18.7 and the same wheel. They test the kit, they measure nothing, and none of their figures is a result.

| study | label | rc | gates | what it shows |
| --- | --- | ---: | --- | --- |
| `pg15-tpch22` | `pg15t-smoke` | 3 | 17 of 17 ok | reference, parity and timed chain at scale 0.01: all 22 queries equal to PostgreSQL 18 at that scale; the A/A control `Z/P` is out of band for 14 of 22 queries at 2 rounds and 25 to 100 ms calls (rc 3 is the reader's status for that), memory and join-cap passes ran |
| `pg15-pairs` | `pg13-smoke` | 3 | 22 of 22 ok | pairs 1 to 3 pass their answer and plan gates on this engine, with pair 3 as `count(k.rid)`; A/A out of band at 20 starts and 2 rounds (rc 3) |
| `pg15-core` | `pg14-smoke` | 3 | 30 of 30 ok | nine tasks, four arms; A/A out of band at tiny turns (rc 3). A first attempt ended rc 4 because the JVM saw 4 processors, not 2, on that run (the slot's cores were the same as in the passing run; I did not find the cause, the rerun passed 30 of 30) |
| `pg15-dist` | `pg15d-smoke`, `pg15d-extra` | 0 | 30 of 30 ok | percentiles, peaks, idle footprint, join cap at tiny scale (see the part text) |
| `pg15-agent` | `pg15a-smoke` | 6 | 9 of 9 ok | 60 selected reads and 22 writes at the phase 5 store: parity classes printed; 12 fixed shapes all equal to PostgreSQL 18.7; rc 6 is the finding status (refusals of statements that used `a.id` on edge tables) |

The laptop's scale factor 1 run of the first two TPC-H jobs (reference and parity, no timing) is in `smoke-results/tpch22-sf1-parity.txt`.
