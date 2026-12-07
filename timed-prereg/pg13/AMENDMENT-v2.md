Amendment to the pre-registration of this issue (the comment of 2026-11-23, above). I write it on 2026-11-24 and post it before the first run of version 2 starts, so no number of version 2 exists yet. That pre-registration says that every value in it changes only by my word and that a change makes it a new study. The engine and three statement texts change, so this is a new study, version 2 of the kit. Runs 1 and 2 stay posted as they are, and nothing in them is rerun or replaced.

## Why

Two things in the engine changed after the runs. Rule B of #38 is merged: a type with its own property `id` shows it as the column `id` and its record id as the column `rid`, so three statements of the kit no longer run as written. And #52 found that the traversal rule is slower than the plain hash join for a scan of all vertices (p2: J/C 2.595 in run 2, with O/J 0.415), and PR #53 changes the rule so that it walks only from a bound start. Version 2 repeats the three pairs on the engine as it is now, and runs the engine before and after PR #53 under the same kit, so that the effect of #52 on each pair is read against a baseline of the same host and the same statements.

## Baseline: runs 1 and 2

The table is read by script from the `verdict.json` of each run (the same files as the two comments above). J is the join with the traversal rule on, C is Cypher, O is the join with the rule off.

| Pair | J/C run 1 | verdict run 1 | J/C run 2 | verdict run 2 | O/C run 2 | O/J run 2 |
|---|---:|---|---:|---|---:|---:|
| p1 | not timed | NOT TIMED | 4.453 | OUTSIDE THE RANGE | 1207.517 | 271.150 |
| p2 | 2.682 | OUTSIDE THE RANGE | 2.595 | OUTSIDE THE RANGE | 1.077 | 0.415 |
| p3 | 1.323 | REPORTED, NOT CLAIMED | 1.290 | IN THE RANGE | 1.165 | 0.903 |

Both runs are on `132525868a`, before rule B and before PR #53. Version 2 uses two other commits and other names, so it is not a rerun of run 2: the tables are put next to each other and nothing is pooled.

## What changes

### 1. Names under rule B (fork #38)

