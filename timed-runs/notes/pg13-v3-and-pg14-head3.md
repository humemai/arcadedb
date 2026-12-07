# pg13 version 3 (base2, head2) and pg14 (head3): results, read 2026-11-25

The public comments are on fork #13 (nothing went to ArcadeData): pg13 https://github.com/humemai/arcadedb/issues/13#issuecomment-7142938487 and pg14 https://github.com/humemai/arcadedb/issues/13#issuecomment-7142941154. Posted bodies equal `pg13_v3_comment.md` and `pg14_comment.md` here.

Scripts (read-only on the result folders): `make_results.py` (checks, numbers, both comments), `make_notes.py` (this file). Result folders are the rsync of the mini folders without `arm/` (the JRE and wheel copy, not evidence). `mini-checks.txt` is the read-only ssh output (sha256sum -c of the three study folders, SHA256SUMS hashes, smoke gates, jar hashes). `cross.txt` is `read_cross.py` of the kit on base2 and head2.

## Validity

`checks.txt`: 139 checks pass, 0 fail. Each study passes the registered lane rules (solo, foreign CPU at most 0.25, throttle at most 1 percent of sampled time), the thermal gate (no wait), governor powersave with turbo off, cores 0 and 2, no co-runner. The Worker journal (19:14 to 19:47 UTC) shows only the three `compare1` jobs one after the other; the only other unit was `mini-wear-sample` every 5 minutes. compare2 and compare3 ran nothing. Engine jars equal the pins (sha256 and build number), the three folders pass `sha256sum -c` and have the SHA256SUMS hash that the amendments posted. All gates ok: 22 of 22 (base2), 22 of 22 (head2), 33 of 33 (pg14).

## What rc=3 is

`run_ab.sh` header of pg14: exit status 0 read, 2 usage or missing input, 3 an A/A control out of band, 4 a gate failed, 5 not confined to one compare lane, 6 an answer differed or a statement failed (a finding, the run is complete), 124 time limit. `read_results14.py` sets `rc = max(rc, 3)` for every task that is NOT READABLE; `run_ab.sh` ends with `exit $rrc` after the study itself ended with `study_rc 0` (in `env.txt`). So the Worker's `failed rc=3` for `pg14-20261127-head3@pg14-main` is the three tasks t6, t7, t9, nothing else (gates 33 of 33, answers equal, lane clean).

The Worker marks any nonzero rc as `failed`, so a complete run with some unreadable tasks looks the same as a crash (rc 1, 124). Same for: every smoke (rc=3, the controls of a tiny load are out of band by design), the three pg13 version 2 head runs (rc=3 for p1), and the two first pg13 version 3 smokes (rc=1, real: container name clash). A humem-ops issue (not filed) could ask for: kit exit codes 3 and 6 recorded as `done` with the code in the note, or a sidecar status file that the Worker reads, so that `failed` keeps meaning "the run did not complete". Not a bug of the kit: the registration uses the failed job id as the reason for a new study name.

## What the registration says about t6, t7, t9

Control `M_Z / M_S` (band 0.97 to 1.03): t6 1.0877, t7 1.0311, t9 0.9007. Text of the registration: the task "is not readable and gets no verdict, and its numbers are still printed"; "A run that is void (an A/A control out of band, ...) reports no figure for the void part and is rerun unchanged under a new study name. A run that is read is final". So a rerun is allowed with no amendment; a changed design needs an amendment (a change makes a new study). The memory, CPU and bytes-written readings of t6, t7, t9 are readable: their controls are inside their own bands and those readings need only P, S, Z in every round, equal rows and the checks passed (amendment text), not the latency control.

