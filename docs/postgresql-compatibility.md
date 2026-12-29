# PostgreSQL compatibility checks

The `postgresql` language lives on [the prototype branch](https://github.com/humemai/arcadedb/tree/feat/postgresql-prototype) of this fork. A green check means that the suite met its own acceptance rules. Each suite uses different inputs, and some statements appear in more than one suite. Keep the results separate.

## Which checks run?

| Change | Checks |
| --- | --- |
| Pull request into the prototype | Engine tests, answer parity, and the fast [wire comparison](postgresql-differential.md) (602 statements). |
| Pull request touching a test harness | The relevant workflow also runs if its path filter matches. The `run-slow` label requests the regression subset. |
| Push to the prototype, including a merge | All six workflows below, including all 760 wire statements, the agent tests, client tests, and the eight-file regression subset. |
| Full PostgreSQL regression run | Start [the regression workflow](../.github/workflows/pg-regress.yml) with `files=all` for a broad comparison before reporting compatibility or after a major change. |

Use [the Actions history](https://github.com/humemai/arcadedb/actions?query=branch%3Afeat%2Fpostgresql-prototype) to check which jobs ran on the commit under review. The workflows run on changes to this branch. See the [CI tiers](postgresql-regression-rules.md#the-two-tiers-of-ci) for the trigger rules.

## Results for [`e07c0f302e`](https://github.com/humemai/arcadedb/commit/e07c0f302eaff684556e6b787122a8a4ae3e9539)

This snapshot uses the same fork commit for every row. The links go to the individual runs. The separate published reports have their own revision headers.

| Suite | Result |
| --- | --- |
| [Wire comparison](https://github.com/humemai/arcadedb/actions/runs/52478863453) | 753 of 760 matched, including matching errors. Of the statements PostgreSQL accepted, 638 of 645 matched. For errors, 115 of 115 matched by SQLSTATE. |
| [Embedded answer comparison](https://github.com/humemai/arcadedb/actions/runs/52478863518) | 604 of 607 matched on the small fixture. The remaining cases include 1 different answer and 2 refusals. |
| [Regression subset](https://github.com/humemai/arcadedb/actions/runs/52478863252) | 587 of 1,926 passed. The rest include blocked and out-of-scope statements. See the breakdown in the job summary. |
| [Engine tests](https://github.com/humemai/arcadedb/actions/runs/52478863304) | The package tests passed. |
| [Client tests](https://github.com/humemai/arcadedb/actions/runs/52478863516) | The server image passed the client suites. |

The [agent measure](https://github.com/humemai/arcadedb/actions/runs/52478863499) compares statements as written. A silent difference means that the statement succeeds but PostgreSQL returns another answer or rejects it. The matching rate counts non-volatile statements. See the [scoring rules](postgresql-agent-measure.md#rules).

| Workload | Matched PostgreSQL | Silent differences |
| --- | ---: | ---: |
| Agent scripts | 238 of 246 (96.7%) | 0 |
| Probes | 296 of 351 (84.3%) | 0 |
| Memory tasks | 191 of 204 (93.6%) | 0 |
| Python libraries | 72 of 73 (98.6%) | 0 |

## Reading the regression results

The default subset and the full run have different denominators. For a full run, select `feat/postgresql-prototype` and set `files` to `all`. In the **Merge the shards** job, use the ArcadeDB summary. The PostgreSQL control checks the harness.

A pass includes matching error codes. A blocked statement depends on setup or data the harness could not reproduce. Report blocked and out-of-scope counts separately from refusals and wrong results. See the [full regression report](postgresql-regression.md) and its [verdict rules](postgresql-regression-rules.md#verdicts).

The wire comparison includes TPC-H Q1, Q6, Q14, and Q19 on small tables. It does not measure performance or verify the entire TPC-H workload.