In the table view of the engine, `person` has `rid` (the record id, text, a unique key) and `id` (the LDBC id, bigint, the primary key). `source_id` and `target_id` of `knows` hold record ids, so they join to `rid`. `knows` has no property `id` of its own, so its record id stays the column `id` (the fork's `idrule` corpus has the same shape: `idr-columns-edge`, `idr-left-join-count`). So `count(k.id)` of pair 3 counts edge records and is unchanged. The three join statements, with `<id>` the start person of pair 1:

```sql
SELECT q.id AS qid, q.name AS name, k.since AS since FROM person p JOIN knows k ON k.source_id = p.rid JOIN person q ON k.target_id = q.rid WHERE p.id = <id>
```

```sql
SELECT count(*) AS n, sum(q.age) AS age_sum FROM person p JOIN knows k ON k.source_id = p.rid JOIN person q ON k.target_id = q.rid
```

```sql
SELECT count(*) AS rows_n, count(k.id) AS edges_n, sum(q.age) AS age_sum FROM person p LEFT JOIN knows k ON k.source_id = p.rid LEFT JOIN person q ON k.target_id = q.rid
```

The Cypher statements are unchanged (Cypher has no `rid`). The PostgreSQL 18 reference tables mirror the new view with the same data: `person (rid text NOT NULL UNIQUE, id bigint PRIMARY KEY, name, age, city)`, and `knows` as before (`id text PRIMARY KEY, source_id, target_id, since`). The four TPC-H statements are untouched: the files of `queries/` have the sha256 of the registration, `LineItem` and `Part` have no property `id` (the record id of a type without one stays the column `id`), and no TPC-H statement names an `id` column. A script of the kit (`check_kit.py engine-side`) reads each of these names in the engine source at each pinned commit and checks that the four TPC-H texts of the fork's `tpch.tsv` at that commit are the same bytes as the files, which the fork's own test pins.

### 2. Plan gates under the bound-start rule (fork #52, PR #53)

The registration checks that the plan of the join has the traversal step with the rule on and not with it off. Under PR #53 a join walks only when its start is bound, so that check is rewritten per pair and per engine. What each gate asserts:

| Pair | Engine before PR #53 (study `base`) | Engine of PR #53 (study `head`) |
|---|---|---|
| p1 (`WHERE p.id = <id>`, a unique key) | rule on: `TRAVERSE`, and no note on any plan line | rule on: `TRAVERSE` with `[traversal: start bound by p.id ...]`, and no `HASH JOIN` |
| p2 and p3 (no bound start) | rule on: `TRAVERSE`, and no note on any plan line | rule on: no `TRAVERSE`, a `HASH JOIN` with `[hash join: no bound start]`, and the same plan as with the rule off once the notes (`[hash join: no bound start]`, `[index nested loop: no bound start]`) are cut out |
| all pairs, rule off | no `TRAVERSE`, a join, no note | no `TRAVERSE`, a join, no note |

The check runs before the timing of each pair and again before every batch of arm J and arm O, on the very statement that is timed, and arm O has to show the same plan text as the gate saw. A gate that fails makes its pair NOT TIMED, as before. I tested the gate functions offline against plan texts that the engine printed (the plans of run 2, and the plans in the body of PR #53): every case gives the expected answer, and each engine's plan is refused by the other engine's gate (`check_kit.py plan-selftest`).

### 3. The engine jars are built on the mini

Actions is disabled for `humemai/arcadedb` (the dispatch answers HTTP 422 and no run has started since 2026-11-23), so there is no CI jar for these commits. I built both jars on the mini with the recipe of the `build-and-package` job of `.github/workflows/mvn-test.yml`: Temurin JDK 21 (the workflow sets up `java-version: 21`, and `maven-compiler-plugin.release` of the pom is 21), the `./mvnw` of the source tree, `--batch-mode --errors --show-version`, `-DskipTests`. Differences from the job: only the engine module and what it needs (`-pl engine -am`), `package` instead of `install` (the jar is the same), no `-Pdocker` (that profile builds the distribution image and the engine does not depend on it), and the build number given by hand, because a source tree made by `git archive` has no `.git`. Each tree is the committed tree of its commit, extracted from a tarball made by `git archive`. The build ran in a container of the image below, on cores 12 to 17 at nice 19, with no Tower job running.

| Study | Commit | Source tree | Jar sha256 | Version the engine reports |
|---|---|---|---|---|
| `base` | `3ebb25e786d5bb2f5c69c3bb053a3b80d9d78e3a` | `8606becd0b6b2862878c94c85dc4b61ec2348275` | `aea237607d71e982c4c04cef7a68cbe170be5ff85de370421eacaaea7900bbab` | `26.12.1-SNAPSHOT (build 3ebb25e786d5/1795515497311/UNKNOWN_BRANCH)` |
| `head` | `8bac9613925ef1fb876e943789f65332f6ecdb9f` | `2f745fbb1cac70490548ab1db074d555d3747dd6` | `7a9e87a383122f277cdf74bbf30d5e9177dfa0b3ba5b3a1984947c2f82673a1a` | `26.12.1-SNAPSHOT (build 8bac9613925e/1795515701934/UNKNOWN_BRANCH)` |

I loaded each jar alone on the class path of a JVM of the same image, with a one-file program: `Constants.getVersion()` printed the string of the table, the language name is `postgresql`, the setting is `POSTGRESQL_TRAVERSAL_RULE` and the join memory cap reads 64 MiB when no property is set (the run sets 256 MiB).

Image of both builds: `eclipse-temurin@sha256:92a2a4d7a928d057e7bd999c418d66c26a34eb9a0442f3ab67721c3f88110b2d` (OpenJDK Runtime Environment Temurin-21.0.12+8 (build 21.0.12+8-LTS)), the Maven of the tree's wrapper: Apache Maven 3.10.1 (3afd8084b5629f80b97750906a719879ed4cd283). The command, for a commit with the first 12 hex `<c12>`:

```
./mvnw --batch-mode --errors --show-version -ntp -T 4 -Dmaven.repo.local=/work/m2/repository -Dmaven.buildNumber.revisionOnScmFailure=<c12> -pl engine -am -DskipTests clean package
```

The jar has the build number `<c12>` in its `arcadedb.properties`, and the run stops before any timing unless the running engine reports it as its build number, together with the checks of the registration (the sha256 of the jar, one engine jar in the arm, the code source of the engine classes). The jar of a build is not the jar of the CI, because the jar holds the build time. To check the recipe I built `132525868a` (the commit of runs 1 and 2) the same way and compared it entry by entry with the CI jar of that commit (sha256 `a604c6c14101f587637643fd8a19373017c4241a7da7e57142f0179af50174b5`, the jar of runs 1 and 2) by name and CRC. The CI jar has 4805 entries and the local jar has 4805. Entries with the same name and the same CRC: 4804. Entries with the same name and another CRC: 1. Entries only in the CI jar: 0, only in the local jar: 0. All 4797 class files of the CI jar have the same CRC in the local jar. The entries that differ or are on one side only: `com/arcadedb/arcadedb.properties`. The two commits differ in `engine/src/main` in `GlobalConfiguration.java` and `JoinPlanner.java` only, so the Cypher code is the same in both engines.

### 4. Two studies, one kit

The kit is generated once into two study folders, the same code in both (the script checks that the files are byte for byte equal) and each with its own `SHA256SUMS`, which `run_ab.sh` checks. They differ only in `config.env`: the engine commit, the jar sha256 and the traversal model of the plan gates. On the mini they are `pg13-20261125-base` (engine before PR #53, model `all-starts`) and `pg13-20261125-head` (engine of PR #53, model `bound-start`). Each study has its own rehearsal, PostgreSQL 18 reference and timed run (`pg13-smoke`, `pg13-ref`, `pg13-main`), on lane `compare1`, one lane at a time. The base runs first and the head after it, back to back. I do not interleave the two engines, because one JVM holds one jar.

Each timed run is read alone, by the decision rule of the registration. The two timed runs are then put side by side by script (`read_cross.py`): the medians of the four arms in both studies and the ratio head / base of each arm. The Cypher arm is the control row between the studies: its code is the same in both engines, so if C head / C base is outside 0.90 to 1.10 I list it and make no statement of effect for that pair. No threshold is added, and no pooled ratio.

## What stays

- The three questions, the four TPC-H statements (the files and their sha256 above in the registration), the three pairs and their Cypher texts, the scale, the PostgreSQL 18.6 reference image, the host, the lane `compare1`, the class `paired_ab`, the JVM (the JRE of the wheel `arcadedb-jvm==26.11.1.post4`, `-Xmx8g`, two processors), and the join memory cap of 256 MiB.
- The arms J, C, O and Z, 200 start persons for pair 1 and 3 calls for pairs 2 and 3, one warm-up round and 5 measured rounds, the order of the arms, and the comparison of answers as multisets (including the exact integer that breaks ties, fork #51).
- The validity checks and what the post contains, as registered.

## The registered reading, unchanged

For each pair of each study separately, with `M_a` the median over rounds 1 to 5 of the figure of arm `a`: the A/A control `M_Z / M_C` has to lie between 0.97 and 1.03, else the pair is not readable. `R = M_J / M_C` at most 1.3 is in the range, above 1.3 and at most 2.0 is reported, not claimed, and above 2.0 is outside the range, reported with its plan. A pair whose answers or whose plan gate fail is NOT TIMED and is reported with the failing comparison. A run that is void (an A/A control out of band, a failed gate, a lane halt, or lane evidence that breaks the rules of the registration: mode `solo`, foreign CPU at most 0.25 cores, throttled time at most 1 percent) reports no figure and is rerun unchanged. A run that is read is final. A pair outside the range is reported with its plan and never dropped, and every comparison whose median ratio is below 0.90 or above 1.10 is listed with the control rows (`O/J`, `O/C`, `Z/C`).

I claim no result in this amendment. Question 3 for the engine of PR #53 is answered by the `head` run alone, and the `base` run is its baseline.
