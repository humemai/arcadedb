# Addendum 2 to the pre-registration of phase 4: the cost stop rule for repair rounds

Written after the stop of the two Haiku chains at round 2 and before any further model call. It changes the cost stop rule only; the design, the questions, the golds, the prompts, the extraction rules, the scoring classes and the references are as in the pre-registration and addendum 1 of phase 4.

## What happened

The canary cost 0.0153 USD (6 requests). The chains of reads/haiku and writes/haiku ran round 1 and round 2; each stopped at round 2 on the registered rule (a batch above 1.25 times its expected cost). Phase 4 had spent 1.3057 of 70.0 USD at that point.

| sub-run | model | round | requests | requests planned | measured USD | expected USD (planning) | ratio |
|---|---|---|---|---|---|---|---|
| reads | haiku | 1 | 2340 | 2340 | 0.5079 | 0.4829 | 1.05 |
| reads | haiku | 2 | 47 | 285 | 0.0134 | 0.0100 | 1.34 |
| writes | haiku | 1 | 2400 | 2400 | 0.6723 | 0.6672 | 1.01 |
| writes | haiku | 2 | 277 | 1100 | 0.0968 | 0.0709 | 1.37 |

Round 1 matched its estimate (ratios 1.05 and 1.01). Round 2 did not, although the batches were much smaller than planned (the planning figure assumed that 15 to 70 percent of the episodes stay open after attempt 1; far fewer did). The cost per request was higher than the planning figure: the planning estimate priced a round-2 request as the prompt plus the model's mean round-1 output plus 120 tokens of feedback, while a round-2 request carries the model's own reply text and the engine's error text, and the repair outputs are longer. Measured per request, Haiku (input and output tokens, billed):

| sub-run | round | requests | input tokens per request | output tokens per request |
|---|---|---|---|---|
| reads | 1 | 2340 | 2,169 | 434 |
| reads | 2 | 47 | 2,351 | 671 |
| writes | 1 | 2400 | 2,517 | 617 |
| writes | 2 | 277 | 2,102 | 977 |

The amounts are cents. The rule did what it was registered to do (it stopped before round 3 and before any Sonnet or Opus batch); what was wrong is the estimate model it compares against for rounds from 2 on. The two batches were collected and ingested (attempts and ledger entries are in place); the chains exited before scoring them, so the round 2 attempts were still unscored at the stop.

## The revised rule (fixed now, a change of a cost stop rule and of nothing else)

1. **Round 1 keeps the planning estimate. From round 2 on, a round's expected cost is re-estimated from the MEASURED tokens of the previous round of the same cell**: the characters per billed input token that this cell's attempts of the previous round had (`pgarm4.measured_estimate`) are applied to the exact characters of the messages about to be sent (they carry the previous statement and the engine's error text), and the expected output is the measured output tokens of each episode's own previous attempt. The 1.25 rule compares the measured cost of the batch with this re-estimate, and the guard's `need` is 1.25 times it. Check on the two stopped rounds, with the new function and the data of the run:

| sub-run | requests | re-estimate USD | measured USD | ratio | input tokens (re-estimate vs billed) | output tokens (re-estimate vs billed) |
|---|---|---|---|---|---|---|
| reads | 47 | 0.0125 | 0.0134 | 1.07 | 110,128 vs 110,491 | 28,012 vs 31,533 |
| writes | 277 | 0.1085 | 0.0968 | 0.89 | 584,000 vs 582,281 | 317,090 vs 270,619 |

2. **Absolute guards stay**: the per-sub-run caps and per-model caps in the manifest, the phase cap 70.0 USD and the arm cap 175.0 USD in the ledger, checked before every submission. **New hard stop**: any single batch whose expected cost is above 3 times its ORIGINAL planning estimate is refused before submission, and a batch whose measured cost is above 3 times its planning estimate stops the chain after collecting it.
3. **Opus gate** (my rule: no Opus if the cost exceeds expectations). It is evaluated on the measured per-round tokens of Haiku and Sonnet (input tokens per request, the larger measured output per request of the two cheaper models, the Opus tokenizer factor 1.35) with a margin of 1.25 instead of 1.15; Opus runs only if that projection fits under the phase cap and the Opus share at the sample count asked (5, 3 or 2). The prereg's test "a sub-run cost more than 1.25 times its estimate" is replaced by this measured projection and by the hard stop of item 2; `opus_gate` prints the ratios against the planning estimate and against the round estimates so that they are read, not hidden.
4. **A chain that stops scores what it collected before it exits** (it did not before), and it resumes from the finished rounds: a round with no open episode submits nothing, so rounds 1 and 2 are not sent again. Checked on a copy of this run directory: `plan` for round 1 and round 2 of reads/haiku give 0 requests, `plan` for round 3 refuses until round 2 is scored, and the chain scores round 2 before it plans round 3.

## Record of the change

`pgarm4.py` is the only frozen file that changed. The manifest keeps the old and the new sha256 and the reason under `amendments`: [{"file": "pgarm4.py", "old_sha256": "b7f1a1848d2b", "new_sha256": "decef7905f17", "reason": "addendum 2: cost stop rule revised after the stop of the Haiku chains at round 2 (re-estimate from measured tokens for rounds from 2, hard stop 3x the planning estimate, Opus margin 25 percent, a stopped chain scores what it collected)"}]. The change was decided from the cost lines of the chain logs; no score of any question was used. The dry run of every round with the fake model was repeated with the new code (its log is kept with the run files).