Rerun, minimal: the unchanged folder `study/pg14-head3` copied under a new name, `pg14-20261127-head4` (study name is not in the files, so SHA256SUMS stays `845f802ff37e...`, which proves unchanged). Jobs: `pg14-20261127-head4@pg14-ref` then `@pg14-main` (about 20 minutes on compare1; a smoke is optional, the bytes ran once). The kit cannot run a subset (tasks are fixed in `pg14lib.TASKS`), and t8 must run with t6 (it deletes what t6 inserted), so the whole study reruns; the six readings of head3 stay final and the rerun's figures for them are a repeat, reported beside. Odds (swap Z and S labels inside each round, 32 ways, share inside the band): t6 0 of 32, t7 24 of 32, t9 14 of 32 (t8 18 of 32, t1 24 of 32 passed). t6 will most likely miss again: the five S turns run from 162.5 to 184.0 us. If it misses, an amendment for the write tasks (longer turns, as pg13 version 3 did for pair 1) before a third run.

## Readings

pg13 version 3, head2: p1 J/C 4.173 (control 1.000) outside the range, p2 1.046 (0.999) in the range, p3 1.120 (1.001) in the range. base2: p1 3.993 (0.992), p2 2.377 (1.001), p3 1.222 (1.000). Question 3 is not met: p1 is outside the range on both engines, p2 and p3 are in the range on head2, on base2 only p3 is. Only the engine differs between base2 and head2 (the two folders differ in `config.env` only; the kit README says the same).

pg14: see the comment below (tables). Headline: t1 point lookup P 68.4 us, S 12.3 us, P/S 5.563, outside the range.

## Kit and harness remarks (no edit made, nothing posted changed)

- `analysis.txt` of pg14: fixed-width columns overflow for the big t9 numbers (`209,391.61,340,833.9` is two numbers, M_Z and M_C; the memory table `158,071,7541,157,357,186` likewise). `verdict.json` is correct; every number here comes from it. Fix the widths in `read_results14.py` with the next kit change (a change moves SHA256SUMS, so a new study).
- t1 and t8 pass their control by the registered statistic while the per-round control runs 0.949 to 1.077 (t1) and 0.895 to 1.185 (t8): the verdict of t8 (1.195, in the range, threshold 1.3) is weaker than its label. Stated in the post.
- The pg13 parity corpus of #2 with its expected-failures list (a line of "what the report contains") was not produced: Actions is off in the fork. Stated in the post. Version 2 results post did not have it either.
- The pg13 first smokes `...-base` and `...-head` failed rc=1 (same-second start, container name clash, from the session notes and the journal); the post says so in one sentence. The cause is from the session state note, the journal shows only rc=1 for both started in the same second.
- The #76 hypothesis (per-call parse/bind/plan) fits t1 (+56 us) and t5 (+136 us); the scans t2 and t4 show +2.4 ms in both, about the same, which a fixed per-call cost does not explain; said in the post as an observation, no cause. The latest-N task (t2) is a scan of 9,892 rows in both languages (city has no index), so #76's phrase "single-row tasks (... the latest N rows)" does not hold for t2.

## Unsure about

- Whether the rerun should rerun everything (needs no amendment; reruns six read tasks) or only t6 to t9 (needs a kit change and an amendment). I wrote the post so that the six readings stay final.
- The odds are five pairs of turns per task, a rough guide.
- "no other job on the host": from the Worker journal and the user systemd journal; a non-systemd process (an ssh session) would show only in the foreign CPU on cores 0 and 2 (at most 0.025).

## The two public comments as posted

### pg13

