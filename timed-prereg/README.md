# Registrations and amendments of the timed studies

The rules of the timed studies on [issue 13](https://github.com/humemai/arcadedb/issues/13) were written down before any number existed. These are the texts, as I wrote them before posting, and each one is also a comment on the issue. A rule here changes only by a later amendment, and a run is read by the registration and the amendments that were in force when it started. The results are in [`../timed-runs/`](../timed-runs/), and the table in the [top README](../README.md#timed-runs) maps each run to its report.

## pg13: the three questions about the join and the traversal

Questions: do four TPC-H statements run unchanged, does each answer equal PostgreSQL 18's as a multiset, and does a join that an edge supports cost at most 1.3 times the equivalent Cypher traversal.

| file | what it fixes or changes |
| --- | --- |
| [`pg13/PREREGISTRATION-v1.md`](pg13/PREREGISTRATION-v1.md) | the questions, the statements, the scale, the engine, the repetitions, and the rule that turns numbers into a verdict |
| [`pg13/AMENDMENT-v2.md`](pg13/AMENDMENT-v2.md) | version 2 of the kit: two studies that run the same code on two engines, with the A/A control band |
| [`pg13/AMENDMENT-v3.md`](pg13/AMENDMENT-v3.md) | version 3: pair 1 is timed in long turns, because its A/A control was out of band in version 2 |
| [`pg13/AMENDMENT-head4.md`](pg13/AMENDMENT-head4.md) | a newer engine, `be7a50af9f`, with one file of the kit changed |
| [`pg13/AMENDMENT-head8.md`](pg13/AMENDMENT-head8.md) | pair 1 again on engine `64c15afea0`, with the registered rule unchanged |

## pg14: core tasks, P against S

Question: for the core tasks an agent does on memory records, is the `postgresql` language as fast as ArcadeDB native SQL, with the same reading for memory, CPU time, load, and disk.

| file | what it fixes or changes |
| --- | --- |
| [`pg14/PREREGISTRATION.md`](pg14/PREREGISTRATION.md) | the registration with the memory, CPU, and disk amendments folded in, as one record |
| [`pg14/AMENDMENT-memory.md`](pg14/AMENDMENT-memory.md) | a memory reading, with the band of its control |
| [`pg14/AMENDMENT-disk-cpu.md`](pg14/AMENDMENT-disk-cpu.md) | readings of CPU time, load, and disk |
| [`pg14/AMENDMENT-engine-head5.md`](pg14/AMENDMENT-engine-head5.md) | the engine of `pg14-20261127-head5` |
| [`pg14/AMENDMENT-timing.md`](pg14/AMENDMENT-timing.md) | the turns of t1, t6, t7, and t8, written before the `head6` run; it lengthens four turns and changes nothing else |
| [`pg14/NOTE-head7-rerun.md`](pg14/NOTE-head7-rerun.md) | `head6` is void by the registered rule, so `head7` repeats the same study unchanged under a new name |

## calibration

The laptop runs that set the bands in the memory and the CPU and disk amendments. `mem_calibration.*` and `disk_cpu_calibration.*` hold the measured ratios, and `mem_overhead.*` and `overhead_cpu_disk.json` hold the cost of the reading itself. The scripts import the kit modules (`pg13lib`, `pg14lib`, `backend_*`), which are in [`../timed-kit/`](../timed-kit/), and were run from a study folder, so they are for reading.

## Left out

The kit READMEs and run sheets (copy, queue, and verify steps for my benchmark host), the generators that wrote these texts, the cost estimate in host hours, and the session handoff notes.

## pg15: TPC-H 22, pairs, core tasks, distributions, memory, agent statements (registered, not run)

Written 2026-12-09 before any timed run, for the same prototype on its head. The text is [`pg15/PREREG.md`](pg15/PREREG.md), the claims are in [`pg15/CLAIMS.md`](pg15/CLAIMS.md), the steps in [`pg15/RUN-ORDER.md`](pg15/RUN-ORDER.md), and the per-study parts in [`pg15/prereg-parts/`](pg15/prereg-parts/). The kit is in [`../timed-kit/pg15-20261209/`](../timed-kit/pg15-20261209/). The engine jar and source tree are pinned from the build on the mini (2026-12-10), and the registration with those pins is posted on [#13](https://github.com/humemai/arcadedb/issues/13#issuecomment-7586249327).
