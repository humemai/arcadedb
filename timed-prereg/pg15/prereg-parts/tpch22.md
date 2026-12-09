# Part 1: all 22 TPC-H queries, unchanged (study folder `study/pg15-tpch22`)

## Question

Which of the 22 TPC-H queries run unchanged on the `postgresql` language of the engine and give the answer of PostgreSQL 18, at scale factor 1, and what do the ones that do cost against PostgreSQL 18 on the same two cores. Nothing is rewritten to make a query run: a query that is refused is reported with the engine's error, a query that differs is reported with the first differing row.

## Statements and data

- The text of each query is the file `queries/qNN.sql`, sent as it is (stripped of outer whitespace) to both systems. Q01, Q06, Q14 and Q19 are the four files of the pg13 head8 kit (the fork corpus `tpch.tsv`, byte for byte); the other 18 are the texts of `tpch_queries()` of the DuckDB TPC-H extension, version 2.0.1, which are the 22 queries with the validation parameters of the specification (Q15 is written there with a `WITH` clause, not a view). `queries/SOURCES.txt` lists the sha256 of every file and its source. I did not look at which of them the engine runs before fixing this list.
- Data: the eight tables of the lane's TPC-H files `sf1_<table>.parquet` on the mini (`~/bench-data/tpch`), every column. Decimals are loaded as `DOUBLE`, dates as `DATE` (the pg13 way); the file sizes and sha256 go into `env.txt`. Indexes, the same on both sides: a primary key (PostgreSQL) or a unique hash index (engine) on the single-column key of `region`, `nation`, `supplier`, `customer`, `part`, `orders`, and an index on `lineitem (l_shipdate)`. No other index or statistic setting: PostgreSQL runs `ANALYZE` after the load, the engine has no equivalent.
- Table names are lower case, as the queries write them. The join memory cap is 256 MiB (JVM property `arcadedb.postgresql.joinMemoryMb`, the pg13 value), one JVM with an 8 GiB heap, two cores.

## Three jobs, one order

1. `pg15t-ref`: PostgreSQL 18.7 loads the tables and runs the 22 queries once each (statement timeout 600 s; an error is that query's answer). A query whose answer took at most 300 s is timed (one warm-up round and 5 measured rounds, one call per round); the container's memory is sampled in separate passes (the peak of the cgroup `memory.current` minus its level before the query; the data directory is on tmpfs, so the level includes it).
2. `pg15t-parity` (not timed): the engine runs each query once, in the order of PostgreSQL's answer time (fastest first; the queries PostgreSQL did not answer last), and each is classed `equal` (the rows are a multiset equal to PostgreSQL's: same row count, same column names, integers, text and NULL identical, floating point cells equal to a relative 1e-9), `differ`, `refused` (an error, with its text, and SQLSTATE where it has one), `timeout` (no answer in 900 s; the thread cannot be cancelled, so the rest are `not-run`), or `no-reference` (PostgreSQL itself gave no answer). The table of 22 rows is the first result of this part. A query that the registered join memory cap of 256 MiB refuses with SQLSTATE 53200 (`out of memory`) is classed `refused` and keeps that class; for information the same text is run once more at a cap of 1024 MiB and that outcome is printed beside it (`retry`), then the cap is put back to 256. Only the class at 256 MiB decides what is timed.
3. `pg15t-main`: loads again, runs every query that the parity file lists as `equal` once more and times those that are still equal: arms `P` (the language `postgresql`) and `Z` (the same text again, the A/A control), one call each per round, the order of the two alternates by round, one warm-up round (round 0, never read) and 5 measured rounds. Then, after the timed rounds and in separate passes whose times are not read: the peak heap (sum of the heap pools' peaks after a reset; garbage is in it), the peak process RSS (`VmHWM` after a reset) and the smallest join memory cap among 1, 4, 16, 64, 256 and 1024 MiB under which the query runs (the engine has no peak counter for the join memory, so this is an upper bound; a statement that stops with SQLSTATE 53200 at 256 shows as a refusal in the parity job).

## What is read

- `M_a` is the median over the 5 measured rounds of the one call of arm `a`. The control `M_Z / M_P` has to lie between 0.97 and 1.03, else that query is NOT READABLE (the number is printed). 5 calls give no p99; the p50 is the median and the largest round is printed.
- `P/R` (R is PostgreSQL 18 over a socket in another process, a reference point) has no threshold and no verdict. A comparison outside 0.90 to 1.10 is listed with its control rows, as in pg13. Memory and the join cap are figures, never verdicts.
- A query that is refused, differs or times out is part of the result and stays in the table of 22 rows. No query is dropped.

## Validity

The rules of pg13 apply word for word to `pg15t-main`: after the run I read the lane's evidence file; the run is void if the lane mode is not `solo`, if the foreign CPU on the lane's cores is above 0.25 cores, if the throttled time is above 1 percent of the run's wall time, if the run was halted, or if a gate failed. A void run reports no figure and is rerun unchanged under a new study name; a run that is read is final. The parity table is not timed, so lane evidence does not decide it, but a gate failure (engine, jar, pinned commit, load) voids it too.

## What I claim

Nothing beyond the table: which queries are equal, differ or are refused, and for the equal ones the times above, from one JVM on two cores of one machine.
