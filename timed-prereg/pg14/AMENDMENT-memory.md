Amendment to the pre-registration of the core-task measurement (pg14) of 2026-11-24 (https://github.com/humemai/arcadedb/issues/13#issuecomment-7131964030): a memory reading. I write it on 2026-11-24 and post it before any timed run of pg14 has started, so no number of pg14 exists.

I registered latency only: the median call time, with memory appearing only as the join memory cap of the PostgreSQL language. For a study whose purpose is to make that language performant, memory is half of the question, so I add a reading of it. It is a second reading. Every task, statement, threshold, gate and the latency verdict stay as registered, the call is timed in the same window, and nothing of the second reading is pooled with the first.

## What is added

- Per task and arm (P, S, C and Z): the bytes the calling thread allocated per call, from two reads of `com.sun.management.ThreadMXBean.getCurrentThreadAllocatedBytes` around each call, outside the timed window. The figure of a turn is the mean per call, and `A_a` is its median over the same 5 measured rounds as the latency figure.
- The other threads of the JVM (every live thread but the calling one) are sampled around each pass, so that work the engine hands to another thread (a parallel scan, the page flush after a commit) is visible. In the laptop run below the other threads allocated at most 0.4 percent of the total in any arm of any task (t9 is the largest).
- Per task block of a round: the peak resident set (`VmHWM` of `/proc/self/status`, reset at the start of the block through `/proc/self/clear_refs`; the raw file says if the kernel refused, and then it is the running peak of the process) and the heap in use after one full collection, outside every turn. These are whole-process figures, because the arms of a block share the process.
- R (PostgreSQL 18) runs in another process and has no memory figure.

## The registered reading

For each task separately, with `A_a` the median over the 5 measured rounds of the mean bytes per call that the calling thread allocated in the turn of arm `a` in that round (the same median over the same rounds and the same turns as `M_a`):

- The A/A control `A_Z / A_S` has to lie between 0.90 and 1.10, else the task is not readable for memory and has no memory verdict.
- `A_P / A_S`: at most 1.3 is in the range; above 1.3 and at most 2.0 is reported, not claimed; above 2.0 is outside the range, reported with its plan. The numbers are the latency thresholds, unchanged.
- Off-thread work: for every arm the share `other / (calling + other)` is printed, the other threads being every live thread but the calling one, sampled around each pass (the median over the rounds of the turn's mean bytes per call). If it is above 10% in P, S or Z, the task is off-thread: an in-range ratio is then reported, not claimed, and the ratio with the other threads added (`A_P + other_P` over `A_S + other_S`) is printed beside it. A reading of the calling thread alone says nothing about work that the engine hands to another thread.
- The reading needs what the latency reading needs: P, S and Z with every measured round, the same number of rows in every round, and the answer and write checks passed before the timing. A counter that reads zero or fails its probe (it has to move by a 1 MiB array that the thread allocates, within 1.00 to 1.10 MiB) gives NOT MEASURED, and the run goes on.
- `A_C / A_S` and `A_P / A_C` are reported with no threshold. No pooled ratio of tasks. The peak resident set and the heap after a collection of each task block are whole-process figures (the arms of a block share the process): their median over the measured rounds is reported per task with no rule.
- It is a second reading. It never changes a latency verdict, a gate, an exit status or the rule that voids a run: a task can be in the range for latency and outside it for memory, and both are reported.
- The reference R has no memory figure.

Why the band is 0.90 to 1.10: in the laptop run at the registered scale (one warm-up round, 5 measured rounds, the kit's own passes, 45 values), `A_Z / A_S` of a round lay between 0.99996 and 1.00005 in all 9 tasks (the largest distance from 1 is 0.00005), while `M_Z / M_S` of the call time of the same run lay between 0.832 and 1.153 (largest distance 0.168). Allocation is a count of bytes that the same statement in the same code path repeats; it does not feel the clock, the neighbour on the host or a pause. The band of 0.10 is wide on purpose, 2,124 times the largest distance seen: I have no run of this on the mini, and what the control has to catch is two copies of native SQL that take different code paths or meet different table states, which would show as percent, not as hundredths of a percent. It stays well below the thresholds it protects (1.3 and 2.0).

| Task | `A_Z/A_S`, largest distance from 1 in 5 rounds | `M_Z/M_S` of the call time, same run | Other threads, largest share |
|---|---|---|---|
| t1 | 0.00005 | 0.894 to 1.014 | 0.0 percent |
| t2 | 0.00000 | 0.961 to 0.999 | 0.0 percent |
| t3 | 0.00001 | 0.959 to 1.014 | 0.0 percent |
| t4 | 0.00000 | 0.943 to 1.012 | 0.0 percent |
| t5 | 0.00000 | 0.960 to 1.013 | 0.0 percent |
| t6 | 0.00001 | 0.895 to 1.082 | 0.0 percent |
| t7 | 0.00002 | 0.832 to 1.153 | 0.1 percent |
| t8 | 0.00001 | 0.916 to 1.111 | 0.0 percent |
| t9 | 0.00000 | 0.910 to 1.100 | 0.4 percent |

## What the instrument costs

A read of the counter takes 594 ns and two reads with nothing between them see 0 bytes, so no offset is subtracted anywhere. The counter moved by 1,052,336 bytes for a 1 MiB array, which is the probe that every run makes before the timing. To see whether the reads change the call time they sit beside, I timed native SQL on the registered data in one JVM with passes alternating between the amended pass and the pass of the first registration (an on, off, off, on balance, 5 repetitions after a warm-up):

| Task | Median pass, with the reads over without | One repetition against another | Call time without the reads |
|---|---|---|---|
| t1 | 1.0204 (200 passes each) | 0.900 to 1.508 | 14.4 us |
| t4 | 0.9933 (80 passes each) | 0.973 to 1.028 | 1,777.2 us |
| t7 | 0.9292 (80 passes each) | 0.806 to 1.140 | 102.8 us |

The medians lie between 0.929 and 1.020, on both sides of 1, and the repetitions of one task differ by up to 61 percent on this laptop. So the check shows no large effect, and a small one would not show. The reads stay outside the timed window; the registered A/A control of the latency (`M_Z/M_S` within 0.97 to 1.03) is the guard on the mini, and it is unchanged.

## The study

The first copy of the study, `pg14-20261127-head` (`SHA256SUMS` sha256 `1b0ad898648e373a3d6397058b4235611a7c0d6fd39e43418869300a0a081bd4`), was copied to the mini and its smoke ran once, a rehearsal at a tiny load that is never a result, so its job id is used and nothing of it is read. The amended study is `pg14-20261127-head2`, generated by the same script from the same source tree plus this amendment, with the same engine jar (sha256 `7a9e87a383122f277cdf74bbf30d5e9177dfa0b3ba5b3a1984947c2f82673a1a`), the same wheel, the same data and the same pins. Its `SHA256SUMS` has sha256 `4b2fa5b0454c740120bca00da3e372604bd26b4b5e27f0c1e6b96a605cb4b03a`. Nothing of it has run on the mini: its smoke, its reference run and its timed run are still to be queued, in the same order, under the new name.

Before this amendment I ran the amended kit on my laptop only: the gates (`bash -n`, `compile`, `pyflakes`, the selftest, the verbatim check of the reused pg13 files), a rehearsal at the smallest scale, and one run at the registered scale for the control band above. None of it is a result.

## What I claim

Nothing yet. The claims are those of the registered readings, per task, after the run: for latency as registered, for memory those of the second reading above.
