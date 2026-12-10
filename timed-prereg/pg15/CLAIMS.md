# Proposed queue_add claims (not queued; the owner reviews PREREG.md first)

Amended 2026-12-10 before claim 2 (`AMENDMENT-side-by-side.md`): claims 2 to 7 on `compare1` (chain A), claims 8 to 17 on `compare3` (chain B), the two chains at the same time, each one claim at a time in this order; not exclusive, and no other mini lane runs a claim meanwhile. The text below is as registered.

All: host `mini`, lane `compare1`, `issue` `humemai/arcadedb#13`, `memory_gb` 12 (the compare lane's cap, as head8). The study folder is copied to `~/humem-drill/repros/<study>/` after the build and the pins (steps in `RUN-ORDER.md`). One claim at a time; read the previous result before the next claim; nothing else on any mini lane while a timed job runs. A job id is never reused. `est_hours` are estimates from head8 (pairs 0.1 h), head7 (core 0.5 h timed), and the SF1 loads; the TPC-H ones depend on the parity table and are an upper guess.

| # | study | out | cell_class | est_hours | note |
| ---: | --- | --- | --- | ---: | --- |
| 1 | `pg15-pairs` | `pg13-smoke` | compute | 0.1 | fork humemai/arcadedb#13 pg15 kit, engine b16ee4ce0a: rehearsal of pairs 1 to 3 at a tiny load with a PostgreSQL 18.7 reference, never a result |
| 2 | `pg15-pairs` | `pg13-ref` | bw_heavy | 0.2 | same kit: PostgreSQL 18.7 reference answers and times, loads TPC-H SF1 and the SNB graph |
| 3 | `pg15-pairs` | `pg13-main` | paired_ab | 0.3 | same kit: the timed run, pair 1 join against openCypher, pairs 2 and 3, Q1 Q6 Q14 Q19 |
| 4 | `pg15-tpch22` | `pg15t-smoke` | compute | 0.2 | pg15 kit part 1: rehearsal of the 22 TPC-H queries at scale 0.01, never a result |
| 5 | `pg15-tpch22` | `pg15t-ref` | bw_heavy | 1.0 | part 1: PostgreSQL 18.7 answers the 22 queries at SF1 (timeout 600 s each), times those under 300 s |
| 6 | `pg15-tpch22` | `pg15t-parity` | compute | 1.0 | part 1: NOT TIMED parity of the 22 queries on the `postgresql` language (equal, differ, refused, timeout) |
| 7 | `pg15-tpch22` | `pg15t-main` | paired_ab | 1.5 | part 1: timed run of the queries that parity lists equal, memory and join-cap passes |
| 8 | `pg15-core` | `pg14-smoke` | compute | 0.1 | pg15 kit part 3: rehearsal of the nine core tasks, never a result |
| 9 | `pg15-core` | `pg14-ref` | bw_heavy | 0.3 | part 3: PostgreSQL 18.7 reference for the nine tasks |
| 10 | `pg15-core` | `pg14-main` | paired_ab | 0.6 | part 3: the timed run, P against S with A/A control, Z, C |
| 11 | `pg15-dist` | `pg15d-smoke` | compute | 0.15 | pg15 kit distributions and memory: rehearsal, never a result |
| 12 | `pg15-dist` | `pg15d-ref` | bw_heavy | 0.5 | PostgreSQL 18.7 percentiles and server memory of the core tasks |
| 13 | `pg15-dist` | `pg15d-main` | paired_ab | 0.75 | percentiles, throughput, peak heap and RSS of the core tasks, own repetitions |
| 14 | `pg15-dist` | `pg15d-extra` | compute | 0.35 | idle footprint with and without the `postgresql` language, join memory against the cap |
| 15 | `pg15-agent` | `pg15a-smoke` | compute | 0.1 | pg15 kit part 4: rehearsal of agent statements and fixed shapes, never a result |
| 16 | `pg15-agent` | `pg15a-ref` | bw_heavy | 0.3 | part 4: PostgreSQL 18.7 (pgvector image) answers and times |
| 17 | `pg15-agent` | `pg15a-main` | paired_ab | 0.8 | part 4: timed P against R, S and C where the task has them, memory passes |

Total about 9.1 h of mini time if every job runs once. Claims 5 to 7 are read in order: the parity result (claim 6) is the one the owner asked for first; claim 7 times what claim 6 lists as equal.
