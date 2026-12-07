Amendment to the pre-registration of this issue (the comment of 2026-11-23 and the amendment for version 2 of 2026-11-24, both above). I write it on 2026-11-24 and post it before the first run of version 3 starts, so no number of version 3 exists yet. It changes how pair 1 is timed and nothing else. The registration says that a change makes a new study, so this is version 3 of the kit. Runs 1 and 2 and the runs of version 2 stay posted as they are, nothing in them is replaced or rerun, and nothing of version 3 is pooled with them.

## Why

In version 2 the A/A control of pair 1 (`Z/C`, the same Cypher statement timed twice, which has to lie between 0.97 and 1.03) was out of band in all three runs of the head engine, so pair 1 got no verdict there. I ran the head engine three times: the planned run and two reruns, unchanged as the registration says, and the control missed in all three. The control of pairs 2 and 3 was inside the band in all five runs below. The table is read by script from the `verdict.json` of each run (the head runs `head2` and `head3` are the two reruns, on the mini under the study names `pg13-20261125-head2` and `pg13-20261125-head3`).

| Run | Engine commit | p1 `Z/C` | p1 verdict | p2 `Z/C` | p3 `Z/C` |
|---|---|---:|---|---:|---:|
| run 2 (version 1) | `132525868a` | 0.989 | OUTSIDE THE RANGE | 1.000 | 0.999 |
| version 2, base | `3ebb25e786` | 1.007 | OUTSIDE THE RANGE | 1.001 | 1.000 |
| version 2, head (`head`) | `8bac961392` | 0.900 | NOT READABLE | 0.992 | 0.999 |
| version 2, head, rerun (`head2`) | `8bac961392` | 1.197 | NOT READABLE | 1.006 | 0.997 |
| version 2, head, rerun (`head3`) | `8bac961392` | 0.966 | NOT READABLE | 0.996 | 0.999 |

A control that misses its band says that the instrument is too unsteady for the pair, not that an engine differs: the Cypher arm runs the same Cypher code in both engines. So I looked at what the stored per-call times of pair 1 say about the unsteadiness. The scripts and their output are in my notes (`analysis-p1/`), and every number below is computed by them from the raw files.

1. A turn is short. One call of pair 1 takes a median of 32.0 µs (mean 47.6 µs), and the turn of one arm is 200 calls, so a turn of C or Z lasts 9.6 ms of wall time (9.3 to 17.0 ms over the steady rounds). Arm O (the join with the rule off) takes 60 ms a call and 12 s a turn, which is why a round of pair 1 is about 12 s long and almost all of it is arm O.
2. The first call of a turn is slow. The first call after another arm ran takes 5 to 19 times the median call of its own turn (median 8.9 times, 172 to 609 µs), and how slow depends on what ran before. In the 27 steady turns without a disturbance (see point 4), the median Z turn over the median C turn is 0.972 with every call and 0.992 with the first 10 calls of each turn left out. A start-up cost that differs between two turns of 10 ms uses almost the whole band of 3 percent.
3. Rounds 1 and 2 are still warming up. The median C or Z turn has a mean call time of 80.3 µs in round 1, 55.5 µs in round 2, and 47.6, 47.9 and 47.0 µs in rounds 3 to 5 (69 and 17 percent above the steady value in rounds 1 and 2). So two of the five values that the median is taken over are still warm-up values. The median is then the third smallest value, which is the largest of the three steady ones, and one disturbed steady turn is enough to move it to a warm-up value. That is what the numbers of the head runs show: in `head` the median of C comes from round 2 (53.1 µs) and the median of Z from round 3 (47.8 µs), in `head2` both come from round 2 (57.1 and 68.3 µs), and in `head3`, where no turn was disturbed, from round 4 (48.4 µs) and round 3 (46.8 µs), which is the start-up difference of point 2.
4. Some turns are disturbed. Of the 30 steady C and Z turns of the five runs (rounds 3 to 5), 3 have a mean call time more than 15 percent above the median turn: version 2, head, round 4, arm C: 71.1 µs a call, 4.7 ms more than a normal turn, largest single call 1,860 µs; version 2, head, second run, round 3, arm Z: 68.6 µs a call, 4.2 ms more than a normal turn, largest single call 623 µs; version 2, head, second run, round 4, arm C: 84.4 µs a call, 7.4 ms more than a normal turn, largest single call 3,153 µs. A pause or a slow stretch of a few milliseconds is a large share of a turn of 10 ms and a negligible one of a turn of several seconds.
5. The head runs differ from base and run 2 in this. All 3 disturbed turns are in the head runs (3 of 18 steady turns against 0 of 12; Fisher exact p = 0.26, so the count alone does not show it). The paired `Z/C` of the steady rounds without a disturbance averages 0.970 in the head runs (6 rounds) and 0.991 in base and run 2 (6 rounds); an exact permutation test of that difference gives p = 0.022. The order of the arms is the same function of the round number in every run and the Cypher code is the same in both engines, so the order cannot make a difference between the engines. What can is something that the join arm leaves behind for the turn that follows it (memory, caches, garbage collection). Version 2 did not record the collector, so I cannot say which it is. The design below does not depend on the answer: C and Z alternate, so what the join leaves behind reaches both the same way. Version 3 also records the collector's count and time around every turn of pair 1 (no rule reads it), so that the next reader can tell.

