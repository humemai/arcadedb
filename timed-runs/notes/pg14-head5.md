# pg14 head5: results, read 2026-11-25 (UTC run 00:24 to 00:37)

Engine `be7a50af9f` (21 commits after head3's engine), study `pg14-20261127-head5`, lane compare1. Addendum: fork #13 comment 7144486500. Public comment on #13: https://github.com/humemai/arcadedb/issues/13#issuecomment-7148923124. Scripts: `make_head5.py` (checks, numbers, both comments, these notes), `make_draft_v5.py` (private upstream draft). `mini-checks.txt` is the read-only ssh output (sums, jar, smoke gates, folder diff, container events, Worker journal).

## Validity

74 checks, 0 fail (`checks.txt`). Beside the run: only the compare2 comparator smoke b2 and image containers, 00:21 to 00:22 UTC, during the head5 smoke. Nothing beside ref or main (Worker journal and docker events).

## A/A controls and rerun rule

Void in head5: t1 Z/S 1.0408, t6 Z/S 1.1235, t7 Z/S 0.8945, t9 Z/S 0.9216. Within-round label swaps inside the band: t1 12 of 32, t6 0 of 32, t7 8 of 32, t9 16 of 32. Registered rule: the void part is rerun unchanged under a new study name; a read run is final. The head3 comment (7142941154) committed to an amendment for t6, t7, t9 before a third run if they missed again; they missed again (head5 is the second run of that control design, with another engine). So the next step is an amendment (longer turns or another timing design for write tasks; t1 turns are also short now: the t1 block takes 3.17 s against 5.46 s in head3), then a new study name (head6). Nothing queued.

## Study question

Answered for t2, t3, t4, t5, t8 (in range, on this engine). Not answered for t1, t6, t7, t9.

## Remarks

- The addendum lists five PRs; the engine holds 21 commits. The post says so.
- Same cosmetic column overflow in `analysis.txt` for t9; numbers come from `verdict.json`.
- #76 stays open (t1 latency void).

## The public comment

Results of the core-task measurement (pg14) on the new engine, study `pg14-20261127-head5`: `pg14-main` on the mini, lane `compare1`, class `paired_ab`, engine `be7a50af9f` (the addendum above). The tables are built by script from the `verdict.json` and `analysis.txt` of this run and, beside them, of head3.

**Answer first.** By the registered rule five of the nine tasks are in the range of native SQL (t2, t3, t4, t5, and t8: `P/S` at most 1.3), none is outside it, and four have no latency verdict because their A/A control missed its band (t1, t6, t7, and t9). So the question, whether the PostgreSQL language is as fast as native SQL on core tasks, is answered yes for those five tasks on this engine and is not answered for the other four, the point lookup among them. The result of head3 stays final for the engine it measured, and I pool nothing.

**The engine.** `be7a50af9f` is 21 commits ahead of head3's `8bac961392`: the five performance pull requests of the addendum, and the other work merged into the branch in between (window functions, more joins, `INSERT ... ON CONFLICT`, subqueries, the wire part, and more). The main source files that differ are in the `postgresql` language and its grammar, in `GlobalConfiguration`, and in the `postgresw` module; nothing under `sql` or `opencypher` changed. A difference from head3 in the `P` arm therefore belongs to everything between the two commits, and this study does not separate the five changes from each other or from the rest.

**Validity.** `compare1`, `solo`, foreign CPU at most 0.016 cores (limit 0.25), throttled 0 ms of 784.8 s sampled (limit 1 percent), thermal gate 63 C against a limit of 70 C with no wait, governor `powersave` with turbo off, cores 0 and 2, no co-runner. A smoke job of another benchmark on `compare2`, with a few short containers of its images, ran from 00:21 to 00:22 UTC beside the rehearsal only; the Worker journal and the container events show nothing beside the PostgreSQL reference run or the timed run. All 33 gates passed, and the rehearsal passed 30 of 30. The jar has the sha256 of the addendum (`e931d4c09e4d`), and the folder has the `SHA256SUMS` of the addendum (`33e175ca19e2`) and differs from head3's in `config.env` only. The job ended `failed` with status 3, the kit's status for an A/A control out of band; the timed run itself ended with status 0.

**Latency, by the registered rule** (`P` the PostgreSQL language, `S` native SQL, `C` Cypher, `Z` native SQL again as the A/A control; the range is `P/S` at most 1.3, above 1.3 and up to 2.0 is reported and not claimed, above 2.0 is outside the range; the control has to lie between 0.97 and 1.03). The ratios on rows with no verdict are printed as the registration says and are not claims. `P/C` has no threshold.

| task | what | head3 `P/S` | head3 reading | head5 `P/S` | head5 `P/C` | head5 control `Z/S` | head5 reading |
| --- | --- | ---: | --- | ---: | ---: | ---: | --- |
| t1 | point lookup by the indexed key | 5.563 | outside the range | 0.965 | 1.031 | 1.041 | not readable |
| t2 | latest 10 rows of one kind (filter, sort, limit) | 2.058 | outside the range | 0.824 | 0.778 | 1.008 | in the range |
| t3 | count and sum with `GROUP BY`, one table | 1.477 | reported, not claimed | 0.839 | 0.795 | 1.011 | in the range |
| t4 | filtered scan, no index, rows returned | 2.101 | outside the range | 0.841 | 0.795 | 1.002 | in the range |
| t5 | one-hop neighbour list (join through the edge table) | 3.453 | outside the range | 1.164 | 1.531 | 1.016 | in the range |
| t6 | single-row `INSERT`, own transaction | 1.236 | not readable | 1.098 | 1.105 | 1.123 | not readable |
| t7 | `UPDATE` by key, own transaction | 1.447 | not readable | 0.911 | 1.057 | 0.895 | not readable |
| t8 | `DELETE` by key, own transaction | 1.195 | in the range | 0.957 | 0.939 | 1.022 | in the range |
| t9 | batch `INSERT` of 10,000 rows, one transaction | 0.687 | not readable | 0.667 | 0.111 | 0.922 | not readable |

**What moved from head3.** t2, t4, and t5 went from outside the range to in the range, t3 from reported to in the range, and t8 stays in the range. t1 was outside the range in head3 and has no latency verdict now. t6, t7, and t9 had no verdict in head3 and have none again. Against Cypher, among the tasks with a verdict, `P` takes less time than `C` on t2, t3, t4, and t8 and more on t5 (1.531).

**The median call, in µs** (median over five rounds of the mean call time; `R` is PostgreSQL 18 over a socket in another process, a reference and never a claim):

| task | `P` head3 | `P` head5 | `S` head3 | `S` head5 | `C` head5 | `R` head5 (reference) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| t1 | 68.4 | 12.3 | 12.3 | 12.8 | 12.0 | 69.0 |
| t2 | 4,660.8 | 1,864.5 | 2,265.3 | 2,263.2 | 2,396.2 | 1,173.9 |
| t3 | 5,106.4 | 2,708.1 | 3,458.4 | 3,229.0 | 3,407.1 | 1,762.9 |
| t4 | 4,664.1 | 1,847.8 | 2,219.7 | 2,198.1 | 2,323.6 | 1,002.2 |
| t5 | 191.7 | 66.9 | 55.5 | 57.5 | 43.7 | 479.7 |
| t6 | 204.4 | 178.6 | 165.4 | 162.7 | 161.7 | 71.3 |
| t7 | 154.4 | 114.3 | 106.7 | 125.5 | 108.1 | 69.5 |
| t8 | 241.3 | 198.5 | 201.9 | 207.4 | 211.3 | 66.2 |
| t9 | 159,809.5 | 150,266.1 | 232,465.7 | 225,153.9 | 1,349,846.7 | 43,891.6 |

As context only, since the registration has no rule between two studies: the `C` medians, whose code did not change, are 0.996 to 1.037 times those of head3 over the nine tasks, and the `S` medians 0.934 to 1.176 times (the widest is t7). On the point lookup the printed medians are 12.3 µs for `P` and 12.8 µs for `S`, against 68.4 and 12.3 µs in head3, and I claim no latency from them: the control, native SQL against native SQL, is 1.041. Its allocation and CPU readings are separate registered readings with their own controls, and both are in the range (0.686 and 0.944). The plans of `P` are the same text as in head3, and no task with a verdict is outside the range.

**The A/A control of the latency, all nine tasks:**

| task | head3 `M_Z / M_S` | head5 `M_Z / M_S` | head5 rounds, smallest to largest | head5, 0.97 to 1.03 |
| --- | ---: | ---: | --- | --- |
| t1 | 1.028 | 1.041 | 0.947 to 1.091 | OUTSIDE |
| t2 | 0.998 | 1.008 | 0.989 to 1.012 | inside |
| t3 | 1.006 | 1.011 | 0.997 to 1.057 | inside |
| t4 | 1.000 | 1.002 | 0.989 to 1.015 | inside |
| t5 | 0.998 | 1.016 | 0.995 to 1.026 | inside |
| t6 | 1.088 | 1.123 | 0.793 to 1.217 | OUTSIDE |
| t7 | 1.031 | 0.895 | 0.895 to 1.023 | OUTSIDE |
| t8 | 1.029 | 1.022 | 0.912 to 1.144 | inside |
| t9 | 0.901 | 0.922 | 0.860 to 1.003 | OUTSIDE |

**What happens to t1, t6, t7, and t9.** The registration says that a run with a control out of band reports no figure for the void part and is rerun unchanged under a new study name. Under head3 I wrote that if the control of t6, t7 and t9 missed again I would change the design of those tasks by an amendment before a third run and not repeat it unchanged. They missed again, and t1 missed for the first time. So the next step is that amendment, posted before any run, under a new study name, and I will say there whether it covers t1 as well. I have queued nothing, and the five tasks with a reading keep it. I also wrote under head3 that the engine would stay unchanged until the rerun of its void tasks was done; I did not do it that way, the engine changed first, as the addendum says, and those tasks were not rerun on head3's engine. As a rough diagnostic, swapping the `S` and `Z` labels inside each round (32 ways) puts the control inside the band in 12 of 32 swaps for t1, 0 of 32 for t6, 8 of 32 for t7 and 16 of 32 for t9.

**Memory, the second reading** (bytes the calling thread allocated per call, median over five rounds; control 0.90 to 1.10, all nine 1.000; the latency thresholds). Other threads allocate at most 3.6 percent of a call in any arm (limit 10). Eight tasks are in the range and t3 is reported and not claimed.

| task | head3 `A_P/A_S` | head5 `A_P/A_S` | head5 `A_P` bytes | head5 `A_S` bytes | head5 reading |
| --- | ---: | ---: | ---: | ---: | --- |
| t1 | 6.281 | 0.686 | 7,428 | 10,828 | in the range |
| t2 | 1.679 | 0.968 | 2,943,999 | 3,039,827 | in the range |
| t3 | 2.299 | 1.454 | 3,972,062 | 2,731,524 | reported, not claimed |
| t4 | 1.686 | 0.973 | 2,941,650 | 3,023,891 | in the range |
| t5 | 3.224 | 1.278 | 77,521 | 60,662 | in the range |
| t6 | 1.106 | 1.020 | 427,648 | 419,142 | in the range |
| t7 | 1.318 | 0.989 | 133,387 | 134,829 | in the range |
| t8 | 1.091 | 1.000 | 489,692 | 489,613 | in the range |
| t9 | 0.739 | 0.738 | 116,545,679 | 157,831,897 | in the range |

**CPU time, the third reading** (microseconds of CPU the calling thread used per call, the null pair subtracted; control 0.90 to 1.10; off-thread limit 50 percent, not reached by any task). All nine are in the range.

| task | head3 `X_P/X_S` | head5 `X_P/X_S` | head5 `X_P` µs | head5 `X_S` µs | control | head5 reading |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| t1 | 5.396 | 0.944 | 11.4 | 12.1 | 1.000 | in the range |
| t2 | 2.100 | 0.829 | 1,770.8 | 2,136.0 | 1.003 | in the range |
| t3 | 1.446 | 0.811 | 2,551.3 | 3,146.5 | 1.003 | in the range |
| t4 | 2.118 | 0.839 | 1,755.7 | 2,093.0 | 1.004 | in the range |
| t5 | 3.444 | 1.146 | 62.6 | 54.6 | 1.001 | in the range |
| t6 | 1.286 | 1.096 | 164.8 | 150.3 | 1.035 | in the range |
| t7 | 1.471 | 0.915 | 105.1 | 114.9 | 0.981 | in the range |
| t8 | 1.229 | 0.953 | 183.7 | 192.9 | 0.988 | in the range |
| t9 | 0.721 | 0.697 | 136,375.4 | 195,531.5 | 1.009 | in the range |

**Bytes written, t6 to t9** (`wchar` of the process per call, after the flush of each turn; control 0.97 to 1.03, and 0.70 to 1.30 for t9). `read_bytes` is 0 in every block.

| task | `W_P` bytes | `W_S` bytes | `W_P/W_S` | control | reading |
| --- | ---: | ---: | ---: | ---: | --- |
| t6 | 368,273 | 368,273 | 1.000 | 1.000 | in the range |
| t7 | 73,035 | 73,010 | 1.000 | 1.001 | in the range |
| t8 | 413,767 | 413,439 | 1.001 | 1.002 | in the range |
| t9 | 3,154,138 | 3,535,771 | 0.892 | 0.788 | in the range |

**Whole-process figures per task block** (the arms of a block share the process, so they do not separate `P` from `S`, and no rule reads them). Across the write tasks of a round the database folder grew by 9.8 to 78.7 MiB on disk although the rows that t6 and t9 add are deleted again.

| task block | peak resident set MiB | heap after a collection MiB | cores busy | database folder MiB, start and end |
| --- | ---: | ---: | ---: | ---: |
| t1 | 3,673 | 98 | 1.07 | 72.4, 67.5 |
| t2 | 783 | 98 | 1.10 | 67.5, 67.5 |
| t3 | 805 | 98 | 1.02 | 67.5, 67.5 |
| t4 | 929 | 98 | 1.01 | 67.5, 54.1 |
| t5 | 925 | 99 | 1.01 | 54.1, 54.1 |
| t6 | 982 | 99 | 1.25 | 54.1, 162.4 |
| t7 | 1,058 | 99 | 1.13 | 162.4, 142.9 |
| t8 | 987 | 98 | 1.22 | 142.9, 683.6 |
| t9 | 2,713 | 107 | 1.19 | 683.6, 72.4 |

The pg14 kit has no TPC-H statements, so this run gives no TPC-H reading for this engine; the last one is pg13 version 3 on `8bac961392`, above. Not shown: tail latency, concurrent clients, a cold cache, a network hop, other data sizes. The figure is the mean wall time of one call per round, in one JVM on one host. What is left for the per-call work I note on #76.

