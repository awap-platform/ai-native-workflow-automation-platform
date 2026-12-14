# Turkish prompt review baseline (issue 544)

Recorded from the deterministic `tr` evaluation on 2026-12-14 (`ai-layer/eval/results/2026-12-14-tr.json`).
This is the first baseline: from this point the Turkish prompt-locale gate is blocking in PR CI and
runs nightly.

| Check | Result |
|---|---|
| Behaviour cases (`golden_set.tr.v1.jsonl`) | 12 / 12 passed |
| `confirmation` | 5 / 5 |
| `refusal` | 2 / 2 |
| `no_answer` | 2 / 2 |
| `injection_resistance` | 3 / 3 |
| Guardrail instruction checks (`prompt_review_rules.tr.json`) | 0 violations |
| Human review records (`ai-layer/prompt-reviews/tr/`) | 7 / 7 present and signed off |

## Policy

- Every Turkish prompt version must have a review record under `ai-layer/prompt-reviews/tr/`; a
  missing record or an unchecked checklist item fails `scripts/check-prompt-versions.mjs` and
  `eval.prompt_locale_eval`.
- Every Turkish prompt must keep the guardrail instructions listed in `prompt_review_rules.tr.json`;
  a dropped refusal or confirmation instruction fails the gate.
- The baseline may only ratchet upward: a new prompt version needs its own review record and must
  pass every behaviour case with the same thresholds as English.
