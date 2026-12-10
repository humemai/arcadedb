# Amendment: pair 1 again on the mini, on engine `64c15afea0` (study `pg13-20261129-head8`)

Question 3 of this issue asks whether a join that an edge supports costs at most 1.3 times the equivalent Cypher traversal. I will measure it again on the mini on a newer engine, by the registered rule, mainly because of pair 1 (the one-hop join). I write this on 2026-11-26 and post it before the first run of the new study starts, so no number of it exists yet. It changes the engine of the head study. The registration says that a change makes a new study, so this is a new study of version 3 of the kit.

**Why.** The mini's verdict of record for pair 1 is `J/C` 1.537 on `be7a50af9f` ([head4](https://github.com/humemai/arcadedb/issues/13#issuecomment-7152317110)): reported, not claimed. #116 and #117 then cut planning work in that call. On my laptop `J/C` went from 1.547 to 1.350 with #116 ([result](https://github.com/humemai/arcadedb/issues/13#issuecomment-7167293332)) and from 1.350 to 1.211 with #117 ([result](https://github.com/humemai/arcadedb/issues/13#issuecomment-7167889923)). Laptop figures are relative only and do not decide question 3. I have no reading of this engine on the mini.

| item | head4 | this study |
| --- | --- | --- |
| engine commit | `be7a50af9f` | `64c15afea0` |
| jar sha256 | `e931d4c09e4d` | `0a77433719ef7f549b5f7e6d068a940ecdf31fcfd41edb7fecfc3492d4fb769b` |
| study `SHA256SUMS` sha256 | `79bc6a3e42ad` | `047d3f1d3a28164332dd3f3640f37d43bd0e2eef63d0e9640e01a828f1bac88a` |
| host, lane, classes | mini, `compare1`; `compute`, `bw_heavy`, `paired_ab` | the same |

**What is read, unchanged.** For pair 1, `J/C` is the median over rounds 1 to 5 of the mean call time of the join, over the same median for Cypher. It is in the range at 1.3 or less, and it is readable only if the A/A control `Z/C` is from 0.97 to 1.03. A control outside the band on one pair leaves that pair without a verdict and does not change the readings of the other pairs. The decision rule, the validity rules, what voids a run, the statements, the data, the PostgreSQL 18.6 reference, the arms and their order, the long turns of pair 1, the rounds, and the JVM and its settings are those of version 3, word for word.

**What runs.** `pg13-smoke`, `pg13-ref`, and then `pg13-main`, one at a time. The whole kit runs, with pairs 2 and 3 and the four TPC-H statements, because a round of the registered design is one pass over the three pairs. Pairs 2 and 3 are read by the same rule, so question 3 is read on one engine.

The earlier studies and their readings stay as measured. Nothing is pooled with them or with the laptop runs, and a comparison with them has no threshold. I claim no result in this amendment.

<details><summary>The registered rule, quoted</summary>

> For each pair of each study separately, with `M_a` the median over rounds 1 to 5 of the mean call time of arm `a` in that round: the A/A control `M_Z / M_C` has to lie between 0.97 and 1.03, else the pair is not readable. `R = M_J / M_C` at most 1.3 is in the range, above 1.3 and at most 2.0 is reported, not claimed, and above 2.0 is outside the range, reported with its plan. A pair whose answers or plan gate fail is NOT TIMED. A run that is void (an A/A control out of band, a failed gate, a lane halt, or lane evidence that breaks the rules of the registration) reports no figure and is rerun unchanged. A run that is read is final. A pair outside the range is reported with its plan and never dropped, and every comparison whose median ratio is below 0.90 or above 1.10 is listed with the control rows. Neither band is touched.

> After the run I read the lane's evidence file: the run is void if the lane mode is not `solo`, if the foreign CPU on the lane's cores is above 0.25 cores, or if the throttled time is above 1 percent of the run's wall time.

</details>

<details><summary>Engine, build, folder, and plan check</summary>

| pin | value |
| --- | --- |
| commit | `64c15afea0bc7711d52d64ecaf853c1455a58b0d`, branch `feat/postgresql-prototype` |
| source tree | `c61a5143bbe2b82c6e9e2e746b9fd2513a27c9d8`, the same tree as `9510c7ce27`, the head of #117 that my second laptop run measured |
| jar | `arcadedb-engine-26.12.1-SNAPSHOT.jar`, 12,459,173 bytes, sha256 `0a77433719ef7f549b5f7e6d068a940ecdf31fcfd41edb7fecfc3492d4fb769b`, under `~/engine-builds/pg13/64c15afea0bc7711d52d64ecaf853c1455a58b0d/` on the mini |
| version it reports | `26.12.1-SNAPSHOT (build 64c15afea0bc/1795668560837/UNKNOWN_BRANCH)` |
| build image | `eclipse-temurin@sha256:92a2a4d7a928d057e7bd999c418d66c26a34eb9a0442f3ab67721c3f88110b2d` (JDK 21) |

The jar is built on the mini with the recipe of version 2: the committed tree only (`git archive`) and this command in the image above.

```
./mvnw --batch-mode --errors --show-version -ntp -T 4 -Dmaven.repo.local=/work/m2/repository -Dmaven.buildNumber.revisionOnScmFailure=64c15afea0bc -pl engine -am -DskipTests clean package
```

Compared by entry name and CRC with the jar that the fork's CI built from the same tree (run 45650478948): 4973 entries on each side, all 4965 class files equal, and only `com/arcadedb/arcadedb.properties` differs.

Between `be7a50af9f` and `64c15afea0` the branch took 18 merged pull requests: #95, #97, #96, #99, #104, #101, #103, #105, #107, #108, #109, #111, #112, #113, #114, #115, #116, #117. A difference from head4 is the effect of all of them together, and I assign it to none. One of them touches a setting of this run: #114 makes the join memory cap also cap the groups of a `GROUP BY`. The value stays 256 MiB.

The folder is the version 3 head folder (`SHA256SUMS` sha256 `0b0742b155303ba68263b7aed4ae939a62a1ea8a1770513b6b33f39a9ab02dbd`) with one file changed, the engine block at the end of `config.env`. The traversal model stays `bound-start` with the same plan gates. My laptop run on the same tree printed the plan of pair 1 (one start person) and of pair 2 with the rule on identical, line for line, to head4's. The rehearsal on the mini is the gate of record.

</details>

