# Amendment: the pg15 claims run as two chains side by side (written 2026-12-10, before claim 2)

Written before any timed claim of this kit has run. Only the rehearsal `pg15-pairs@pg13-smoke` (claim 1, never a result) has run, so no number of this engine on the mini exists. It changes how the claims of `CLAIMS.md` share the mini and one lane-evidence condition. Everything else in `PREREG.md` (pins, studies, statements, data, arms and their order, rounds, gates, A/A bands, decision rules) stays word for word.

## What changes

| item | registered | now |
| --- | --- | --- |
| order | the 17 claims one at a time on `compare1`, nothing else on the host | two chains at the same time, each one claim at a time in the order of `CLAIMS.md`: chain A on `compare1` (P cores 0 and 2), chain B on `compare3` (P cores 8 and 10) |
| chain A | | `pg15-pairs` (claims 2, 3), then `pg15-tpch22` (claims 4 to 7) |
| chain B | | `pg15-core` (claims 8 to 10), then `pg15-dist` (11 to 14), then `pg15-agent` (15 to 17) |
| the rest of the mini | idle | idle: no claim on `solo`, `compare2` or `bulk` while a claim of either chain runs |
| lane evidence | void if the lane mode is not `solo` | void if a job other than the other chain's claim ran on the host during the run; the other chain's job is recorded as the neighbour of each run |

The other lane-evidence conditions stay: foreign CPU on the lane's own two cores at most 0.25 cores, throttled time at most 1 percent of the sampled time, halted by none, all gates ok. Both lanes are P cores with one thread per core and an idle sibling, the same shape as `compare1`. Memory: each claim keeps `memory_gb` 12, 24 GB for the two chains.

## Why

One at a time is about 9.1 hours of the mini with 10 of its 12 P cores idle; two chains take about 4.5 hours. Noise from a neighbour is accepted and measured, not excluded (decided on 2026-12-04). Two chains and not three: on 2026-11-22 three busy compare lanes with bulk work reached 91 C and 33 to 48 s of throttle, which the 1 percent rule would void.

## What it means for the readings

- Inside a claim the arms are interleaved round by round, so a neighbour falls on both arms of each ratio. The A/A controls measure what remains: `Z/C` in `pg15-pairs` (band 0.97 to 1.03) and the Z arm in `pg15-core`, both unchanged.
- The PostgreSQL reference (`*-ref` claims) and the engine (`*-main` claims) run at different times, as they did one at a time. A ratio between them now also carries a different neighbour on each side. No ratio against PostgreSQL has a threshold in the registration, and none gets one; I report the neighbour of each job beside its figures.
- `pg15-dist` measures memory and percentiles in its own repetitions. Its server memory and heap figures are per process and are not changed by a neighbour on other cores. Its percentiles carry the neighbour, which I report with them.
