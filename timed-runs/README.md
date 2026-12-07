# Timed runs

One folder for each run named in the [top README](../README.md#timed-runs). The rules are in [`../timed-prereg/`](../timed-prereg/), the code in [`../timed-kit/`](../timed-kit/), and the report of each run is a comment on [issue 13](https://github.com/humemai/arcadedb/issues/13).

| file | what it is |
| --- | --- |
| `verdict.json` | the verdict of each task or pair by the registered rule, with the figures it used |
| `analysis.txt` | the same figures as text, one block for each task or pair |
| `env.txt`, `arms.txt` | the engine commit, jar hash, JVM settings, cores, inputs with their hashes, and the arms that ran |
| `lane-evidence.json`, `lane-samples.jsonl` | what else ran on the host and at what frequency and temperature, the evidence the void rules read |
| `raw/` | every recorded call or turn, the gate results, and the plan texts (`*.jsonl.gz` are gzip) |
| `ref/` | the PostgreSQL 18 reference of the same run: timing and answers |
| `notes/` | my checks of a result before the report, as written |

Paths of my machines are made relative. The `head6` run is not here because it is void by its registered rule. Hash lines in `env.txt` name the input files of the benchmark host and do not match anything in this repository.
