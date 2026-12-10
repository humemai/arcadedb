# Amendment to the pg14 registration: the turns of t1, t6, t7 and t8 (written 2026-11-25, before any run of `pg14-20261128-head6`)

I write this before any run of the study it names, so no number of that study exists. It amends the registration (comment 7131964030, with its memory amendment, its CPU and disk amendment, and the engine addendum 7144486500). It lengthens four turns and changes nothing else. The results of head3 and head5 stay as posted, and nothing is pooled with them.

## Why

In head5 the A/A control (`M_Z / M_S`, native SQL against itself, which has to lie between 0.97 and 1.03) was out of band for t1, t6, t7 and t9, and t6, t7 and t9 had missed it in head3 as well. A control that misses says that the instrument is too unsteady for the task, not that an engine differs. I decided the change from the controls only: a script reads the `S` and `Z` turns of head3 and head5, whose native SQL code is the same in both engines, and never the `P` or `C` turns.

| task | passes in a turn now | `M_Z / M_S` head3 | `M_Z / M_S` head5 | `Z/S` of the 10 rounds, smallest to largest | spread of a round (SD of log `Z/S`) | the spread that single-pass noise predicts | slowest pass over the median pass |
| --- | ---: | ---: | ---: | --- | ---: | ---: | ---: |
| t1 | 200 | 1.028 | 1.041 | 0.947 to 1.091 | 0.047 | 0.061 | 12.5 |
| t6 | 20 | 1.088 | 1.123 | 0.793 to 1.217 | 0.108 | 0.095 | 2.5 |
| t7 | 20 | 1.031 | 0.895 | 0.895 to 1.043 | 0.056 | 0.067 | 2.1 |
| t9 | 8 | 0.901 | 0.922 | 0.769 to 1.019 | 0.077 | 0.081 | 1.9 |

For t1, t6 and t7 the spread of the rounds is of the size that the noise of single passes predicts, and `Z` is not consistently on one side, so longer turns should narrow it. t9 is different: `Z` was faster than `S` in 8 of 10 rounds, taking 8.1 percent less time on average (geometric mean of the rounds), and relabeling the passes inside each round gave a mean that far from zero in 0.4 percent of 4,000 draws. That is a consistent difference between the two native SQL arms in t9, which write separate tables. I have not explained it, and more calls would only make it clearer.

## How often a design lands inside the band

To compare designs I built simulated turns from the recorded passes of the same task: windows of 1, 4 or 8 consecutive passes, each divided by the median of its round, dealt in the `S Z Z S` order and set at the level of a recorded round, so that the true ratio is 1. The table gives the share of 4,000 draws in which the registered statistic over 5 rounds lands inside 0.97 to 1.03, the lowest of the three window lengths.

| task | as now | 2 times | 5 times | 10 times | 20 times | chosen |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| t1 | 68 percent | 84 percent | 97 percent | 100 percent | 100 percent | 5 times |
| t6 | 40 percent | 51 percent | 70 percent | 83 percent | 94 percent | 20 times |
| t7 | 55 percent | 71 percent | 88 percent | 97 percent | 100 percent | 10 times |

I take the fewest times on this grid that put each of the three controls inside the band in at least 90 percent of the draws, with the 5 measured rounds as registered. I chose the 90 percent after seeing the table, and I say so. If the three behave independently, all three read in about 88 percent of runs. The designs on the grid that add rounds (7 to 15), with turns as long or shorter, meet the same 90 percent only with more task time (34 to 49 minutes against 28), and they change the statistic of every task.

## What changes

| task | passes in a turn, head5 | passes in a turn, head6 | calls in a turn, head5 | calls in a turn, head6 |
| --- | ---: | ---: | ---: | ---: |
| t1 | 200 | 1,000 | 40,000 | 200,000 |
| t6 | 20 | 400 | 4,000 | 80,000 |
| t7 | 20 | 200 | 4,000 | 40,000 |
| t8 | 20 | 400 | 4,000 | 80,000 |

A pass is 200 calls, as before. t8 follows t6 because it deletes the rows that t6 inserted in the same round. In the kit this is one number in `pg14lib.TASKS` for each of the four tasks, and every other file is byte for byte that of head5. t2, t3, t4, t5 and t9 keep their turns. The one warm-up round and the 5 measured rounds, the order of the arms, the `S Z Z S` block, the statements, the data, the engine, the checks, the bands, the thresholds, the readings and the validity rules stay. The PostgreSQL 18 reference runs a fifth of the passes, as before.

The longer turns also change the state that three tasks meet. t6 now inserts 80,000 rows for each arm in a round, so its table grows from 9,892 to 89,892 rows (13,892 in head5), t7, which runs after it, updates a table of 89,892 rows, and t8 deletes from it. `P` and `S` meet the same states, so their ratio stays a like-for-like comparison, but the times of t6, t7 and t8 are not comparable with those of head3 or head5.

## What is read

t1, t6, t7 and t9 get their latency verdict from this study, by the registered rule, and a task whose control misses is not readable. The latency verdicts of t2, t3, t4, t5 and t8 are those of head5 and stay: the kit runs all nine tasks because it cannot run a subset, and I print their new rows without reading them as verdicts. The memory, CPU and bytes-written readings of head5 stay, since all of them were readable. Those of this study are printed beside them and are not new verdicts.

t9 runs unchanged, which is what the registration asks for a task without a verdict. By the same simulation its control lands inside the band in about 15 percent of draws if the difference between `S` and `Z` persists, and in about 36 percent if it was chance. If it misses again I report t9 as not readable and do not repeat it unchanged. A change of its design would be a separate amendment before another run.

## What is not tested

I checked the new folder with `bash -n`, `compile`, `pyflakes`, the selftest of the kit and its check that the reused files are byte for byte those of pg13. No engine has run the long turns: the rehearsal uses 2 passes a turn, as before, so the timed run is the first to run them. The simulation resamples recorded passes, so it cannot show what length itself does: a table that grows inside a turn, a flush thread that falls behind, or a collector that behaves differently over a longer turn.

## The study

`pg14-20261128-head6`, engine `be7a50af9f` with the same jar as head5 (sha256 `e931d4c09e4dd4b941808373c4766a7e6906600ca8a4c3b5cd5d1d471c741380`), and a folder whose `SHA256SUMS` has sha256 `0c69fd72c032cb6bae69580c9b109f5397a4728ede4db33d11440e46750a39d1`. Three jobs run on `compare1` in this order: the rehearsal, the PostgreSQL 18 reference, and the timed run. By the task times of head5 the timed run takes about 29 minutes (13 in head5) and the whole study about 35 minutes. The timed run writes about 235 GiB to the disk of the host (13 GiB in head5), nearly all of it in t6 and t8.

I claim nothing in this amendment.

