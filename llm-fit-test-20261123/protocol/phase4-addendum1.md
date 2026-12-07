# Addendum to the pre-registration of phase 4: the head, the hashes, the gold check

Written after the head was named and before any model call. The pre-registration of phase 4 (posted above) stands except for the points under "Changes".

## Head and engine

- Fork head `7e390b463049fe793d96f2657c7b3fc499e21add` (humemai/feat/postgresql-prototype, PRs #71 and #74 merged, #75 not). Engine jar sha256 `8666a040024ee6f2bc94129b212b6ae8c83f25cf8693d78f6a0462d3419de62e`, built once for the phase 3b re-run; this phase did not build a second jar and uses that jar read-only.
- Schema text (the engine's own `information_schema`, the same writer as phase 3b, identity flags printed): sha256 `15d809ee2889621ebca9c80356039b3d79d288451f1341c946545dd2bfe40c81`; graph part for the read questions `3bed15236cf2a88ebe09818a6a1c4b9b4f2373694eb235e38886130c29eb40ba`. Syntax document of the head: sha256 `48d7724e95d27bd45825485d2927c0ee36eeeccdb181d72e9f9f9fdacacea996`.
- Cheat sheet rendered from it: 4772 characters; the three worked examples run identically on the jar and PostgreSQL 18: `{"prototype_setup": "ok", "pg18_setup": "ok", "prototype_read": "ok", "pg18_read": "ok", "ok": true, "errors": []}`.
- Reference: PostgreSQL 18.6 with the identity rule of phase 3b (a supplied record id is `428C9`, `DEFAULT` is accepted); DuckDB 1.5.6 as before.

## Gold check on this jar (statements that run and give the reference answer or state)

| gold of | runs and equals the reference | does not |
|---|---|---|
| pg | 79 | 0 |
| sqln | 72 | 0 |
| cyph | 78 | 0 |
| duck | 79 | 0 |
| pg18 | 79 | 0 |

(79 questions: 39 reads, 40 writes. No gold exists for native SQL on 5 reads and 2 writes, for Cypher on 1 write; see the prereg.) Every PostgreSQL-language gold runs on this head.

## Changes from the pre-registration (decided before any call)

1. **Identity columns in the schema text.** From PR #71 the catalog reports the record id and the edge id as `GENERATED ALWAYS AS IDENTITY`. The baseline cell shows the engine's own text, so `pg0` now reads `rid text GENERATED ALWAYS AS IDENTITY NOT NULL` where phases 1 to 3 read `rid text NOT NULL`; the graph text for reads therefore no longer equals the phase 2 text byte for byte (`graph_ddl_equals_phase2` is False in `ctx.json`; the only differences are those flag lines). That is the registered rule ("if the fixed head reports the catalog differently, that is the engine's text"). The PostgreSQL 18 diagnostic uses the same rule as phase 3b. A phase 4 result for `pg0` is therefore a result for the fixed head with the identity text, not for phase 3's text.
2. **Cheat sheet limit.** The registered limit of 4,500 characters was a guess made before the syntax document grew to 15 rows (6,354 characters in full); the rule "first sentence of each note" gives 4772 characters. The limit is 5,500 now; nothing else in the rule changed.
3. **Cost estimate.** The prompts are longer (identity text, the longer cheat sheet): expected 65.80 USD (haiku 1.88, sonnet 26.34, opus 37.58) against the phase cap 70.0. Per round (USD): haiku r1 1.15, r2 0.44, r3 0.29; sonnet r1 16.27, r2 6.13, r3 3.95; opus r1 23.00, r2 8.78, r3 5.80. With the Opus share this large the Opus gate will probably admit fewer samples than 5 (3 or 2), or close; both are registered outcomes. Caps (hard, in the manifest): `{"phase4/*": 70.0, "phase4/canary/*": 0.5, "phase4/reads/claude-haiku-5-5/*": 1.0, "phase4/reads/claude-sonnet-5-5/*": 12.0, "phase4/reads/claude-opus-5-5/*": 16.5, "phase4/writes/claude-haiku-5-5/*": 2.0, "phase4/writes/claude-sonnet-5-5/*": 24.0, "phase4/writes/claude-opus-5-5/*": 34.5, "phase4/*/claude-haiku-5-5/*": 3.0, "phase4/*/claude-sonnet-5-5/*": 36.0, "phase4/*/claude-opus-5-5/*": 51.0, "phase4/reads/*": 29.5, "phase4/writes/*": 60.5}`.
4. **Who runs the batches.** I run the `canary` and `chain` commands of `phase4.sh` with the key in the environment of that one command; the scoring after each round runs inside the chain, offline.
5. **Comparison of free text.** The compare stays strict (strings exact, as in phases 1 to 3). I checked the 40 write tasks and 39 read questions by script: 46 quoted literals in the write task texts, none ends with punctuation inside the quotes, so no stored text in these tasks has the trailing-period ambiguity that broke the phase 5 canary; no normalisation is applied.
6. **Known gap.** `ILIKE` is refused with `0A000` on this head (fork issue #79). None of the 79 gold statements uses it; models may, and it will then appear in the counts of refused statements like any other construct.

## Dry run on this head (fake model, nothing sent)

Every round of both sub-runs for the three models at the registered samples; the classification check of each round (18 rounds): all rounds classify what the fake model meant. The log of the dry run is kept with the run files.

## Frozen files of the run

`manifest.json` lists the sha256 of the code, the prompts, the questions and golds, `ctx.json`, the references and `gold4.json`; a change after the build is a new run.