Results of version 3 of the kit (the amendment of 2026-11-24 above): the base engine `3ebb25e786` (before PR #53) and the head engine `8bac961392` (PR #53), each timed once with pair 1 in long turns, on the same lane, one after the other. The tables are built by script from the `verdict.json` and `analysis.txt` of each run.

The amendment names the studies `pg13-20261126-base` and `pg13-20261126-head`. Their first rehearsals failed (both started in the same second and the PostgreSQL container names clashed), and a failed job id cannot be used again, so the runs are `pg13-20261126-base2` and `pg13-20261126-head2`. The two folders have the `SHA256SUMS` sha256 that the amendment names (`1f116faa5c16` and `0b0742b15530`, checked again after the runs), the rehearsals of both passed 22 of 22 gates, and the PostgreSQL 18 reference of each ran before its timed run.

**Validity of each main run.** Both runs are on `compare1`, class `paired_ab`, and the Worker started no other job on the mini while they ran (the only other unit was the temperature sampler that runs every five minutes). Both jars have the sha256 of the amendment. The run is void if any line below breaks its rule, and none does.

| check | base2 | head2 | rule |
| --- | --- | --- | --- |
| lane mode | solo | solo | `solo` |
| foreign CPU on the two cores, largest | 0.010 | 0.015 | at most 0.25 |
| throttled time | 0 ms of 482.7 s | 0 ms of 482.9 s | at most 1 percent |
| thermal gate (package temperature, limit) | 63 C, 70 C | 58 C, 70 C | below the limit, no wait |
| governor, turbo | powersave, off | powersave, off | the qualified lane |
| cores, other jobs on the host | 0 and 2, none | 0 and 2, none | the lane's two cores |
| gates | 22 of 22 ok | 22 of 22 ok | all ok |

**Reading by the registered rule.** `J/C` is the join with the traversal rule on against Cypher, the control `Z/C` is Cypher against itself and has to lie between 0.97 and 1.03, and the range is `J/C` at most 1.3 (above 1.3 and up to 2.0 is reported and not claimed, above 2.0 is outside the range). All six controls are inside the band, so all six pairs are readable, pair 1 included. The five per-round controls of pair 1 run from 0.982 to 1.006 on base2 and from 0.977 to 1.033 on head2 (a diagnostic; the rule reads the medians).

| pair | base2 `J/C` (`Z/C`) | base2 reading | head2 `J/C` (`Z/C`) | head2 reading |
| --- | ---: | --- | ---: | --- |
| p1 | 3.993 (0.992) | outside the range | 4.173 (1.000) | outside the range |
| p2 | 2.377 (1.001) | outside the range | 1.046 (0.999) | in the range |
| p3 | 1.222 (1.000) | in the range | 1.120 (1.001) | in the range |

**Question 3 (does a join that an edge supports cost about what the Cypher traversal costs, at most 1.3 on all three pairs): not met.** On the head engine two of the three pairs are in the range, pairs 2 and 3 (1.046 and 1.120). Pair 1 is outside it (4.173), and it has a reading now: its control is inside the band, where on the head engine in version 2 it was not. The registration does not pool the pairs, so I make no single figure of the three.

**What changed between the two studies.** Only the engine: the two study folders differ in `config.env` and nowhere else, and the head jar is PR #53 (two commits on the base commit: the traversal rule walks only from a bound start). The Cypher arm has the same code in both engines and its medians differ by 0.975, 0.958 and 0.968 (head2 over base2, pairs 1 to 3), all inside 0.90 to 1.10, so the effect rows can be read.

| pair | arm | base2 ms | head2 ms | head2 / base2 |
| --- | --- | ---: | ---: | ---: |
| p1 | J | 0.147 | 0.149 | 1.019 |
| p1 | C | 0.037 | 0.036 | 0.975 |
| p2 | J | 251.344 | 105.902 | 0.421 |
| p2 | C | 105.743 | 101.284 | 0.958 |
| p3 | J | 253.024 | 224.671 | 0.888 |
| p3 | C | 207.111 | 200.565 | 0.968 |

Pair 2 goes from `J/C` 2.377 to 1.046: `J` takes 251.344 ms on the base and 105.902 ms on the head, and the plan on the head is the hash join (`[hash join: no bound start]`), the plan that the rule off gives, which is what the gate checks. Pair 3 goes from 1.222 to 1.120, in the range on both. Pair 1 is 3.993 on the base and 4.173 on the head: `J` takes 146.6 µs and 149.4 µs a call, `C` 36.7 µs and 35.8 µs. The per-round `J/C` ranges do not overlap (3.962 to 4.088 on base2, 4.144 to 4.327 on head2), but the registration has no threshold for a difference between two studies, so I do not read one: pair 1 is 4.0 times Cypher on the base and 4.2 times on the head.

**Pair 1 with its plan** (it is outside the range, so the registration asks for the plan). The join with the rule on, on the head engine, is a traversal from a bound start: an index fetch of the one person, then the edge walk, then a read of each neighbour by record id. A call of the join takes 149.4 µs against 35.8 µs for the Cypher statement that does the same walk, 113.6 µs more. With the rule off (a hash join over the whole edge type) a call takes 60.402 ms, so the rule is worth `O/J` 404.216 here, and what is left is not the plan class but the cost of the call itself in the join statement. I do not know where those 114 µs go.

```
+ TRAVERSE TO q INNER ON (k.target_id = q.rid) (read q by rid from the edge) = MATCH (p:Person)-[k:KNOWS]->(q:Person) [supported by edge: KNOWS.target_id = Person.rid joins an edge endpoint to an id] [traversal: start bound by p.id = 471]
+   TRAVERSE INNER ON (k.source_id = p.rid) (out KNOWS AS k FROM p) = MATCH (p:Person)-[k:KNOWS]->() [supported by edge: Person.rid = KNOWS.source_id joins an edge endpoint to an id] [traversal: start bound by p.id = 471]
+     FETCH FROM INDEX Person[id] (id = key)
+     FILTER pushed to p: (p.id = 471)
+     WALK out EDGES KNOWS AS k of each left row
+   READ RECORD BY ID Person AS q (rid = key) for each left row
+ PROJECT 3 column(s)
```

Pair 2 on the base engine, outside the range (2.377), has this plan (the rule walks from every person):

```
+ TRAVERSE TO q INNER ON (k.target_id = q.rid) (read q by rid from the edge) = MATCH (p:Person)-[k:KNOWS]->(q:Person) [supported by edge: KNOWS.target_id = Person.rid joins an edge endpoint to an id]
+   TRAVERSE INNER ON (k.source_id = p.rid) (out KNOWS AS k FROM p) = MATCH (p:Person)-[k:KNOWS]->() [supported by edge: Person.rid = KNOWS.source_id joins an edge endpoint to an id]
+     SCAN TYPE Person AS p (polymorphic)
+     WALK out EDGES KNOWS AS k of each left row
+   READ RECORD BY ID Person AS q (rid = key) for each left row
+ AGGREGATE 0 group key(s), 2 aggregate(s)
+ PROJECT 2 column(s)
```

**What the rule is worth, `O/J`** (join with the rule off over join with the rule on; above 1 the rule helps, below 1 it costs):

| pair | `O/J` base2 | `O/J` head2 | `O/C` head2 |
| --- | ---: | ---: | ---: |
| p1 | 427.813 | 404.216 | 1686.844 |
| p2 | 0.409 | 1.017 | 1.064 |
| p3 | 0.877 | 1.000 | 1.120 |

On pairs 2 and 3 of the head engine `O/J` is about 1 because the rule steps aside when no start is bound and the plan is the same plan. On the base engine it was 0.409 for pair 2: the rule made the join 2.4 times slower than the plain hash join, which is what #52 found.

**Comparisons outside 0.90 to 1.10, as the registration asks, with the control rows** (`O/J`, `O/C` and `Z/C` are the control rows; the readings above are the ones that count):

| study | comparisons listed by the reader |
| --- | --- |
| base2 | p1 J/C = 3.993; p1 O/J = 427.813; p1 O/C = 1708.324; p2 J/C = 2.377; p2 O/J = 0.409; p3 J/C = 1.222; p3 O/J = 0.877 |
| head2 | p1 J/C = 4.173; p1 O/J = 404.216; p1 O/C = 1686.844; p3 J/C = 1.120; p3 O/C = 1.120 |

**TPC-H, the four statements unchanged** (questions 1 and 2): all four ran as written and every answer equals PostgreSQL 18's as a multiset, on both engines. The times are reference points, measured on a 2-cpu compare lane, and they carry no threshold. The parity corpus of #2 is not part of this run, and I give no corpus figure here: Actions is off in the fork, so there is no CI run of these commits to take it from.

| query | answer vs PostgreSQL 18 | prototype ms, head2 | PostgreSQL 18 ms | ratio, head2 | ratio, base2 |
| --- | --- | ---: | ---: | ---: | ---: |
| q1 | equal | 7,907.262 | 1,098.617 | 7.20 | 7.35 |
| q6 | equal | 6,123.266 | 416.546 | 14.70 | 14.23 |
| q14 | equal | 6,248.422 | 190.331 | 32.83 | 32.23 |
| q19 | equal | 6,428.384 | 552.762 | 11.63 | 11.21 |

On the head engine the four statements take 7.2 to 32.8 times as long as PostgreSQL 18.

**What I claim, and what I do not.** Relative numbers on this lane, by the registered rule, per pair: the six readings above, the effect of PR #53 on pairs 2 and 3 (the Cypher control is inside its band), and the parity facts. Not shown: tail latency, concurrency, a cold cache, a network hop, other data sizes, more than one hop, and any absolute time as more than a reference point. Pair 1 stays outside the range on both engines and I do not read it against the runs of version 2, as the amendment says.


### pg14

Results of the core-task measurement (pg14), study `pg14-20261127-head3` (the registration and its two amendments above): `pg14-main` on the mini, lane `compare1`, class `paired_ab`, engine `8bac961392`. The tables are built by script from the `verdict.json` and `analysis.txt` of the run.

**Answer first.** The question was whether the PostgreSQL language is as fast as native SQL on core tasks. By the registered rule it is not on four of the five read tasks. On the point lookup (t1) one call takes 68.4 µs in `P` against 12.3 µs in `S`, 56.1 µs more per call, `P/S` 5.563, outside the range. Three more read tasks are outside it (t2 2.058, t4 2.101, t5 3.453), t3 is reported and not claimed (1.477), and of the four write tasks only t8 has a reading, in the range (1.195). Tasks t6, t7 and t9 have no verdict because their A/A control missed its band.

**Validity.** The run is `compare1`, `solo`, foreign CPU at most 0.025 cores (limit 0.25), throttled 0 ms of 1025.3 s sampled (limit 1 percent), thermal gate 61 C against a limit of 70 C with no wait, governor `powersave` with turbo off, cores 0 and 2 only, no other job on the host while it ran. All 33 gates passed (the answer checks, the write checks against the oracle, and the write tables back at their seed size after every round). The jar has the sha256 of the registration, and the folder has the `SHA256SUMS` sha256 of the amendment (`845f802ff37e`). The job ended `failed` with status 3: that is the kit's status for an A/A control out of band, returned by the reader, and the three tasks above are the only cause. The timed run itself ended with status 0.

**Latency, by the registered rule** (`P` the PostgreSQL language, `S` native SQL, `C` Cypher, `Z` native SQL again as the A/A control; the range is `P/S` at most 1.3, above 1.3 and up to 2.0 is reported and not claimed, above 2.0 is outside the range; the control has to lie between 0.97 and 1.03). The ratios printed on the three not readable rows are printed as the registration says and are not claims.

| task | what | `P/S` | `P/C` | control `Z/S` | reading |
| --- | --- | ---: | ---: | ---: | --- |
| t1 | point lookup by the indexed key | 5.563 | 5.689 | 1.028 | outside the range |
| t2 | latest 10 rows of one kind (filter, sort, limit) | 2.058 | 2.017 | 0.998 | outside the range |
| t3 | count and sum with `GROUP BY`, one table | 1.477 | 1.544 | 1.006 | reported, not claimed |
| t4 | filtered scan, no index, rows returned | 2.101 | 2.001 | 1.000 | outside the range |
| t5 | one-hop neighbour list (join through the edge table) | 3.453 | 4.430 | 0.998 | outside the range |
| t6 | single-row `INSERT`, own transaction | 1.236 | 1.273 | 1.088 | not readable |
| t7 | `UPDATE` by key, own transaction | 1.447 | 1.461 | 1.031 | not readable |
| t8 | `DELETE` by key, own transaction | 1.195 | 1.176 | 1.029 | in the range |
| t9 | batch `INSERT` of 10,000 rows, one transaction | 0.687 | 0.119 | 0.901 | not readable |

**The median call, in µs** (median over five rounds of the mean call time; `R` is PostgreSQL 18 over a socket in another process, a reference and never a claim):

| task | `P` µs | `S` µs | `C` µs | `R` µs (reference) | `P` minus `S` µs |
| --- | ---: | ---: | ---: | ---: | ---: |
| t1 | 68.4 | 12.3 | 12.0 | 75.7 | 56.1 |
| t2 | 4,660.8 | 2,265.3 | 2,310.5 | 965.6 | 2,395.6 |
| t3 | 5,106.4 | 3,458.4 | 3,307.9 | 1,639.3 | 1,648.0 |
| t4 | 4,664.1 | 2,219.7 | 2,330.3 | 984.0 | 2,444.4 |
| t5 | 191.7 | 55.5 | 43.3 | 588.6 | 136.2 |
| t6 | 204.4 | 165.4 | 160.6 | 69.2 | 39.0 |
| t7 | 154.4 | 106.7 | 105.6 | 73.5 | 47.7 |
| t8 | 241.3 | 201.9 | 205.2 | 68.3 | 39.4 |
| t9 | 159,809.5 | 232,465.7 | 1,340,833.9 | 44,594.2 | -72,656.2 |

The point lookup is the clearest case: 56.1 µs more per call in `P`, with `C` at 12.0 µs (`P/C` 5.689) and the reference `R` at 75.7 µs. The thread's CPU time says the same (64.5 µs against 11.9 µs) and `P` allocates 56,589 more bytes per call (67,305 against 10,716). The neighbour list (t5) has the plan of pair 1 of pg13 (a traversal from the bound start) and `P` costs 136.2 µs more than `S` and 148.4 µs more than `C`. The three scan tasks do not look like a fixed cost per call: the gap is 2,396 µs in t2, 2,444 µs in t4 and 1,648 µs in t3, on a scan of 9,892 persons, against 56.1 µs for the point lookup. The plans are below, and I have not read the code path yet, so I say nothing about the cause.

**The A/A control of the latency, all nine tasks.** The registration says that a control outside 0.97 to 1.03 makes the task not readable and gives it no verdict. That is the control of t6, t7 and t9. The control of t1 and t8 is inside the band by the registered statistic (the ratio of the two medians), and the rounds of both vary much more than the band, so I read their verdicts with that in mind.

| task | `M_Z / M_S` | the five rounds, smallest to largest | 0.97 to 1.03 |
| --- | ---: | --- | --- |
| t1 | 1.028 | 0.949 to 1.077 | inside |
| t2 | 0.998 | 0.991 to 1.006 | inside |
| t3 | 1.006 | 1.003 to 1.009 | inside |
| t4 | 1.000 | 0.995 to 1.005 | inside |
| t5 | 0.998 | 0.954 to 1.006 | inside |
| t6 | 1.088 | 0.911 to 1.088 | OUTSIDE |
| t7 | 1.031 | 0.942 to 1.043 | OUTSIDE |
| t8 | 1.029 | 0.895 to 1.185 | inside |
| t9 | 0.901 | 0.769 to 1.019 | OUTSIDE |

**What happens to the three tasks.** The registration says that a run with a control out of band reports no figure for the void part and is rerun unchanged under a new study name, so the three tasks wait for that run, and I read nothing into the printed ratios of t6, t7 and t9. For a rough idea of how likely the control is to land inside the band on a rerun: if `S` and `Z` are the same thing, swapping the two labels inside each round (32 ways) gives a control inside 0.97 to 1.03 in 0 of 32 swaps for t6, 24 of 32 for t7 and 14 of 32 for t9 (18 of 32 for t8 and 24 of 32 for t1, which passed). That is five pairs of turns a task and not a rule, but it says that a rerun can miss again, t6 most of all: its five `S` turns of 4,000 calls run from 162.5 to 184.0 µs a call, a spread much wider than the 3 percent of the band. If it misses, I change the design of those tasks by an amendment before a third run, as I did for pair 1 of pg13, and do not repeat it unchanged. The six tasks that have a reading keep it: the registration says that a run that is read is final.

**Plans of `P` for the four read tasks outside the range** (the first statement of each, as the engine ran it): t1

```
+ FETCH FROM INDEX Person[id] (id = key)
+ FILTER WHERE
+ PROJECT 5 column(s)
```

t2

```
+ SCAN TYPE Person (polymorphic)
+ FILTER WHERE
+ PROJECT 3 column(s)
+ SORT 2 key(s)
+ LIMIT
```

t4

```
+ SCAN TYPE Person (polymorphic)
+ FILTER WHERE
+ PROJECT 3 column(s)
```

t5

```
+ TRAVERSE TO q INNER ON (k.target_id = q.rid) (read q by rid from the edge) = MATCH (p:Person)-[k:KNOWS]->(q:Person) [supported by edge: KNOWS.target_id = Person.rid joins an edge endpoint to an id] [traversal: start bound by p.id = 471]
+   TRAVERSE INNER ON (k.source_id = p.rid) (out KNOWS AS k FROM p) = MATCH (p:Person)-[k:KNOWS]->() [supported by edge: Person.rid = KNOWS.source_id joins an edge endpoint to an id] [traversal: start bound by p.id = 471]
+     FETCH FROM INDEX Person[id] (id = key)
+     FILTER pushed to p: (p.id = 471)
+     WALK out EDGES KNOWS AS k of each left row
+   READ RECORD BY ID Person AS q (rid = key) for each left row
+ PROJECT 3 column(s)
```

**Memory, the second reading** (bytes the calling thread allocated per call, median over five rounds; the control has to lie between 0.90 and 1.10 and all nine are 1.000; the thresholds are the latency ones). No task is off-thread (other threads allocate at most 1.6 percent of a call in any arm, and the limit is 10).

| task | `A_P` bytes | `A_S` bytes | `A_P/A_S` | control | reading | other threads, largest of `P`, `S`, `Z`, percent |
| --- | ---: | ---: | ---: | ---: | --- | ---: |
| t1 | 67,305 | 10,716 | 6.281 | 1.000 | outside the range | 0.0 |
| t2 | 5,104,379 | 3,039,987 | 1.679 | 1.000 | reported, not claimed | 0.0 |
| t3 | 6,280,613 | 2,731,692 | 2.299 | 1.000 | outside the range | 0.0 |
| t4 | 5,098,245 | 3,023,915 | 1.686 | 1.000 | reported, not claimed | 0.0 |
| t5 | 191,219 | 59,317 | 3.224 | 1.000 | outside the range | 0.0 |
| t6 | 463,696 | 419,118 | 1.106 | 1.000 | in the range | 0.0 |
| t7 | 177,492 | 134,636 | 1.318 | 1.000 | reported, not claimed | 0.1 |
| t8 | 533,911 | 489,516 | 1.091 | 1.000 | in the range | 0.0 |
| t9 | 116,756,968 | 158,071,754 | 0.739 | 1.000 | in the range | 1.6 |

**CPU time, the third reading** (microseconds of CPU the calling thread used per call, the null pair subtracted; control 0.90 to 1.10; off-thread limit 50 percent, not reached by any task).

| task | `X_P` µs | `X_S` µs | `X_P/X_S` | control | reading |
| --- | ---: | ---: | ---: | ---: | --- |
| t1 | 64.5 | 11.9 | 5.396 | 1.003 | outside the range |
| t2 | 4,518.8 | 2,152.2 | 2.100 | 0.997 | outside the range |
| t3 | 4,881.2 | 3,376.4 | 1.446 | 1.001 | reported, not claimed |
| t4 | 4,494.9 | 2,122.3 | 2.118 | 0.998 | outside the range |
| t5 | 181.1 | 52.6 | 3.444 | 1.000 | outside the range |
| t6 | 196.4 | 152.7 | 1.286 | 0.970 | in the range |
| t7 | 149.7 | 101.8 | 1.471 | 1.022 | reported, not claimed |
| t8 | 228.6 | 185.9 | 1.229 | 1.025 | in the range |
| t9 | 145,496.8 | 201,699.5 | 0.721 | 0.974 | in the range |

**Bytes written, t6 to t9** (`wchar` of the process per call, after the flush of each turn has finished; control 0.97 to 1.03, and 0.70 to 1.30 for t9). In t6 to t8 the two languages pass the engine the same bytes to write (ratios 1.000, 1.001, 0.999): a single-row insert passes about 368,273 bytes to write calls, in every arm, for 46 logical bytes. `read_bytes` is 0 in every block (the page cache serves the reads).

| task | `W_P` bytes | `W_S` bytes | `W_P/W_S` | control | reading | amplification, `P` |
| --- | ---: | ---: | ---: | ---: | --- | ---: |
| t6 | 368,273 | 368,273 | 1.000 | 1.000 | in the range | 8,005.9 |
| t7 | 73,080 | 73,010 | 1.001 | 1.001 | in the range | 1,588.7 |
| t8 | 413,767 | 414,094 | 0.999 | 0.998 | in the range | 8,994.9 |
| t9 | 3,153,815 | 3,358,024 | 0.939 | 0.829 | in the range | 6.9 |

**Whole-process figures per task block** (the arms of a block share the process, so they do not separate `P` from `S`, and no rule reads them):

| task block | peak resident set MiB | resident set after a collection MiB | heap after a collection MiB | cores busy |
| --- | ---: | ---: | ---: | ---: |
| t1 | 3,962 | 689 | 98 | 1.08 |
| t2 | 757 | 760 | 98 | 1.02 |
| t3 | 760 | 714 | 98 | 1.03 |
| t4 | 714 | 714 | 98 | 1.01 |
| t5 | 714 | 617 | 98 | 1.00 |
| t6 | 952 | 958 | 98 | 1.23 |
| t7 | 958 | 826 | 98 | 1.12 |
| t8 | 953 | 958 | 98 | 1.22 |
| t9 | 3,906 | 3,962 | 106 | 1.15 |

Across the write tasks of a round the database folder grew by 10.9 to 70.7 MiB on disk although the rows that t6 and t9 add are deleted again. All four arms write into that folder, so it cannot say whether `P` and `S` differ in size.

**What this says for the question.** Is the PostgreSQL language as fast as native SQL on core tasks? Not on the reads I timed: the point lookup costs 56.1 µs more per call, the neighbour list 136.2 µs more, and the two scans cost about twice as much. On `DELETE` by key it is in the range. For `INSERT`, `UPDATE` and the batch insert there is no latency verdict yet, and the other readings (CPU time, bytes written, allocation) give `P/S` of 1.286, 1.471 and 0.721 for CPU time and 1.106, 1.318 and 0.739 for allocation, with equal bytes written for the single-row ones. #76 is where I look for where the cost of a call goes, with the engine unchanged until the rerun is done.

Not shown: tail latency, concurrent clients, a cold cache, a network hop, other data sizes. The figure is the mean wall time of one call per round, in one JVM on one host, and `R` runs in another process over a socket.

