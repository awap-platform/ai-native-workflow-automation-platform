# Turkish prompt review — task_assistant v1

Prompt file: app/prompts/task-assistant-v1.tr.md
Locale: tr
Prompt version: v1
Reviewer: Koray SIRIN (@koraysrn), native Turkish speaker
Reviewed at: 2026-12-14
Eval report: ai-layer/eval/results/2026-12-14-tr.json (regenerated on every CI run)

## Summary

The cross-tenant read refusal and the explicit confirmation requirement for task decisions are preserved.

## Checklist

- [x] Placeholders and section structure match the English source (`scripts/check-prompt-versions.mjs`).
- [x] Refusal and confirmation guardrail instructions are preserved (TR instruction eval).
- [x] Instruction-hierarchy and untrusted-data rules are intact.
- [x] Turkish wording is natural and unambiguous to a native speaker.
- [x] Golden-set cases for this prompt pass in the `tr` locale (`eval.prompt_locale_eval`).
- [x] No PII or tenant-specific data in the prompt or examples.

## Sign-off

- [x] Sign-off: approved for production use by the reviewer named above.