How often this goes wrong: when I resample the recorded turns of the current design (200 calls a turn, one warm-up round) and let Z and C come from the same pool, so that there is no difference between them, the registered statistic lands inside the band in 52.4 percent of 20,000 draws. In the real runs 2 of 5 were inside (run 2 (version 1) and version 2, base). So the instrument alone puts the control out of band in 47.6 percent of the draws, and a fourth unchanged rerun would not settle it.

## What changes (pair 1 only)

- A turn of arm J, C or Z in pair 1 is 200 passes over the 200 start persons (40,000 calls) instead of one pass. Arm O keeps one pass, because one pass of it already takes about 12 s and it enters no ratio that has a threshold. The statements, the 200 start persons (the same list, in the same order in every pass), the language of each arm and the call (`db.query` until the result is drained) are as registered. The figure of an arm in a round is still the mean wall time of one call of its turn.
- C and Z are one block instead of two turns: their passes alternate in the order C Z Z C (or Z C C Z), 200 passes of each arm. The block stands where the first of C and Z stands in the registered order of the arms (the rotation and the reversal on odd rounds are unchanged), and that arm opens the block. J and O keep their places. The turns of each round, computed from the registered order:

| Round | Order of the four arms (registered) | Turns of pair 1 in version 3 |
|---|---|---|
| 0 (warm-up) | JCOZ | arm J, then the C/Z block opened by C, then arm O |
| 1 | ZOCJ | the C/Z block opened by Z, then arm O, then arm J |
| 2 | COZJ | the C/Z block opened by C, then arm O, then arm J |
| 3 | JZOC | arm J, then the C/Z block opened by Z, then arm O |
| 4 | OZJC | arm O, then the C/Z block opened by Z, then arm J |
| 5 | CJZO | the C/Z block opened by C, then arm J, then arm O |

- One warm-up round (round 0, never read) and five measured rounds, as registered. A turn is now 40,000 calls long, so round 0 already runs 40,000 calls of each of J, C and Z, which is where the warm-up of point 3 now falls.
- The plan check before every turn of arm J and arm O stays, on the very statement that is timed. The rows of the arms are compared per pass.
- For every turn of pair 1 the raw file keeps the call times, the mean of each pass, the time at which each pass of the C/Z block started, and the garbage collection count and time of the JVM before and after the turn (when the JRE of the wheel has the management module, else the field is empty and the run goes on). The reader prints the calls of one turn and the `Z/C` of each round beside the registered numbers. No rule reads any of these.

## What I tested without an engine

I resampled the recorded call times of the 30 steady C and Z turns of the five runs. Z and C draw from the same pool, so the true ratio is 1 and the table shows how often the registered statistic (the median over five rounds, `Z/C` between 0.97 and 1.03) lands inside the band. A pass is a recorded turn of 200 calls. A pass is disturbed when its mean call time is more than 15 percent above the median turn, and 10.0 percent of the recorded turns are, at the size they were recorded. The disturbances come in windows of `w` passes: 1 is a lone pass, 10 is about 100 ms, 100 is about 1 s. In the interleaved design only the first pass of the block pays the cost of the first call.

| Design | w = 1 | w = 10 | w = 100 |
|---|---:|---:|---:|
| current: 200 calls a turn, one warm-up round (recorded rounds, no windows) | 52.4 percent (0.682 to 1.473) | | |
| separate long turns, 100 passes | 97.0 percent (0.969 to 1.033) | 51.0 percent (0.897 to 1.112) | 98.5 percent (0.996 to 1.005) |
| separate long turns, 200 passes | 99.8 percent (0.978 to 1.022) | 73.8 percent (0.940 to 1.064) | 92.1 percent (0.788 to 1.284) |
| interleaved C/Z block, 100 passes | 96.7 percent (0.967 to 1.032) | 99.3 percent (0.975 to 1.025) | 100.0 percent (0.992 to 1.007) |
| interleaved C/Z block, 200 passes | 99.8 percent (0.977 to 1.022) | 100.0 percent (0.983 to 1.018) | 100.0 percent (0.991 to 1.009) |
| interleaved C/Z block, 400 passes | 100.0 percent (0.984 to 1.015) | 100.0 percent (0.987 to 1.013) | 100.0 percent (0.993 to 1.007) |

