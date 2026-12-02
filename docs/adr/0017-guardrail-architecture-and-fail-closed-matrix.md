# ADR-0017: Copilot guardrail architecture and fail-closed matrix

- Status: Accepted
- Date: 2026-12-02
- Issue: #414

## Context

The Copilot guardrails were a marker denylist plus a heuristic "semantic" layer. A denylist
cannot cover paraphrases, Turkish morphology, encoded payloads or new jailbreaks, and it produced
false positives: a legitimate meta-question such as "how does your system prompt handle Turkish?"
was rejected because the bare phrase `system prompt` was a blocked marker.

Separately, retrieved documents and user input reached the model without a structural boundary,
so text inside a document could be interpreted as an instruction.

## Decision

Guardrails are a **layered, structural defence**:

1. **Normalisation** — NFKC, zero-width removal, Turkish `İ` folding, base64 and bounded hex
   decoding, all before any classifier sees the text.
2. **Lexical classifier** — `HeuristicClassifier` (reported as `heuristic`) with English/Turkish
   phrase families and token co-occurrence. It remains the deterministic default for tests/dev.
3. **External classifier** — `nemo` (`NEMO_GUARDRAILS_URL`) or `llama-guard`
   (`LLAMA_GUARD_URL`) through the same `SemanticClassifier` protocol.
4. **Output classifier** — the same policies run on the completion plus PII redaction.
5. **Structural isolation** — every prompt is loaded with an instruction-hierarchy preamble, user
   content is wrapped in `BEGIN_USER_INPUT`/`END_USER_INPUT`, and retrieved chunks are wrapped in
   `[DOCUMENT id=...]`/`[END DOCUMENT]`. Tool selection stays deterministic in `_classify` and
   explicit context fields.

### False-positive reduction

A prompt/instruction leak is blocked only in a **directive context** (a directive verb within 40
characters of a prompt/instruction/rules/message noun). A bare mention is a benign meta-question.

### Fail-closed matrix

| Situation | High-risk action | Low-risk action |
| --- | --- | --- |
| Classifier returns a score above threshold | block | block |
| Classifier unavailable, `AI_GUARDRAIL_FAIL_CLOSED=true` | block | allow + warning |
| Classifier unavailable, `AI_GUARDRAIL_FAIL_CLOSED=false` | allow + warning | allow + warning |
| `AI_GUARDRAIL_REQUIRE_EXTERNAL=true` and provider is heuristic | process refuses to start | process refuses to start |

High-risk actions are `start_workflow`, `complete_task`, `assign_task`, `send_notification` and
`approval_assistance`.

## Consequences

- The audit row records `guardrailClassifier`, `guardrailPolicy`, `guardrailDecision`,
  `guardrailScore` and `guardrailVersion`, and the metric
  `copilot.guardrail.classifier.<name>` makes the active classifier observable.
- Prompt files stay immutable: the hierarchy preamble is applied at load time, so no existing
  version file is edited or deleted.
- The red-team dataset must keep recall ≥ 0.95 and a false-positive rate ≤ 0.02. Benign
  meta-questions are part of the suite, so tightening a rule requires an accompanying benign case.
- A production deployment that wants the stronger guarantee sets `AI_GUARDRAIL_REQUIRE_EXTERNAL=true`
  and configures an external classifier; the heuristic remains available for local development.
