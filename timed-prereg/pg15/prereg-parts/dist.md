# Part D: distribution and memory figures of the core tasks (study folder `study/pg15-dist`)

Written 2026-12-09, before any run of it. Same engine commit as the other parts of the kit (`b16ee4ce0a51c6b7fc1a2b948f846af284b55556`). Jar sha256 and the engine version string are the two pins `make_dist.py pins` writes after the mini build (`config.env` holds `<PIN_ME_JAR_SHA256>` and `<PIN_ME_VERSION>` until then and `run_ab.sh` refuses to run with them). Nothing here changes a pg14 verdict, threshold or validity rule: this is a separate job with its own repetitions, and its figures are new figures with their own rules.

## What is new, and why it is a separate job

The timed core-task study (pg14 head6/head7 folder, byte for byte, with the new engine block) stays the latency verdict of the nine tasks. This study repeats the same nine tasks, the same statements, data, passes, rounds (1 warm-up, 5 measured), arm order and the `S Z Z S` block, and adds figures that need records the timed study does not keep. It is queued as its own claims (see CLAIMS) after the timed study, never beside it.

Files: the eight pg14 files (`pg13lib.py`, `pg14lib.py`, `backend_arcade.py`, `backend_arcade14.py`, `backend_pg.py`, `backend_pg14.py`, `pg_ref_server.sh`, `study14.py`) are byte for byte those of the pg14 head6 folder (`check_dist.py` compares them). New: `study15d.py` (five hooks into `study14` plus the idle and join modes), `read15d.py`, `check_dist.py`, `make_dist.py`, `smoke_local.sh`. `config.env` equals pg14's except the title line, the PostgreSQL image (18.7, digest `sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328`, was 18.6; the kit-wide change of the PostgreSQL pin) and the engine block. `run_ab.sh` is the pg14 file with the edits listed in `make_dist.RUN_AB_EDITS` (labels `pg15d-smoke`, `pg15d-ref`, `pg15d-main`, `pg15d-extra`; the extra phase; nothing else).

## Figures and how each is read

| figure | definition | rule |
| --- | --- | --- |
| p50, p99 of a single call | per turn the nearest-rank percentile of all single calls of the arm's turn (ns, the same `perf_counter_ns` pair as the timed study); per task and arm the median over the 5 measured rounds | `P/S`, `C/S`, `P/C` printed with no threshold. A/A control `Z/S` of the same statistic: p50 within 0.97 to 1.03 (the pg14 band), p99 within 0.90 to 1.10 (the pg13 control-rows band; new, chosen before any run). Outside the band the ratios at that percentile are NOT READABLE for that task |
| p99 needs calls | a p99 is read only when a turn holds at least 1,000 single calls | t9 (8 calls a turn) has p50 only; all other tasks have at least 1,000 |
| throughput | calls per second of a turn (calls over the sum of their times), median over rounds; for t3 and t4 also scanned rows per second (persons over the mean call time) | no threshold, same A/A reading as the latency of the task (the figure is the reciprocal of the mean) |
| peak JVM heap | sum over the JVM's heap pools of `MemoryPoolMXBean.getPeakUsage().getUsed()` since the previous turn, pools reset after each turn (`resetPeakUsage`). An UPPER bound of the heap in use (garbage not yet collected counts). No GC log is read | reported with no threshold. S and Z of a task block are one block: both records carry the block's peak (`peak_scope: block S+Z`); P and C have their own turn |
| live heap | heap in use after a forced full collection at the end of each task block (the pg14 block figure, `heap_used_after_gc`) | reported, whole process, no threshold |
| peak process RSS | `VmHWM` of the JVM process since the previous turn, reset through `/proc/self/clear_refs` (5) | as the heap peak |
| PostgreSQL 18 server memory | from `docker exec` reads of `/proc/<pid>/status` of every process of the container every 0.2 s: anon summed over processes plus shared (`RssShmem`, the largest, counted once); also the sum of `VmHWM` as an upper bound. The idle value is read before the first pass | reported; per task, one pass set per task in a separate memory pass (`ref_mem`) |
| PostgreSQL 18 latency | percentiles of every call in separate unsampled passes after the pg14 reference rounds (`ref_dist`, the same 1/5 of the passes, rounds numbered from 100 so no write id repeats) | a reference point, never a denominator, as in pg14 |
| idle footprint | in a fresh JVM each: heap in use after three full collections, RSS, loaded classes, threads, at four points: database open, after the first native SQL statement, after the first and after the second statement of the `postgresql` language. Three JVMs of the `idle-sql` mode (no `postgresql` statement) and three of `idle-pg`, interleaved | reported. The cost of the language is the median over the three `idle-pg` JVMs of (after first `postgresql` statement) minus (after first SQL statement) |
| join memory against the cap | for t5 and the join statements of pairs 1 to 3 (p3 with `count(k.rid)`, see below) and for each cap in 1, 2, 4, 8, 16, 32, 64, 128, 256, 512 MiB set at run time through the JVM property `arcadedb.postgresql.joinMemoryMb` (read at every statement, read back through `BuildMemory.configuredCapBytes()` and recorded): whether SQLSTATE 53200 was raised, and the heap peak during the statement | The engine keeps no peak counter of the join memory (`BuildMemory` holds `used()` per join object, not exposed). The smallest passing cap is therefore an upper bound of the join's estimated build memory and the largest failing cap a lower bound. Reported, no threshold. The default cap at heap 8g is 512 MiB (`maxHeap / 16`, floor 64 MiB, ceiling 1 GiB; the study pins 256) |

