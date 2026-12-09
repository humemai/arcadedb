# Part 4: agent-written statements and fixed shapes (rule written 2026-12-09, before any timing of this part was read)

## What is selected, by rule

Source: the `calls` of the runs of the `pg` arm (the `postgresql` language, an LLM agent writing the statements) in the runs files given to `select_statements.py`. The first version reads `pg-llm-arm-20261123/results-phase5/runs.jsonl`. The phase 6 rerun in that folder adds runs files; the same script, run with the new file as one more argument, refreshes the list. Phase 4 is not read: it ran on another data set (persons with `birthYear`), which this part does not load.

1. A call counts only when `ok` is true. A call that errored is never selected.
2. A call text is split on semicolons outside quotes and parentheses; each piece is a statement.
3. A statement is selected when, with string literals removed, it contains a `JOIN`, a subquery (`(` then `SELECT`), a `WITH` at its start, a window function (`OVER (`), `ON CONFLICT`, a jsonb operator (`->`, `->>`, `#>`, `@>`) or a vector operator (`<->`, `<=>`, `<#>`). The class of each hit is recorded; one statement may have several. A join written as a comma list is not detected (a stated limit).
4. Dedupe key: whitespace collapsed, keywords lower-cased, string literals replaced by `?`, numbers replaced by `?`. The first original text in file order (run, then call index, then piece) is kept; a later statement with the same key is dropped (counted).
5. Kind: a statement that starts with `SELECT` or `WITH` and has no `INSERT`, `UPDATE` or `DELETE` keyword outside literals is a read. Everything else is a write.
6. Cap: per task id at most K = 3 reads and at most 3 writes, by first occurrence; over all, at most 60 reads and 40 writes, by first occurrence. Both numbers are fixed here and do not change after the list is printed.
7. Reads are timed (P and R) after answer parity. Writes are parity only in this version: each runs once on a fresh load of the seed, in both systems, and the answer rows and the table after it must be equal. They are never timed.
8. Task final statements (for S and C): for a task id that has a successful pg run, a successful `sql` run and a successful `cypher` run in the files, the last `ok` read statement of the first successful run of each arm (file order) is that arm's task statement. A statement counts as a read when it starts with `SELECT`, `WITH` or `MATCH`. The task statement of the pg arm is timed as P (and its text on PostgreSQL 18 as R), the other two as S and C, with Z = S again as the A/A control. A ratio is printed only when the answers agree as multisets of cell values (column names ignored for S and C) and Z/S lies between 0.97 and 1.03.

`statements.json` carries the rule version, the sha256 of each runs file read, and the provenance of every statement (run key, task, call index, piece). Its sha256 is in the kit's `SHA256SUMS` and in the PREREG; the run refuses a changed file.

## Fixed shapes (hand-written, labelled, not agent statements)

`fixed_shapes.json` holds a short hand-written list for shapes agents use and the selection may miss: window functions with a frame, a running window over a CTE, `string_agg`, `array_agg`, a jsonb operator, a filtered vector nearest-neighbour query joined to a table, and `ON CONFLICT` upserts. They run on the tables of the engine's `docs/postgresql-examples.md` at the pinned commit (persons and memories), loaded by the schema and data blocks of that page. Each statement runs UNCHANGED on PostgreSQL 18 first. The parity table says ran and equal, ran but differ, or refused with the error, in each system. A statement is never rewritten to make it run; one that is refused or differs is reported and not timed. The vector shapes need the `vector` type: part 4 uses its own PostgreSQL image, `pgvector/pgvector:pg18` (the image the examples page uses), pinned by digest `pgvector/pgvector@sha256:63e9cea029fb69c2afb405eadc3e39e40d0619028d7745d203c04fd3352d3f2d` (PostgreSQL 18.7).

## How a statement is timed

A turn is `calls` calls of one statement in one arm (200). One warm-up round, then 5 measured rounds, arms in the notes' rotation (`pg13lib.arm_order`), S and Z alternate in blocks of four (`abba`). Every call is timed on its own; p50 and p99 are taken over the 1,000 calls of the 5 measured rounds, and the median of round means is the ratio's basis, as in pg13. Scans (more than 1,000 rows) also print rows per second.

## Memory, in separate repetitions

After the timed run, the same statements run again for 5 passes per arm with the counters on: JVM heap peak is the sum of the peaks of the heap memory pools (`MemoryPoolMXBean`, `resetPeakUsage` before the arm, `getPeakUsage` after), process peak RSS is `VmHWM` of `/proc/self/status` after writing `5` to `/proc/self/clear_refs` (reset), and for PostgreSQL 18 the container's `memory.peak` of its cgroup (it includes the tmpfs data of the database; the idle value before the pass is printed beside it). No counter is read in the timed rounds, so the timed figures carry no cost of it; the cost of the counter reads (one JMX call and one file read per arm) is measured in the smoke and printed.
