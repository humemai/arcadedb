Pre-registration of the run for this issue, written on 2026-11-23, before any number exists. It fixes the questions, the statements, the scale, the engine, the host, the repetitions, and the rule that turns the numbers into a verdict. Every value below changes only by my word, and a change makes it a new study.

## The three questions

1. Do the four TPC-H statements run unchanged in the new language? A statement that needs an edit counts as failed, and the report names the construct that failed.
2. Does each answer equal PostgreSQL 18's on the same rows, as a complete multiset? One differing row, or one duplicated row, is a failure.
3. Does a join that an edge supports cost about what the equivalent Cypher traversal costs? The range that counts is a ratio of medians of at most 1.3 (question 25 of #1), measured on three pairs of a join statement and its Cypher `MATCH`.

## The statements

The four TPC-H texts are files, so no byte is retyped here.

| Query | Text |
|---|---|
| Q1, Q6 | `Q1_DUCK` and `Q6_DUCK` in `experiments/l1_tpc.py` of `humemai/mmdbbench` at `210daa6b805f57fbe7079284204a588be01f4b8d`, the texts the lane's PostgreSQL arm runs, byte for byte (a check on the laptop compares the file with that source before the kit goes to the mini, and the file's sha256 is written into the run's `env.txt`) |
| Q14, Q19 | the TPC-H specification text with its default values (Q14: date 1995-09-01; Q19: Brand#12, Brand#23 and Brand#34 with quantities 1, 10 and 20), the statement column of `engine/src/test/resources/postgresql/corpus/tpch.tsv` of the fork at `132525868a0956b962f60466c5c50b485ee1f308`, decoded (the file escapes a line feed, a tab, a carriage return and a backslash) and copied into the run folder unchanged; their sha256 is written into the run's `env.txt` |

The four files are the four statements of that same file at that commit, and the sha256 of each file equals the one that the fork's own `TpchCorpusFileTest` pins (a script of the kit checks it before the run). The run strips the line feeds at the two ends of a text before it sends it, and touches nothing inside.

| File | sha256 |
|---|---|
| `q01.sql` | `c3c4809b5ddfdabaaf5ca616a9de1eddb800ba11bc9b87d2bbf82e0011d8f67f` |
| `q06.sql` | `76c66232337bdaa2665b5fb45c98d381b347692eb591c466d45a71767020beb4` |
| `q14.sql` | `16b3f1c3c228940e553f3c6a1ad80807ad5ab90eab4f49e34e844c6ae8d66845` |
| `q19.sql` | `6b7fba1576d32ab92988b9c06662f2b9f0fd071976f6185a67de2b60d60ba84e` |

The lane's load has no `l_shipinstruct` and only two `part` columns, so the load is extended and no query is edited: `lineitem` gets `l_shipinstruct`, and `part` gets `p_brand`, `p_type`, `p_size` and `p_container`. `l_shipdate` is a `DATE` in both systems, as in the lane's PostgreSQL arm. The ArcadeDB types are named `LineItem` and `Part` as in the lane, so the identifier-case rule of #1 is part of what runs. Indexes are the lane's: a hash index on `Part (p_partkey)` and a sorted index on `l_shipdate`.

The three pairs run on the social network graph of the graph lane (`experiments/ldbc_snb.py`): `Person` with `id`, `name`, `age` and `city`, and `KNOWS` with `since`, loaded by copies of the lane's own generators (a check compares their source with the file). `KNOWS` declares its endpoint tables in its custom metadata, as decided in #1. All three follow the stored direction of `KNOWS`, and each start id is an integer literal in both languages, because neither arm binds a parameter. In the relational view `id` is the record id as text, and the `Person` property `id` shows as `id_`.

Pair 1, one hop from one vertex, for each of 200 start persons (the seed 777 of the graph lane, drawn among the persons that have at least one outgoing `KNOWS`; `<id>` is the start):

```sql
SELECT q.id_ AS qid, q.name AS name, k.since AS since FROM person p JOIN knows k ON k.source_id = p.id JOIN person q ON k.target_id = q.id WHERE p.id_ = <id>
```

```cypher
MATCH (p:Person)-[k:KNOWS]->(q:Person) WHERE p.id = <id> RETURN q.id AS qid, q.name AS name, k.since AS since
```

Pair 2, one hop from all vertices with an aggregate:

```sql
SELECT count(*) AS n, sum(q.age) AS age_sum FROM person p JOIN knows k ON k.source_id = p.id JOIN person q ON k.target_id = q.id
```

```cypher
MATCH (p:Person)-[k:KNOWS]->(q:Person) RETURN count(*) AS n, sum(q.age) AS age_sum
```

Pair 3, one hop with a `LEFT JOIN`:

```sql
SELECT count(*) AS rows_n, count(k.id) AS edges_n, sum(q.age) AS age_sum FROM person p LEFT JOIN knows k ON k.source_id = p.id LEFT JOIN person q ON k.target_id = q.id
```

```cypher
MATCH (p:Person) OPTIONAL MATCH (p)-[k:KNOWS]->(q:Person) RETURN count(*) AS rows_n, count(k) AS edges_n, sum(q.age) AS age_sum
```

The aggregates are single rows on purpose, so that the time measured is the hop and not a `GROUP BY` of either language. The statements go through `db.query("postgresql", ...)` and `db.query("opencypher", ...)`.

## Scale

TPC-H scale factor 1 (6,001,215 `lineitem` rows and 200,000 `part` rows). The graph lane's `sf1` corpus (9,892 persons and 180,623 friendships; the run records the counts it loaded and refuses a load that stored fewer rows than it streamed). No other scale.

## Engine, JDK, host, lane

- Engine: `humemai/arcadedb` at `132525868a0956b962f60466c5c50b485ee1f308`, the head of `feat/postgresql-prototype` after #8, #9, the TPC-H queries (#30), the capability matrix (#37), `information_schema` (#27), pgvector (#24) and agent-fit (#34) are merged (the merge of PR #32). The jar is the `arcadedb-engine` jar of the fork's own CI build of that commit, sha256 `a604c6c14101f587637643fd8a19373017c4241a7da7e57142f0179af50174b5`. The run replaces the engine jar of a copy of the published `arcadedb-jvm==26.11.1.post4` package with it, checks the copy holds exactly one engine jar, and reads back from the running JVM that the engine classes and the `postgresql` language class come from that jar.
- Join memory: the JVM property `arcadedb.postgresql.joinMemoryMb` is 256 (MiB). It is the setting that PR #30 added for this run: a join keeps its build side in memory and stops with SQLSTATE 53200 above a cap, whose default is 64 MiB. By the engine's own estimate the build side of Q14 and Q19 at scale factor 1 (the rows of `part`) is about 95 MiB, so under the default those two statements would stop. The cap is the same for every statement and every arm, it changes no answer and no plan, and the run reads it back from the JVM before any timing.
- JDK: the JRE that ships in that wheel, one JVM for the whole run, `-Xmx8g` (the lane's heap for TPC-H scale factor 1), no `-Xms`, `txWalFlush=0` as in the lane. The run reads back the JVM's version, its processor count (it must be 2) and its heap, and records them.
- Reference: PostgreSQL 18.6, the image of the lane's own PostgreSQL arm (`postgres@sha256:9770878138a2e83abcb10856d30cc3f24dae0d317bb956db6ab9159de6c3c80d`), defaults and `synchronous_commit=off`, in a container pinned to the lane's two cores.
- Host and lane: the mini, lane `compare1` (cores 0 and 2), class `paired_ab`, one lane at a time and nothing beside it. The run refuses to start unless its allowed cores are exactly the lane's two.
- Order: a rehearsal at a tiny load first (never a result), then the PostgreSQL 18 reference run (answers and reference times), then the timed run.

## Repetitions and interleaving

One JVM holds the graph, and the four arms of each pair run in it, alternating within every round:

| Arm | What runs |
|---|---|
| J | the join statement, with the traversal rule on |
| C | the Cypher statement |
| O | the join statement, with the traversal rule off (the control: what the rule is worth) |
| Z | the Cypher statement again (the A/A control) |

A round is one pass over the three pairs. In a pair, an arm's turn is a batch of calls: 200 calls for pair 1 (one per start person, the same 200 in every arm and every round) and 3 calls for pairs 2 and 3. The figure of an arm in a round is the mean wall time of one call of its batch, from the call of `db.query` until the result is drained (`count()`, which reads every row in the JVM and builds nothing in Python). The order of the four arms in a round follows the notes' rule (the arm string rotated by half the round number, reversed on odd rounds), so each pair of arms meets in both orders. Round 0 is the one warm-up and is never read. Rounds 1 to 5 are measured, so n = 5. The number of rounds is fixed now, and I do not add rounds after seeing numbers. `ab.py` needs seven clean pairs for a bootstrap interval, which five rounds cannot give, so the verdict is the rule below, on the ratio of medians, and the five per-round ratios are printed beside it.

The four TPC-H statements are timed in the same way in one more section: one warm-up round and five measured rounds, each round running the four statements once each, in the prototype only. The PostgreSQL 18 times come from the reference run, a separate run, not interleaved with the prototype, so the ratio of the two is a reference point and carries no threshold.

## The decision rule

For each pair separately, with `M_a` the median over rounds 1 to 5 of the figure of arm `a`:

| Quantity | Rule |
|---|---|
| A/A control | `M_Z / M_C` has to lie between 0.97 and 1.03 (the benchmark's standing band), else the pair is not readable and gets no verdict, and its numbers are still printed |
| Ratio | `R = M_J / M_C` |
| In the range | `R` at most 1.3 |
| Reported, not claimed | `R` above 1.3 and at most 2.0 |
| Outside the range | `R` above 2.0, reported with its plan |

There is no pooled ratio of the three pairs, and a pair that is outside the range is reported with its plan and never dropped. A run that is void (an A/A control out of band, a failed gate, a lane halt, or lane evidence that breaks the rules under validity below) reports no figure and is rerun unchanged. A run that is read is final: I do not rerun it to get another verdict, and the `1.3 to 2.0` band stays "reported, not claimed".

## Validity, checked by the run before and during the timing

- The engine in force is the one named above: jar sha256, one engine jar in the arm, the code source of the engine classes and of the `postgresql` language class, the Python package is the arm's copy, the JVM sees two processors and an 8 GiB heap, and the join memory cap reads back as 256 MiB.
- The answers are equal as multisets before any timing, for every statement: the join with the rule on against Cypher, the join with the rule off against Cypher, the join against PostgreSQL 18, and Cypher against PostgreSQL 18. Integers, text and `NULL` have to be identical, a duplicated row counts, and floating point cells match to 9 significant digits. A pair whose answers differ is not timed, and the differing statement is reported. A TPC-H statement that fails or differs is not timed, and the construct is named.
- The PostgreSQL 18 reference ran the same statement bytes first, on the same rows (the same files, the same caps), and the run refuses a reference made with other caps or other texts.
- `EXPLAIN` of the timed statement shows the traversal step with the rule on and not with it off. The check reads the execution plan of the very statement that is timed, before every batch of arm J and arm O, and the setting is read back.
- All four arms return the same number of rows in every round of a pair.
- The loads stored every streamed row, the ship date arrived as a `DATE`, and the edge type's declared endpoints read back.
- After the run I read the lane's evidence file: the run is void if the lane mode is not `solo`, if the foreign CPU on the lane's cores is above 0.25 cores, or if the throttled time is above 1 percent of the run's wall time.

## What I read, and how

For every pair I read the table of the four arms with their five rounds, the five per-round ratios, and the verdict. Then I list every comparison whose median ratio is below 0.90 or above 1.10, whatever its verdict, with the control rows (`O/J`, `O/C`, `Z/C`) in the same table, because a verdict that is weak can hide a large ratio. The scripts compute every number in the report, and I paste them, so no number in the post is typed.

## What the report contains

- The engine commit, the jar sha256, the JVM's version, heap and processor count, the lane, and the lane evidence.
- Question 1: for each of the four statements, ran unchanged or failed, with the named construct.
- Question 2: for each statement, equal or different, and the parity corpus of #2 with its expected-failures list printed, taken from the CI run of that commit.
- Question 3: for each pair the four medians, `R`, the per-round ratios, the A/A ratio, the verdict by the rule, the plan of the join with the rule on and off, and `O/J`, which is what the rule is worth.
- For the TPC-H statements, the prototype's median and range, and PostgreSQL 18's median, as reference points.

## What may be claimed

- Relative numbers measured on the compare lane: `R` of each pair, `O/J`, and the parity facts.
- Absolute query times only as reference points, each labelled "measured on a 2-cpu compare lane". They are not comparable to the rows of the benchmark pages, which come from the 12-core solo lane.
- Nothing about other engines, nothing from the rehearsal, no pooled ratio, no claim for a pair whose A/A control is out of band, and no conclusion about what to propose upstream.

## Not in this run

Tuning of either language, other engines, writes, the LLM question set, other scales, the undirected form of the pairs (the graph lane asks undirected, these pairs follow the stored direction in both languages), and `EXPLAIN ANALYZE`.
