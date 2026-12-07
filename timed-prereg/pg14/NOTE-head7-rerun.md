# Before the rerun of the void pg14 head6 study: `pg14-20261128-head7` (written 2026-11-25, before any run of it)

I write this before any run of the study it names. The head6 run is void by the registered rule (its timed run was beside another lane job and was throttled above the limit), so no figure of it is read, and I repeat it as the rule asks.

- The study is head6 unchanged: the same files (`SHA256SUMS` sha256 `0c69fd72c032cb6bae69580c9b109f5397a4728ede4db33d11440e46750a39d1`), the same engine and jar, the same turns and rounds, under the new name `pg14-20261128-head7`, on `compare1`: rehearsal, PostgreSQL 18 reference, timed run.
- Nothing else runs on the host while it runs: I queue it only when every other lane is idle, and I queue nothing else until it ends. If the lane record shows another lane job beside the timed run, or throttling above the registered limit, the run is void again by the same rule.
- The batch insert `t9`: the timing amendment says that a miss of its control is not repeated unchanged. A void run is not a reading, so head7 reads `t9` by the registered rule like every task. If its control misses in this run, I report `t9` as not readable and do not run it unchanged again.

I claim nothing here.