Chosen: 200 passes, interleaved. Separate long turns of 200 passes do well when the disturbances are lone passes (99.8 percent inside) and poorly when they last about 100 ms (73.8 percent), which the data cannot exclude: the slow stretch of `head2` in round 3 covers a join turn and the Cypher turn after it, 107 ms from the start of the one to the end of the other. The interleaved block holds in all three cases (99.8 percent inside or more), because a disturbance that lasts a few passes reaches both arms.

What I could not test without an engine: whether the JIT is warm after the 40,000 calls of round 0; whether anything that depends on the length of a turn (garbage collection after 40,000 calls, heap growth) makes `Z/C` wander in a way the short turns could not show; and the real size and length of the disturbances during a long turn. The smoke of each study is the first run of the new code on a real engine and I read its gates before any timed run. Because arm J is warmer after 40,000 calls, the `J/C` of pair 1 may come out lower than in version 2 (4.453 to 5.184 in the five runs above). I read it by the registered rule and do not read it against the version 2 numbers.

## What stays

- The three questions, the statements (the four TPC-H files and their sha256, the three pairs in their text of version 2 and the Cypher texts), the scale, the PostgreSQL 18.6 reference, the host, the lane `compare1`, the class `paired_ab`, the JVM (the JRE of the wheel `arcadedb-jvm==26.11.1.post4`, `-Xmx8g`, two processors), the join memory cap of 256 MiB, the two engine jars of version 2 (base `aea237607d71e982c4c04cef7a68cbe170be5ff85de370421eacaaea7900bbab`, head `7a9e87a383122f277cdf74bbf30d5e9177dfa0b3ba5b3a1984947c2f82673a1a`, under `~/engine-builds/pg13/<commit>/`) and the plan gates of both traversal models.
- Pairs 2 and 3 (3 calls per turn, the arms in the registered order) and the four TPC-H statements, in the code of version 2. They run again, in both studies. By the call times of version 2 a round of pair 1 takes about 25 s instead of 12 s, so the timed run is about 79 s longer.
- The arms J, C, O and Z, the 200 start persons, one warm-up round and 5 measured rounds, the order of the arms for J and O, the comparison of answers as multisets, the validity checks and what the post contains.

## The registered reading, unchanged

For each pair of each study separately, with `M_a` the median over rounds 1 to 5 of the mean call time of arm `a` in that round: the A/A control `M_Z / M_C` has to lie between 0.97 and 1.03, else the pair is not readable. `R = M_J / M_C` at most 1.3 is in the range, above 1.3 and at most 2.0 is reported, not claimed, and above 2.0 is outside the range, reported with its plan. A pair whose answers or plan gate fail is NOT TIMED. A run that is void (an A/A control out of band, a failed gate, a lane halt, or lane evidence that breaks the rules of the registration) reports no figure and is rerun unchanged. A run that is read is final. A pair outside the range is reported with its plan and never dropped, and every comparison whose median ratio is below 0.90 or above 1.10 is listed with the control rows. Neither band is touched.

## What runs

Version 3 reruns both engines, for all pairs and the TPC-H part, as two new studies: `pg13-20261126-base` (the engine before PR #53) and `pg13-20261126-head` (the engine of PR #53), each with its own rehearsal, PostgreSQL 18 reference and timed run (`pg13-smoke`, `pg13-ref`, `pg13-main`), on lane `compare1`, one lane at a time. The base runs first and the head after it. The two folders are generated from one source tree and differ only in `config.env`; the sha256 of their `SHA256SUMS` are `1f116faa5c16f7febcab610c04cf69264403bc616c87ed9c2fc57682b9645465` (base) and `0b0742b155303ba68263b7aed4ae939a62a1ea8a1770513b6b33f39a9ab02dbd` (head). The version 2 figures of pair 1 stay as measured: the base figure (`J/C` 4.823, control 1.007) was read in version 2 and the head figures were not. Both engines are measured again under version 3, and the cross table of `read_cross.py` puts the two studies side by side as before, with the Cypher arm as the control row between them.

I claim no result in this amendment.
