# Addendum to the pg14 registration: the engine of `pg14-20261127-head5` (written 2026-11-25, for fork #13)

I change the engine of the study and nothing else. The registration (comment 7131964030, with its two amendments) names the engine of `pg14-20261127-head3`: fork commit `8bac9613925ef1fb876e943789f65332f6ecdb9f`, jar sha256 `7a9e87a383122f277cdf74bbf30d5e9177dfa0b3ba5b3a1984947c2f82673a1a`, and says that no jar is built for the study. A different engine is a different study, so the engine is amended here before any run and the study has a new name, `pg14-20261127-head5`. The result of head3 stays final for the engine it measured.

**Why a new engine.** The head3 result had four read tasks outside the range. I profiled the language layer on the embedded engine (fork issues #76, #85, #88, #90, #92: the profile tables are there) and fixed what the profile showed, one pull request for each cause, all merged into `feat/postgresql-prototype` with the fork's checks green and the answer parity unchanged:

| pull request | change | profile of head3 that it answers |
| --- | --- | --- |
| #86 | the parsed statements are kept by text (`arcadedb.postgresql.statementCache`, 300) | the parse is 75 percent of the point lookup and 60 percent of the neighbour list |
| #87 | a scan reads only the columns the statement reads, and filters first | `TableSource.row` is 69 to 73 percent of the three scan tasks |
| #89 | the relational catalog is kept while the schema is the same | the catalog rebuild is 43.5 percent of the point lookup after #86 |
| #91 | the tables of a query read only the columns the statement names | the rows of the join through the edge table are 26.4 percent of the neighbour list after #86 |
| #93 | the parser predicts with SLL first and falls back to the full parse | the parse is 26 to 42 percent of a single-row write, whose texts differ on every call |

Every refusal and every answer is unchanged by design (the parity corpus and the 485 answer cells are the check). The statement texts, the data, the arms, the thresholds, the controls, the memory, CPU and disk readings, the validity rules and the rule that voids a run are those of head3, word for word.

**The engine.** Commit `be7a50af9f0a02a5c890cfe65b3952d5411d9bf0` of `humemai/arcadedb`, branch `feat/postgresql-prototype` (tree `062adf20bc808d9060f47705556d5e8da745e777`), jar `arcadedb-engine-26.12.1-SNAPSHOT.jar` of 12,415,584 bytes, sha256 `e931d4c09e4dd4b941808373c4766a7e6906600ca8a4c3b5cd5d1d471c741380`. It is built as the pg13 kit builds its jars: the committed tree only (`git archive`), image `eclipse-temurin@sha256:92a2a4d7a928d057e7bd999c418d66c26a34eb9a0442f3ab67721c3f88110b2d` (JDK 21), `./mvnw` with the same command and flags (`-pl engine -am -DskipTests clean package`, `-Dmaven.buildNumber.revisionOnScmFailure=be7a50af9f0a`), so the engine reports `26.12.1-SNAPSHOT (build be7a50af9f0a/1795554094552/UNKNOWN_BRANCH)`. The build ran on my laptop (cores 12 to 15, 12 GB) and not on the mini, so its bytes differ from what a build on the mini would give; the pin is the sha256 of this file, which I copy to the mini and which the Worker's `run_ab.sh` checks.

**The folder.** `pg14-20261127-head5` is the folder of head3 with one change: the engine block at the end of `config.env` (the pins above and the path `$HOME/engine-builds/pg14/be7a50af9f0a02a5c890cfe65b3952d5411d9bf0/arcadedb-engine-26.12.1-SNAPSHOT.jar`). Every other file is byte for byte that of head3 (`SHA256SUMS` says so: only `config.env` differs). The `SHA256SUMS` of head5 has sha256 `33e175ca19e269ef622819405d38babe7ab714bcf250b59f1f5ad70c48d90a2e`.

**What is read.** Everything as registered. t6, t7 and t9 had no verdict in head3 because their A/A control missed its band; they get a reading in head5 if their control passes, and are reported as not readable if it misses again, as the registration says. The readings of head5 are for this engine and are not pooled with head3.
