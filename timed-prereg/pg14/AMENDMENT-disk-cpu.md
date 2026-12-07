Amendment to the pre-registration of the core-task measurement (pg14) of 2026-11-24 (https://github.com/humemai/arcadedb/issues/13#issuecomment-7131964030) and to its memory amendment (https://github.com/humemai/arcadedb/issues/13#issuecomment-7134116925): CPU time, load and disk. I write it on 2026-11-24 and post it before any timed run of pg14 has started. The smoke and the reference run of `pg14-20261127-head2` have run on the mini and nothing of its timed run has, so no timed number of pg14 exists.

I registered latency, then memory. A language can be as fast as another and still keep more cores busy or write more to disk, so I add readings of CPU time, load and disk, in the form of the memory reading. Every task, statement, threshold, gate and the latency verdict stay as registered, the call is timed in the same window, the memory reading stays as posted, and nothing of the new readings is pooled with another reading.

## What is added

- Per task and arm (P, S, C and Z): the CPU time the calling thread used per call, from two reads of `ThreadMXBean.getCurrentThreadCpuTime` around each call, outside the timed window.
- Around each pass: the CPU time of the whole process and the counters of `/proc/self/io` (`read_bytes`, `write_bytes`, `rchar`, `wchar`, `syscr`, `syscw`). Per arm they give the process's CPU time per call and the cores busy; for t6 to t9 the bytes written per call.
- Per task block of a round: wall seconds, process CPU seconds (`/proc/self/stat` user and system), cores busy (CPU seconds over wall seconds), the deltas of `/proc/self/io`, and the size of the database folder at its start and end, on disk and apparent. The folder is the `db` folder of the job's output folder on the data disk of the host; the probe at the start of every run records its mount point and file system type, and checks that a 4 MiB write moves `wchar`.
- R (PostgreSQL 18) runs in another process and has no figure.

## The registered readings

Two further readings, beside the latency reading and the memory reading above and in the same form. Neither changes a latency verdict, a gate, an exit status or the rule that voids a run, and R has no figure in either (the server is another process).

**CPU time.** With `X_a` the median over the 5 measured rounds of the mean CPU time per call that the calling thread used in the turn of arm `a` in that round (`ThreadMXBean.getCurrentThreadCpuTime` read before and after each call, the innermost of the counters and outside the timed window; the median of the null pair, two reads with the two clock reads of the timer between them, taken 2,000 times in the same JVM before the timing, is subtracted from every call):

- The A/A control `X_Z / X_S` has to lie between 0.90 and 1.10, else the task is not readable for CPU time.
- `X_P / X_S`: at most 1.3 is in the range; above 1.3 and at most 2.0 is reported, not claimed; above 2.0 is outside the range, reported with its plan. `X_C / X_S` and `X_P / X_C` are reported with no threshold.
- Off-thread work: around each pass the CPU time of the whole process is read beside the calling thread's, and the share of it that is not the calling thread's (the JIT, the collector, the page flush) is printed for every arm. If it is above 50% in P, S or Z, the task is off-thread: an in-range ratio is then reported, not claimed, and the ratio of the process's CPU per call is printed beside it.
- The reading needs what the latency reading needs (P, S and Z with every measured round, equal row counts, the checks passed). A clock that fails its probe (it has to agree with Python's `time.thread_time_ns` of the same thread over a 20 ms spin within 5 percent and 200 microseconds) or reads zero gives NOT MEASURED, and the run goes on.

**Bytes written.** For t6 to t9 (the reads write nothing). With `W_a` the median over the same rounds of the mean number of bytes the process passed to write calls per call in the turn of arm `a` (`wchar` of `/proc/self/io` read before and after each pass, divided by the calls of the pass; the engine's page flush thread writes after the commit returns, so at the end of every write turn, outside every timed window, the kit waits until the engine has written what the turn queued, and what it counted meanwhile belongs to that turn):

- The A/A control `W_Z / W_S` has to lie between 0.97 and 1.03 for t6, t7 and t8, and between 0.70 and 1.30 for t9 (one batch a call, eight calls a turn, and its flush runs on into the next pass), else the task is not readable for bytes written. `W_P / W_S` has the thresholds of the latency, 1.3 and 2.0. `W_C / W_S` and `W_P / W_C` have none.
- Reported with no threshold: bytes written per row (per call for t6, t7 and t8, which touch one row, and per row of the batch for t9), the write amplification (bytes written per row over the 46 logical bytes of a row: id and created 8 bytes each, age 4, name and city as the statements carry them), the write calls per call (`syscw`), and `write_bytes`, which is what reached the storage layer. `write_bytes` counts a page when it turns dirty and not again until the kernel has cleaned it, so it is lumpy from one call to the next, and it is not registered for that reason; `wchar` is what the engine asked the kernel to write, and it does not depend on when the kernel cleans a page.
- A counter that reads zero, or a probe that fails (below), gives NOT MEASURED.

**Load and disk, no rule.** Per arm: the CPU time of the process per call, and the cores busy, that is the process's CPU time over the wall time of the arm's passes. Per task block and round: wall seconds, process CPU seconds (user and system), cores busy (CPU seconds over wall seconds), `read_bytes`, `write_bytes`, `rchar`, `wchar`, `syscw`, and the size of the database folder at the start and the end of the block, on disk (allocated blocks) and apparent (file sizes), so that the growth across t6 to t9 can be read. Whole-process figures: the arms of a block share the process. The folder is the `db` folder of the job's output folder, on the data disk of the host (NVMe on the mini; the laptop calibration below is on `ext4`, mounted at `/`). On a tmpfs, or where the page cache serves the reads, `read_bytes` is zero or small and `write_bytes` never reaches a device. The probe at the start of every run writes 4 MiB to that folder and records the mount point, the file system type, and what the counters did (`wchar` has to grow by at least 4 MiB), and the analysis prints it.

Why these bands: in the laptop run at the registered scale (one warm-up round, 5 measured rounds, the kit's own passes), `X_Z / X_S` of a round lay between 0.913 and 1.050 in all 9 tasks (45 values, the largest distance from 1 is 0.087), and `W_Z / W_S` between 0.7058 and 1.0171 in the 4 write tasks (20 values; the largest distance from 1 is 0.0043 in t6 to t8 and 0.294 in t9). The rule, fixed before I looked at the numbers, is that the band of a control is the smallest of 0.03, 0.05, 0.10, 0.15, 0.20 and 0.30 that is at least the largest distance seen, which gives 0.10 for the CPU time, 0.03 for the bytes written in t6 to t8 and 0.30 in t9. The laptop is shared and hot while it runs this, so the bands may be wider than a compare lane of the mini needs, and a band that is too wide only lets a control pass. The off-thread limit follows the same kind of rule: the smallest of 0.10, 0.20, 0.30, 0.50 and 0.75 that is at least 1.25 times the largest share of the process's CPU outside the calling thread seen in the arms S and Z (0.35), which gives 50%. The band of the latency, 0.97 to 1.03, and the band of the memory reading are not changed.

| Task | CPU `X_Z/X_S`, largest distance from 1 | Bytes written `W_Z/W_S`, largest distance | Process CPU outside the calling thread, S and P | Cores busy, S |
|---|---|---|---|---|
| t1 | 0.010 | not applicable | 18 and 22 percent | 1.14 |
| t2 | 0.044 | not applicable | 10 and 8 percent | 1.03 |
| t3 | 0.007 | not applicable | 8 and 12 percent | 1.01 |
| t4 | 0.022 | not applicable | 11 and 9 percent | 1.01 |
| t5 | 0.008 | not applicable | 9 and 8 percent | 1.01 |
| t6 | 0.052 | 0.0030 | 35 and 26 percent | 1.27 |
| t7 | 0.045 | 0.0043 | 27 and 23 percent | 1.15 |
| t8 | 0.040 | 0.0034 | 28 and 25 percent | 1.25 |
| t9 | 0.087 | 0.2942 | 31 and 10 percent | 1.24 |

## What the instrument costs

A read of the thread's CPU clock takes 808 ns, and the null pair, which is subtracted, is 954 ns (median of 2,000). The clock agreed with Python's own clock of the same thread over a 20 ms spin (19,981,639 ns against 20,001,494 ns). The idle process, while the calling thread sleeps for a second, used 0.007 cores. A write of 4 MiB to the database folder moved `wchar` by 4,194,304 bytes and `write_bytes` by 4,194,304. To see whether the reads and samples change the call time they sit beside, I timed native SQL on the registered data in one JVM with passes alternating between the pass as amended and the pass of the first registration (an on, off, off, on balance, 5 repetitions after a warm-up):

| Task | Median pass, with the reads over without | One repetition against another | Call time without the reads |
|---|---|---|---|
| t1 | 0.9545 (120 passes each) | 0.589 to 0.948 | 31.0 us |
| t4 | 0.8839 (40 passes each) | 0.695 to 1.027 | 3,465.8 us |
| t7 | 0.7763 (40 passes each) | 0.589 to 1.112 | 498.5 us |

The medians lie between 0.776 and 0.954, and the repetitions of one task differ by up to 52 percent on this laptop, which was hot and throttling. The pass with the reads was not slower than the pass without them; that it came out faster I read as noise, since the repetitions differ so much, and not as a gain of the reads; I do not know the cause. The reads stay outside the timed window; the registered A/A control of the latency (`M_Z/M_S` within 0.97 to 1.03) is the guard on the mini, and it is unchanged.

## One change between the turns of the write tasks

The engine writes the pages of a commit on a flush thread after the commit has returned. Without a wait, the write calls of the last pass of a turn are counted in whatever turn comes next, and the bytes written per call of a task with a few passes (t9 has eight) would be wrong by up to a pass. So at the end of each write turn (t6 to t9), after the clock of the turn has stopped and before the next turn starts, the kit calls the engine's own `PageManager.waitAllPagesOfDatabaseAreFlushed` and counts what the process wrote meanwhile into that turn. The read tasks have no wait. The calls and the timed windows are unchanged; what changes is that the next write turn starts without the previous turn's flush still running beside it. The wait does not make a control of t9 perfect: its turn has eight calls, and the flush of one pass can still run into the next pass of the same turn, which is why t9 has the widest band above. The latency reading has its own A/A control, which is unchanged and decides whether a task can be read.

## The study

The smoke and the reference run of `pg14-20261127-head2` (`SHA256SUMS` sha256 `4b2fa5b0454c740120bca00da3e372604bd26b4b5e27f0c1e6b96a605cb4b03a`) have run on the mini, so their job ids are used; that study is not used any more. The new study is `pg14-20261127-head3`, generated by the same script from the same source tree plus this amendment, with the same engine jar (sha256 `7a9e87a383122f277cdf74bbf30d5e9177dfa0b3ba5b3a1984947c2f82673a1a`), the same wheel, the same data and the same pins. Its `SHA256SUMS` has sha256 `845f802ff37eec73d284dac9fbfdc2477c4d52f9c0978ab6b8bda8e68875071b`. Nothing of it has run on the mini: its smoke, its reference run and its timed run are still to be queued, in the same order, under the new name.

Before this amendment I ran the amended kit on my laptop only: the gates (`bash -n`, `compile`, `pyflakes`, the selftest, the verbatim check of the reused pg13 files), a rehearsal at the smallest scale, and one run at the registered scale for the bands above, which also gave the size of the database folder across the write tasks of a round (the median change on disk from the start of t6 to the end of t9 was +38.25 MiB: the files grew although the rows t6 and t9 add are deleted again). None of it is a result.

## What I claim

Nothing yet. The claims are those of the registered readings, per task, after the run: for latency and memory as registered, for CPU time and bytes written those of the readings above.