No figure of this study is pooled with another study's, and the latency verdicts of pg14 are not touched.

## How it is kept from disturbing the timed figures

Everything that costs time or perturbs a process runs outside the timed calls or in a job of its own:

- JVM arms: the percentiles are computed after the turn from the call times the study already records; the heap pool counters are JVM-internal and cost nothing per call; the resets (pool peaks, `clear_refs`) run once per turn, between turns. No sampler thread runs in the JVM arms. The cost of what the timed pg14 study does per call (two allocation reads and two CPU reads outside the window) is the same here and stays as it is.
- PostgreSQL 18: the sampler (a thread that starts `docker exec`, about 50 ms of CPU per sample inside the container's cores) runs only in the memory pass sets, whose latency is never read. The latency percentiles of R come from separate passes with no sampler.
- This study is its own set of jobs, queued apart from the timed study; the two never run together, and no timed figure of the other parts is taken from it.
- Cost, measured in the smoke on the laptop (tiny scale, not a result): the extra R rounds double the reference time; the main phase is the pg14 main phase plus a sort of each turn's call times (about a second for the 200,000 calls of t1).

## Validity (unchanged from pg14, applied to this job)

Lane evidence read after each timed job: lane mode `solo`, foreign CPU on the two cores at most 0.25, throttled time at most 1 percent of the sampled time, halted by none, all gates ok; otherwise the job is void and rerun unchanged. `pg15d-main` runs the pg14 answer checks and write checks first, and its gates are the pg14 gates. The A/A controls above decide readability per task and per percentile. A read run is final. The reference run reads `beside` in the lane evidence as in pg14 (the PostgreSQL server in its container); the lane rules are read on the main run.

## Which tasks have a Cypher form

`pg14lib.NOT_EXPRESSIBLE` is empty: all nine tasks have an openCypher statement in the C arm (t1, t2, t4: `MATCH ... WHERE ... RETURN`; t3: aggregate in `RETURN`; t5: the pair-1 pattern; t6: `CREATE`; t7: `MATCH ... SET`; t8: `MATCH ... DELETE`; t9: `UNWIND` of a literal list with `CREATE`). The arm is already in the timed pg14 study; here it gets the same figures as P and S. Natural forms are t1 to t8; t9 is the least natural (a literal list in the statement, no bulk-load clause), and an arm whose answer check fails is not timed, as in pg14. A task with no Cypher form: none.

## Found while building: a statement the new head refuses

On the new engine `count(k.id)` of pair 3 (`knows` has no property `id`) raises `PostgreSQLReferenceException: column "k.id" does not exist. Hint: no column id: read rid, or declare id bigserial PRIMARY KEY`. The pg13 pair-3 text of head8 uses `count(k.id)`. This study's join-cap statement uses `count(k.rid)` instead (the edge's record id; same count), and says so in the record. Part B (pairs, "exactly as the last valid run") will fail its answer gate for p3 on this head unless the text changes: a decision for the PREREG of the whole kit, not taken here.

## What is not measured

Memory per statement inside the engine (no counter); the heap of the PostgreSQL server's backend separately from its shared buffers beyond the anon/shared split; peak RSS per arm inside an S+Z block (one reading for both); throughput of the write tasks beyond calls per second; any figure at more than the pg14 scale (SNB sf1).

## Smoke (laptop, never a result)

Run through `~/repos/tae898/humem-ops/scripts/build-slot.sh bash smoke_local.sh <label>`: the slot pins cores 0-3, the JVM and Python take two of them, the PostgreSQL container the other two (`--cpuset-cpus`), nice 10, 2,000 persons, 20 parameters a pass, 1 measured round. Labels `pg15d-smoke` (reference and main, 30 of 30 gates) and `pg15d-extra` (`PG15D_TINY=1`).
