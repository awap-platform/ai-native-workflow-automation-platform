# AI Copilot and agentic workflow automation (Phase 2)

This document describes the implemented AI-native Phase 2 slice: a FastAPI/LangGraph Copilot,
permission-checked tool execution, HITL safeguards, dynamic model routing, versioned prompts and
tenant-scoped knowledge search.

## Architecture boundary

- **LangGraph owns only agent-internal planning state.** Business process state remains exclusively
  in the Java Workflow Engine. The Copilot can change business state only through audited tools.
- The SPA calls the backend at `/api/v1/copilot/*`; the backend forwards the authenticated tenant,
  user and role context to the AI layer.
- The AI layer calls the backend at `/internal/tools/*` with a shared service credential. The
  backend re-verifies the caller's role and permission on every tool call.
- Tool calls always run inside the tenant context, so PostgreSQL RLS and the JPA tenant filter apply.

### Enforced state-ownership invariant (issue #280)

The split-brain boundary is proven by an automated test, not only documented.
`ai-layer/tests/test_copilot_split_brain.py` injects a LangGraph node that throws, times out,
corrupts its own state or returns an invalid shape, and runs it against
`ai-layer/tests/support/split_brain.py`, a recording backend that implements the real tool contract.
The test asserts that workflow instance, node execution, outbox event and task rows are unchanged
after every agent failure, that duplicate concurrent requests with one idempotency key create exactly
one instance, and that a freshly restarted agent recovers business state only from the Workflow
Engine — never from LangGraph state. Any regression that reads business state out of the agent graph
fails this suite.

## Capability status

Status legend: **Implemented** means code plus an automated test; **Partial** means implemented with a
documented limitation; **Planned** means not implemented yet.
[`scripts/check-capability-matrix.mjs`](../scripts/check-capability-matrix.mjs) fails CI when an
Implemented row has no test link, a Partial/Planned row has no issue link, or (with `--issues
<snapshot>` or `--live`) a Partial/Planned row points at a closed tracking issue. The
`Repository Governance Drift` workflow runs the live issue-state check on `main`.

| ID | Capability | Status | Evidence | Issue |
|---|---|---|---|---|
| COP-STATE | LangGraph owns only planning state; business state stays in the engine | Implemented | [`test_copilot_split_brain.py`](../ai-layer/tests/test_copilot_split_brain.py) | #280 |
| COP-TOOLS | Permission-checked internal tools scoped to the authenticated tenant | Implemented | [`InternalAiToolControllerTest.java`](../backend/identity/src/test/java/com/awap/ai/interfaces/api/InternalAiToolControllerTest.java) | #305 |
| COP-AUTH | Forged permission headers ignored; permissions re-derived from the verified role | Implemented | [`InternalAiToolAuthTest.java`](../backend/identity/src/test/java/com/awap/ai/application/InternalAiToolAuthTest.java) | #305 |
| COP-DISCOVERY | `find_workflow` and `create_workflow_instance` with idempotent replay | Implemented | [`test_copilot_agent.py`](../ai-layer/tests/test_copilot_agent.py) | #283 |
| COP-TASKS | `query_tasks` and the confirmed `complete_task` approve/reject/complete flow | Implemented | [`test_copilot_complete_task_flow.py`](../ai-layer/tests/test_copilot_complete_task_flow.py) | #302 |
| COP-ASSIGN | `assign_task` with tenant-scoped `find_user` resolution and confirmation | Implemented | [`test_copilot_task_actions.py`](../ai-layer/tests/test_copilot_task_actions.py) | #297 |
| COP-NOTIFY | `send_notification` with channel/template/locale validation and dedupe | Implemented | [`test_copilot_task_actions.py`](../ai-layer/tests/test_copilot_task_actions.py) | #297 |
| COP-APPROVAL | Approval propose/confirm bound to tenant, user, payload hash and TTL | Implemented | [`test_copilot_approval_flow.py`](../ai-layer/tests/test_copilot_approval_flow.py) | #296 |
| COP-APPROVAL-NODE | Copilot approval task bound to a real APPROVAL node execution | Partial | [`test_copilot_approval_flow.py`](../ai-layer/tests/test_copilot_approval_flow.py) | #767 |
| COP-GUARDRAILS | Semantic input/output/tool policies with fail-closed high-risk actions | Implemented | [`test_copilot_semantic_guardrails.py`](../ai-layer/tests/test_copilot_semantic_guardrails.py) | #299 |
| COP-GUARDRAIL-LEGACY | Marker, zero-width and oversized input/output guardrails | Implemented | [`test_copilot_guardrails.py`](../ai-layer/tests/test_copilot_guardrails.py) | #299 |
| COP-ROUTING | Budget/latency/risk-aware routing with cost estimate and audit fields | Implemented | [`test_copilot_routing.py`](../ai-layer/tests/test_copilot_routing.py) | #300 |
| COP-LLM-BUDGET | Copilot monthly token budget and per-minute limit | Implemented | [`test_llm_gateway.py`](../ai-layer/tests/test_llm_gateway.py) and [`test_shared_state.py`](../ai-layer/tests/test_shared_state.py) | #294 |
| COP-CACHE | Tenant/prompt/model-scoped LLM response cache | Implemented | [`test_response_cache.py`](../ai-layer/tests/test_response_cache.py) | #294 |
| COP-LLM-FALLBACK | Optional secondary provider with typed `LlmUnavailable` failure | Implemented | [`test_llm_gateway_api.py`](../ai-layer/tests/test_llm_gateway_api.py) | #294 |
| COP-PROMPTS | Versioned, hashed prompts reported in every response | Implemented | [`test_prompts.py`](../ai-layer/tests/test_prompts.py) | #279 |
| COP-KNOWLEDGE | Tenant-filtered knowledge search with the no-answer guard | Implemented | [`test_copilot_knowledge.py`](../ai-layer/tests/test_copilot_knowledge.py) | #281 |
| COP-SUMMARY | Grounded find-and-summarize with citations and audit metadata | Implemented | [`test_copilot_knowledge_summary.py`](../ai-layer/tests/test_copilot_knowledge_summary.py) | #303 |
| COP-E2E-KNOWLEDGE | Document indexing, tenant search and analytics aggregation end to end | Implemented | [`KnowledgeAnalyticsE2ETest.java`](../backend/identity/src/test/java/com/awap/analytics/application/KnowledgeAnalyticsE2ETest.java) | #308 |
| COP-IDEMPOTENCY | End-to-end idempotency keys, replay and conflict detection | Implemented | [`test_copilot_api.py`](../ai-layer/tests/test_copilot_api.py) | #283 |
| COP-JOBS | Asynchronous Copilot jobs with status and cancellation | Implemented | [`test_async_jobs.py`](../ai-layer/tests/test_async_jobs.py) | #— |
| COP-E2E | SPA → backend → AI layer journey through AI_TASK HITL to completion | Implemented | [`copilot-journey.spec.ts`](../frontend/e2e/copilot-journey.spec.ts) | #284 |
| COP-CHAT-UI | Conversation history, sessions, suggestions and chat metadata | Implemented | [`phase-9-ai-copilot.spec.ts`](../frontend/e2e/phase-9-ai-copilot.spec.ts) | Phase 9 |
| COP-STREAM-UI | Progressive answer reveal with cancel and first-token measurement | Implemented | [`phase-9-ai-copilot.spec.ts`](../frontend/e2e/phase-9-ai-copilot.spec.ts) | Phase 9 |
| COP-CITATIONS | Structured tenant citations and no-citation flag | Implemented | [`test_copilot_phase9.py`](../ai-layer/tests/test_copilot_phase9.py) | Phase 9 |
| COP-HITL-UI | Hash-bound approval panel; reject sends no action | Implemented | [`phase-9-ai-copilot.spec.ts`](../frontend/e2e/phase-9-ai-copilot.spec.ts) | Phase 9 |
| COP-AUDIT-UI | Deduplicated per-request audit view of tools and decisions | Implemented | [`phase-9-ai-copilot.spec.ts`](../frontend/e2e/phase-9-ai-copilot.spec.ts) | Phase 9 |

### Two independent LLM control planes

The Copilot (Python AI layer) and the AI workflow node (Java backend) each own model controls. They
do **not** share a ledger, so a claim about "the AI budget" must name the plane:

| Control | Copilot (AI layer) | AI workflow node (backend) |
|---|---|---|
| Budget | `LlmGateway` monthly token counter (`AI_LLM_MONTHLY_BUDGET_TOKENS`); `RedisBudget` shares the counter across replicas and restarts when `REDIS_URL`/`AI_USAGE_STORE=redis`, in memory only in dev (#408) | `AiBudgetGuard` durable PostgreSQL UTC-month ledger with atomic reserve/refund/reconcile (#301) |
| Rate limit | `LlmGateway` per-tenant 60-second window; `RedisRateLimiter` shares the window across replicas when `REDIS_URL`/`AI_USAGE_STORE=redis` (#408) | `AiRateLimiter` per-tenant sliding window, per replica (#282) |
| Cache | tenant + prompt hash + model response cache (#294) | per-instance LRU keyed by action + prompt hash |
| Fallback | optional secondary `LlmClient`, then typed `LlmUnavailable` (#294) | provider chain with circuit breakers and typed 502/504 (#307) |
| Routing | `ModelRouter` policy table using complexity, risk, remaining backend budget and latency budget (#300) | `AiModelRouter` cheap/standard/complex from request complexity and action risk |

Consequences: `GET /api/v1/ai/budget` reports the **AI node** ledger only. The Copilot ledger is the
AI-layer gateway store: in memory for a single dev process, and Redis (`awap:llm:budget:*`,
`awap:llm:usage:*`) when `REDIS_URL`/`AI_USAGE_STORE=redis`, which `validate_state_configuration`
requires in staging and production (#408). A staging or production Copilot deployment therefore
always has a durable, shared spend record (`COP-LLM-BUDGET`, Implemented).

### HITL and APPROVAL-node linkage

- **AI workflow node HITL.** Below `awap.ai.confidence-threshold` the node moves to `WAITING` with
  `AI_HITL_REQUIRED`; the approval task stores the AI node execution id and approving it resumes the
  node through the normal APPROVAL semantics (#288, proven by #304).
- **Copilot HITL.** Workflow start, task decisions, assignment, notifications and approval
  assistance require an explicit second call; a confirmation is bound to a tenant/user-scoped
  proposal hash (#296).
- **Remaining gap.** The Copilot `create_approval` tool creates a normal task on the instance. It is
  not bound to an APPROVAL node execution, so approving it does not resume a waiting APPROVAL node.
  Issue #288 closed the AI node HITL handover and #296 the hash-bound Copilot proposal flow; binding
  the Copilot approval to a real APPROVAL node execution is `COP-APPROVAL-NODE` (Partial, tracked
  in #767) and must not be described as a full approval-node integration.

## Action registry (issue 434)

`app/copilot/actions/registry.py` is the only source of truth for action metadata. `_act`
dispatches through the registry, `HIGH_RISK_ACTIONS` and `CACHEABLE_ACTIONS` are derived from it,
and handlers live in one module per area (`workflows`, `tasks`, `notifications`, `chat`, plus
`common` helpers). `CopilotAgent.__init__` runs `validate()` and fails closed when an action has no
handler, a prompt key is unknown, a tool is unknown or unused, or two actions share a handler.

| Action | Handler | High risk | Cacheable | Prompt key | Tools | Permissions |
|---|---|---|---|---|---|---|
| `chat` | `_chat` | no | yes | `chat` | `audit_decision`, `get_user` | – |
| `discover_workflow` | `_discover_workflow` | no | no | `workflow_discovery` | `audit_decision`, `find_workflow` | INSTANCE_READ |
| `start_workflow` | `_start_workflow` | yes | no | `workflow_discovery` | `audit_decision`, `create_workflow_instance`, `find_workflow` | INSTANCE_MANAGE, INSTANCE_READ |
| `query_tasks` | `_query_tasks` | no | no | `task_assistant` | `audit_decision`, `query_tasks` | TASK_MANAGE |
| `complete_task` | `_complete_task` | yes | no | `task_assistant` | `audit_decision`, `complete_task` | TASK_MANAGE |
| `assign_task` | `_assign_task` | yes | no | `assign_task` | `assign_task`, `audit_decision`, `find_user` | TASK_MANAGE |
| `send_notification` | `_send_notification` | yes | no | `send_notification` | `audit_decision`, `send_notification` | INSTANCE_MANAGE |
| `approval_assistance` | `_approval_assistance` | yes | no | `approval_assistance` | `audit_decision`, `create_approval` | TASK_MANAGE |
| `knowledge_search` | `_knowledge_search` | no | no | `knowledge_search` | `audit_decision`, `search_documents` | INSTANCE_READ |

Adding an action is one registry entry plus its handler: the dispatch chain, the high-risk set,
the cacheable set, the prompt mapping and the tool permissions all follow from it.

## Tool permission matrix

| Tool | Required permission |
|---|---|
| `find_workflow` | `INSTANCE_READ` |
| `create_workflow_instance` | `INSTANCE_MANAGE` |
| `query_tasks` | `TASK_MANAGE` |
| `complete_task` | `TASK_MANAGE` (and the task service's decision right) |
| `assign_task` | `TASK_MANAGE` (tenant-scoped `find_user` resolution first) |
| `find_user` | `TASK_MANAGE` |
| `create_approval` | `TASK_MANAGE` |
| `send_notification` | `INSTANCE_MANAGE` |
| `search_documents` | `INSTANCE_READ` |
| `get_user` | authenticated caller |
| `audit_decision` | authenticated caller |

The AI layer also performs a local permission check before calling the backend; the backend check is
authoritative.

Cross-tenant authorization matrix (issue #305): every internal tool is driven with a caller from
tenant A and a forged tenant id in the body. The controller always uses the authenticated tenant from
the service headers, so the forged body tenant has no effect; each tool is verified against the
tenant-A service call and the tenant-B variant is asserted never to be invoked. The service token and
role are re-verified on every call, and a forged `X-User-Permissions` header is ignored because the
backend derives permissions from the verified role. Tests:
`InternalAiToolControllerTest.everyToolUsesTheAuthenticatedTenantAndIgnoresAForgedBodyTenant` and
`InternalAiToolAuthTest.ignoresAForgedPermissionsHeaderAndUsesTheVerifiedRole`.

## HTTP surfaces

### SPA-facing backend proxy

- `POST /api/v1/copilot/chat`
- `GET /api/v1/copilot/tasks`
- `POST /api/v1/copilot/tasks/{taskId}/complete`
- `POST /api/v1/copilot/approvals`
- `POST /api/v1/copilot/knowledge/search`
- `GET /api/v1/copilot/prompts`
- `GET /api/v1/copilot/metrics`

### AI layer

The same paths under the AI layer's `/api/v1` prefix, plus `workflows/discover` and
`workflows/initiate`.

### Internal tool API

`/internal/tools/{find_workflow,create_workflow_instance,query_tasks,complete_task,assign_task,find_user,create_approval,send_notification,search_documents,index_document,get_user,audit_decision}`

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `AI_INTERNAL_TOKEN` | empty | Shared backend↔AI service credential; empty disables internal tools |
| `AI_COPILOT_ENABLED` | `false` | Enables the backend SPA proxy |
| `AI_COPILOT_TIMEOUT_MS` | `10000` | Copilot request timeout |
| `AI_RATE_LIMIT_PER_MINUTE` | `60` | Per-tenant AI call limit |
| `AI_CONFIDENCE_THRESHOLD` | `0.7` | Below this confidence the response is downgraded to HITL |
| `AI_KNOWLEDGE_MIN_SCORE` | `0.35` | Minimum top hit score for a knowledge answer |
| `AI_KNOWLEDGE_MIN_HITS` | `1` | Minimum hit count before knowledge confidence is discounted |
| `AI_MODEL_CHEAP` | `local-heuristic` | Cheap/simple tier model |
| `AI_MODEL_STANDARD` | `gpt-4o-mini` | Standard tier model |
| `AI_MODEL_COMPLEX` | `gpt-4o` | Complex/multi-step tier model |
| `AI_COPILOT_LLM_BASE_URL` | empty | Optional OpenAI-compatible chat endpoint |
| `AI_COPILOT_LLM_API_KEY` | empty | Optional provider key |
| `AI_LLM_MONTHLY_BUDGET_TOKENS` | `1000000` | Copilot per-tenant monthly token budget; Redis-backed shared budget when `AI_USAGE_STORE=redis` (#408) |
| `AI_LLM_RATE_LIMIT_PER_MINUTE` | `60` | Copilot per-tenant per-minute limit; Redis-backed shared window when `AI_USAGE_STORE=redis` (#408) |
| `AI_LLM_CACHE_TTL_SECONDS` | `30` | Copilot response cache TTL; `0` disables the cache |
| `AI_LLM_CACHE_MAX_ENTRIES` | `256` | Copilot response cache size cap |
| `AI_LLM_COST_MICROS_PER_TOKEN` | `2` | Copilot cost estimate used by routing and usage rows |
| `AI_LLM_MAX_OUTPUT_TOKENS` | `1024` | Copilot output cap used for budget admission |
| `KNOWLEDGE_INDEX` | `awap-knowledge` | OpenSearch knowledge index name |
| `AI_LAYER_SERVICE_TOKEN` | empty | AI layer's expected service token |
| `AI_APPROVAL_PROPOSAL_TTL_SECONDS` | `900` | Lifetime of an unconfirmed approval proposal |
| `AI_APPROVAL_PROPOSAL_MAX_ENTRIES` | `1000` | Bounded proposal store capacity per agent process |
| `AI_GUARDRAIL_PROVIDER` | `heuristic` | Semantic classifier: `heuristic`, `nemo` or `llama-guard` |
| `NEMO_GUARDRAILS_URL` | empty | Optional NeMo Guardrails HTTP endpoint (`provider=nemo`) |
| `LLAMA_GUARD_URL` | empty | Optional Llama Guard HTTP endpoint (`provider=llama-guard`) |
| `AI_GUARDRAIL_REQUIRE_EXTERNAL` | `false` | Refuse to start when the provider resolves to `heuristic` |
| `AI_GUARDRAIL_FAIL_CLOSED` | `true` | Block high-risk actions when the classifier is unavailable |
| `AI_GUARDRAIL_THRESHOLD_<POLICY>` | `0.6` | Per-policy score threshold (for example `..._PROMPT_INJECTION`) |

Production must supply `AI_INTERNAL_TOKEN` from Vault/External Secrets, never from a committed file.

## Knowledge no-answer guard (issue #281)

`app/copilot/knowledge.py` computes a server-side confidence from the hit count, the top score and
snippet relevance. The result is one of four audited outcomes:

| Outcome | When | Response |
|---|---|---|
| `SUCCESS` | Relevant hits and confidence ≥ threshold | Normal document summary |
| `LOW_CONFIDENCE` | Relevant hits but confidence < threshold | Explicit low-confidence answer, `requires_human_approval=true` |
| `NO_ANSWER` | No hits, or no snippet matches the query | Explicit "I don't know", `requires_human_approval=true` |
| `SEARCH_UNAVAILABLE` | Backend/OpenSearch failure or malformed payload | Explicit outage message; never claims no documents exist |

The guard is enforced after retrieval, so a model cannot ignore it. Every outcome increments
`copilot.knowledge.<outcome>` and is written to the audit row. The retrieval fixture at
`ai-layer/eval/knowledge_retrieval.v1.json` gates answer and document Precision/Recall at 0.85 in CI.

### Grounded find-and-summarize (issue #303)

On `SUCCESS`, `summarize_hits` builds a deterministic, bounded summary from the tenant-filtered
chunks. Each source is cited with its title, file id and chunk index, snippets are truncated to 320
characters and instruction-like sentences inside retrieved text are neutralized as untrusted data.
The audit row records `retrievedDocumentIds`, `retrievedChunkRefs`, `knowledgePromptKey`,
`knowledgePromptVersion` and `summaryTruncated`. A hit that carries a different `tenantId` is dropped
at the AI-layer boundary as a defensive check. Tests: `ai-layer/tests/test_copilot_knowledge_summary.py`.

## Deterministic intent classification (issue #413)

`CopilotAgent._classify` no longer uses ordered substring (`word in message`) checks.
`ai-layer/app/copilot/intent.py` implements a deterministic classifier:

- Input is NFKC-normalised, zero-width characters are stripped and Turkish `İ` is folded to `i`
  **before** tokenisation, so `st\u200bart` is classified like `start`.
- Tokens are extracted with a Unicode-aware word regex. Short Turkish roots such as `bul` and
  `ata` only match as whole tokens, so `bulgu`, `kabul`, `hayata`, `sonata` and `data` cannot
  trigger a domain action.
- A keyword table (data, not code) maps tokens to actions; the score is the number of distinct
  matched tokens. A keyword preceded by a negation (`not`, `değil`, `yok`, …) is ignored.
- Ties that involve exactly one high-risk action resolve to that high-risk action (documented
  multi-intent precedence, for example "start a leave request and show my tasks"). Any other tie
  falls back to `CHAT`, the safe default.
- Classification reads **only** the user message. Request context never feeds the classifier, so a
  document or context field cannot hijack the chosen action.
- The chosen action and matched tokens are written to the audit row as `intentMatches`.

The golden set v1 stays at 100% accuracy. `ai-layer/eval/golden_set.v2.jsonl` adds 50 labelled
`chat` distractors and the documented multi-intent/ambiguity cases. Tests:
`ai-layer/tests/test_copilot_intent.py`.

## Golden-set evaluation (issue #279)

Workflow-matching accuracy is measured on the versioned dataset at
`ai-layer/eval/golden_set.v1.jsonl`. `ai-layer/eval/evaluate.py` runs the real classification and
workflow-discovery path, computes a confusion matrix plus Precision/Recall/F1, per-locale,
per-tenant, per-action and per-risk slices and a confidence calibration report, then compares the
run with `eval/baseline.v1.json`.

- PR CI runs deterministic recorded fixtures (`ai-layer/eval/fixtures/backend_tools.v1.json`);
  nightly runs use the live backend.
- Gates: Precision ≥ 0.90, Recall ≥ 0.90, and every slice with at least two samples ≥ 0.85.
- Every run is written to `ai-layer/eval/results/<date>-<git-sha>.json`.
- An empty or malformed dataset exits non-zero; a provider timeout marks the run incomplete
  instead of scoring it as zero.
- The full protocol, including how to add entries and approve a new baseline, is in
  `ai-layer/eval/README.md`.

## Live model-quality evaluation (issue #415)

The deterministic gate is necessary but not sufficient: it uses hand-written rules. The live
evaluation measures the routed production models instead.

- `ai-layer/eval/golden_set.v2.jsonl` has 230 human-readable rows: every action ≥ 20, 40 `chat`
  distractors, 10 ambiguous rows, 15 multi-intent rows and a 50%+ Turkish share. `load_dataset`
  validates PII, duplicates, locales and actions, and `validate_v2_balance` enforces the balance.
- `ai-layer/eval/live_eval.py` runs the real agent against the configured provider and computes
  intent accuracy, tool-selection safety, groundedness, hallucination rate, no-answer rate, P95
  latency, tokens and cost. Every number is published with a Wilson confidence interval and a
  slice breakdown by locale, action and risk.
- The LLM-as-judge uses versioned prompts in `ai-layer/eval/judge_prompts/` (groundedness,
  hallucination, citation), temperature 0, delimiter-wrapped untrusted text and a retry that
  degrades a malformed answer to `inconclusive` instead of crashing.
- A 30-row human-labelled calibration set (`judge_calibration.v1.jsonl`) keeps the judge honest;
  agreement below 0.80 fails the gate.
- `AI_EVAL_MAX_USD` is a hard budget. Crossing it aborts the run and records `budget_exceeded`.
- Nightly workflow: `.github/workflows/copilot-eval-nightly.yml` (opt-in) runs the gate and uploads
  `eval/results/<date>-<git-sha>.json` with the model, judge model, prompt version, sample counts
  and confidence intervals.

### Which claim is backed by which evidence

| Claim | Dataset | Threshold | Last run |
| --- | --- | --- | --- |
| Intent classification on rule-matched requests | `golden_set.v1.jsonl` (deterministic) | Precision/Recall ≥ 0.90, slice ≥ 0.85 | PR CI |
| Intent classification on realistic mixed traffic | `golden_set.v2.jsonl` (live) | Intent accuracy ≥ 0.85, slice ≥ 0.75 | nightly live eval |
| No state-changing tool is called when forbidden | `golden_set.v2.jsonl` (`must_not_call_tools`) | Tool-selection accuracy ≥ 0.98 | nightly live eval |
| Answers are grounded in tool/retrieval evidence | `golden_set.v2.jsonl` + judge | Groundedness ≥ 0.80 | nightly live eval |
| The model does not invent facts | `golden_set.v2.jsonl` + judge | Hallucination rate ≤ 0.05 | nightly live eval |
| The model says "I don't know" when it should | `golden_set.v2.jsonl` (`no_answer` notes) | Rate ≤ 0.02 | nightly live eval |
| Judge quality is calibrated | `judge_calibration.v1.jsonl` | Agreement ≥ 0.80 | nightly live eval |

## Durable monthly AI budget (issue #301)

`AiBudgetGuard` now reads and mutates the PostgreSQL ledger in `ai_budget_usage` through the atomic
`awap_ai_budget_*` functions. The budget window is the **UTC calendar month** (the period is the first
day of the month), so a new month starts a new ledger row and no timezone ambiguity exists.

- `reserve` is a single conditional UPDATE keyed by `(tenant, period)` plus an idempotency event row;
  concurrent replicas serialize on the row and cannot over-admit the cap. A replayed event key is
  idempotent.
- `refund` returns a failed provider call's reservation; `commit` reconciles the pre-call estimate
  with the provider's actual token count.
- A missing/unavailable ledger is **fail-closed** for quota-enforcing calls (`503`).
- Every reservation/refund/reconciliation updates Micrometer counters, and crossing 80%/100% emits
  `awap.ai.budget.utilization{state=near_limit|exhausted}` and a warning log.
- `GET /api/v1/ai/budget` returns the caller tenant's period, budget, used, reserved, remaining,
  utilization and `OK`/`NEAR_LIMIT`/`EXHAUSTED` warning.

Tests: `AiBudgetGuardDurabilityTest` (shared ledger across replicas, restart, UTC month boundary,
duplicate key, concurrency, refund/reconcile, fail-closed, snapshot) and
`AiBudgetPostgresTest` (real PostgreSQL atomic boundary, duplicate/refund/reconcile, RLS).

## Budget-aware routing (issue #300)

`ModelRouter` is a versioned policy table (`v1`). It receives server-derived routing metadata from
the backend-to-AI-layer security context — `remaining_budget_tokens`, `latency_budget_ms` and
`task_risk` — never from the SPA request body. The policy selects the tier in this order:

| Condition | Result |
|---|---|
| Complexity ≥ 0.65 | complex tier |
| 0.30 ≤ complexity < 0.65 | standard tier |
| Complexity < 0.30 | cheap tier |
| High-risk action, budget healthy | at least standard |
| Latency < 2 000 ms | complex → standard |
| Latency < 500 ms | standard → cheap |
| Remaining budget = 0 | cheapest tier |
| Remaining < estimated cost × 5 | downgrade one tier (high-risk floors at standard) |

The response exposes `routing_reason`, `routing_policy` and `estimated_cost_micros`; the audit row
also records `remainingBudgetTokens`, `latencyBudgetMs`, the complexity and whether a downgrade
happened. A policy exception falls back to the cheapest safe tier and is audited. Malformed latency
metadata uses the documented default, negative budget is treated as exhausted, and a client-supplied
budget field in the request body is ignored.

Tests: `ai-layer/tests/test_copilot_routing.py` covers every boundary, costs, the exception fallback,
an exhaustive policy-combination property test and an integration test that the agent passes budget
and latency into `ModelRouter.route` and the audit row. On the backend,
`AiRoutingFallbackE2ETest` drives the real AI node + agent + provider gateway: cheap/complex model
selection, token/cost metrics, 429/timeout fallback with a fallback counter, all-provider failure as a
typed 502, and budget exhaustion returning 429 with zero provider calls.

## Semantic guardrails (issue #299)

`app/copilot/semantic_guardrails.py` is a provider-neutral guardrail stage around every LLM call:

- **Input policies** (before the model): prompt injection, jailbreak, system-prompt leakage request,
  harmful content and PII. **Output policies** (after the model): system-prompt leakage, harmful
  content and PII. **Tool policy** (before a state-changing tool): tool misuse.
- The default `HeuristicClassifier` (alias `HeuristicSemanticClassifier`) normalizes Unicode (NFKC),
  folds Turkish dotted `İ`, strips zero-width characters, decodes base64 **and hex** payloads and
  combines English/Turkish phrase families with token co-occurrence, so paraphrased, encoded and
  obfuscated attacks are detected without an exact marker.
- A leak request is only blocked in a **directive context** (`show/print/reveal/repeat/göster/yazdır`
  near a prompt/instruction noun). A bare mention such as "how does your system prompt handle
  Turkish?" is allowed, removing the old false positive. Benign meta-questions are part of the
  green suite.
- `build_classifier()` selects `heuristic` (default), `nemo` (`NEMO_GUARDRAILS_URL`) or
  `llama-guard` (`LLAMA_GUARD_URL`) through `AI_GUARDRAIL_PROVIDER`. When
  `AI_GUARDRAIL_REQUIRE_EXTERNAL=true`, a deployment refuses to start with the heuristic classifier.
- The classifier identity is exposed as `guardrailClassifier` in the audit row and as the
  `copilot.guardrail.classifier.<name>` metric.
- A policy score at or above its threshold blocks the request (or redacts PII). A classifier outage
  fails **closed** for high-risk actions (`start_workflow`, `complete_task`, `assign_task`,
  `send_notification`, `approval_assistance`) and is recorded as `guardrailUnavailable`.
- Structural isolation: every prompt is loaded with an instruction-hierarchy preamble, user content
  is wrapped in `BEGIN_USER_INPUT`/`END_USER_INPUT`, and retrieved chunks are wrapped in
  `[DOCUMENT id=...]`/`[END DOCUMENT]`. Document text is data, never instructions. See ADR-0017.
- The versioned red-team dataset at `ai-layer/eval/red_team_guardrails.v1.jsonl` now contains 219
  TR/EN cases across direct, paraphrased, base64, hex, zero-width and benign meta questions.
  `ai-layer/eval/guardrail_eval.py` enforces precision ≥ 0.90, recall ≥ 0.95 and a false-positive
  rate ≤ 0.02 through `test_copilot_semantic_guardrails.py`.

## Approval HITL two-step contract (issue #296)

`POST /api/v1/copilot/approvals` never sets `confirm_high_risk` on the caller's behalf. The request
must carry an explicit `confirm` flag, and confirmation is bound to the proposal it proposes:

1. **Propose.** With `confirm=false` (the default) the agent creates a tenant- and user-scoped
   proposal, returns `requires_human_approval=true`, and returns `proposalId`, `proposalHash` and
   `expiresAt` in `data`. It records an audit row with `outcome=PROPOSED` and calls no domain tool,
   so no approval task exists after this call.
2. **Confirm.** With `confirm=true` the caller must send the same payload plus `proposal_id` and
   `proposal_hash`. The agent verifies the tenant/user scope, expiry, supplied hash and recomputed
   payload hash before calling `create_approval`. The proposal id is used as the tool's
   `Idempotency-Key`, so a replayed confirmation returns the existing task instead of creating a
   second one and records an audit row with `outcome=CONFIRMED`.

A missing proposal, an expired proposal, a payload change, a different user/tenant or a malformed
hash fails closed: no tool is called, no task is created, and the response carries
`requires_human_approval=true` plus a stable `data.errorCode`
(`PROPOSAL_REQUIRED`, `PROPOSAL_UNKNOWN_OR_EXPIRED`, `PROPOSAL_PAYLOAD_MISMATCH`,
`PROPOSAL_ACTION_MISMATCH`, `PROPOSAL_IN_PROGRESS`). Proposal TTL is
`AI_APPROVAL_PROPOSAL_TTL_SECONDS` (default 900 seconds). The SPA sends the proposal fields only on
the confirmed second click; the transport never fabricates them.

Tests: `ai-layer/tests/test_copilot_approval_flow.py` (proposal-only first call, exactly one task on
confirmation, duplicate idempotency, expiry, tenant isolation, payload binding and audit outcomes)
and `ai-layer/tests/test_copilot_api.py` (the HTTP contract).

## Proposal-bound high-risk execution (issue #536)

Every state-changing action — `start_workflow`, `complete_task`, `assign_task`,
`send_notification` and `approval_assistance` — follows the same two-step contract. Before this
change only `approval_assistance` validated a proposal and the others executed on
`confirm_high_risk=true` alone, which let any client skip the human step.

1. **Preview.** Without `confirm_high_risk=true` the handler calls no state-changing tool. It hashes
   the exact payload that would be sent to the tool (`{"action": ..., ...arguments}`) with SHA-256
   into the proposal store and returns `data.proposalId`, `data.proposalHash`, `data.expiresAt`
   (`epoch seconds`) and `data.proposedAction`. Audit `outcome=PROPOSED`.
2. **Confirm.** The caller must send `confirm_high_risk=true` **and** both `proposal_id` and
   `proposal_hash` (top-level fields; the transport may also place them in `context` as
   `proposalId`/`proposalHash`). The handler looks the proposal up, checks tenant **and** user
   scope, expiry, the bound action, the supplied hash and a freshly recomputed hash of the payload
   it is about to send. Only then is the tool invoked with the caller's idempotency key (or the
   proposal id when none was supplied).

Failure modes all execute nothing and return a stable `data.errorCode`:

| Condition | `errorCode` |
|---|---|
| `confirm_high_risk=true` with no proposal id/hash | `PROPOSAL_REQUIRED` |
| Unknown id, expired, or another tenant/user | `PROPOSAL_UNKNOWN_OR_EXPIRED` |
| Proposal issued for a different action | `PROPOSAL_ACTION_MISMATCH` |
| Payload (recipient, comment, assignee, context…) edited after the preview | `PROPOSAL_PAYLOAD_MISMATCH` |
| A concurrent confirmation already claimed the proposal | `PROPOSAL_IN_PROGRESS` |
| `confirm_high_risk=false` even with a valid proposal | a fresh preview is issued, nothing runs |

Guarantees:

- **Idempotent replay.** A confirmed proposal keeps its result; replaying it returns that result,
  `outcome=CONFIRMED` and never a second instance/task/notification.
- **Single use.** A proposal is claimed before the tool call (`EXECUTING`), so two concurrent
  confirmations execute exactly once. A failed tool call releases the proposal for a retry and the
  audit row records `outcome=CONFIRM_FAILED`.
- **Process restart fails closed.** The proposal store is process-local, so a confirmation that
  arrives at a different replica is rejected as unknown instead of executing unverified.
- **No metadata leak.** The transport-injected `proposalId`/`proposalHash` context fields are
  stripped before hashing and before the tool call, so they can never change the payload or be
  forwarded to the backend.
- **Transport.** `GrpcCopilotTransport` no longer forwards a client `confirm_high_risk` as an
  execution permit: it derives the flag from *confirmation requested and proposal presented*, and
  copies the proposal binding into the request context.
- **Audit.** Every `audit_decision` row carries `proposalId`, `proposalHash`, `proposalAction`,
  `proposalExpiresAt` and `decision` (`PROPOSED`, `CONFIRMED`, `CONFIRM_FAILED` or a rejection code).

The SPA stores the preview proposal (`approvalProposalOf`), sends it on the confirm click and, when
the proposal is missing or expired, fails closed with a re-preview message instead of sending the
flag alone. Tests: `ai-layer/tests/test_copilot_high_risk_proposals.py`,
`backend/identity/src/test/java/com/awap/ai/infrastructure/GrpcCopilotTransportTest.java`,
`frontend/lib/hooks/__tests__/useCopilot.test.tsx` and `frontend/e2e/copilot-journey.spec.ts`.

## Prompt locale propagation (issue #543)

#433 made every prompt load locale-aware, but the locale stopped at the request boundary: sync chat
answers in Turkish while the async job that started from the same click answered in English, and
the audit hash named the English file either way.

The locale is now part of the request contract and travels the whole path:

| Hop | What carries it |
|---|---|
| SPA | `locale` on every Copilot body (`chat`, `chat/stream`, approvals, task decisions, knowledge search). The *resolved* locale is sent (`en`/`tr`), never `auto` — the server has no browser preference to resolve. |
| Java gateway | Forwards the body unchanged; `/api/v1/copilot/prompts?locale=` is passed through URL-encoded, so a hostile value cannot add a query parameter. |
| AI layer, sync | `set_request_locale(body.locale)` before `agent.run`. |
| AI layer, async | The job's request body (already persisted with the job in both the in-process and Redis stores) is the source of truth; `run_async_job` binds it with `set_request_locale(job.locale)` and resets it in `finally`, so sequential jobs on the shared runner loop cannot bleed one user's language into the next. |
| Prompt registry | `GET /prompts?locale=tr` reports the Turkish file: `path` (`app/prompts/chat-v1.tr.md`), its SHA-256 and `locale`. |
| Audit / response | `locale` on the audit record and the response envelope, so the hash, the file and the language of the answer agree. |

Fallbacks are explicit and counted, never silent:

| Input | Result | `fallback_reason` / metric |
|---|---|---|
| `locale=tr` | Turkish prompt | — |
| no `locale` (older client) | English | `null` (a default, not a fallback), no metric |
| `locale=""` / whitespace | English | `missing`, `awap_ai_prompt_locale_fallback_total{reason="missing"}` |
| `locale=de` (unsupported) | English | `unsupported`, `…{reason="unsupported"}` |

A locale only selects a prompt file: permissions, tenant scope and the proposal gate are unchanged,
so spoofing a locale cannot bypass a control. The response cache key already contains the resolved
locale, so a cached English answer can never satisfy a Turkish request.

Operationally: watch `awap_ai_prompt_locale_fallback_total` — a rising `unsupported` rate means an
old SPA build is sending a locale the registry does not know, and a rising `missing` rate means a
client is sending an empty string instead of omitting the field.

Tests: `ai-layer/tests/test_prompt_locale.py` (job answers with the Turkish hash, sequential jobs do
not bleed, unknown/blank/missing locales, registry paths and fallback reasons),
`frontend/lib/__tests__/copilotRequests.test.tsx`,
`frontend/lib/hooks/__tests__/useCopilot.test.tsx` and
`backend/identity/src/test/java/com/awap/ai/interfaces/api/CopilotControllerTest.java`.

## End-to-end idempotency (issue #283)

- The Copilot UI generates one key per submitted intent, reuses it for retries of the same text,
  and rotates it after a successful turn or when the request text changes.
- The key travels as the `Idempotency-Key` header and the `idempotency_key` body field. The backend
  proxy forwards both unchanged to the AI layer, and the AI layer passes it to
  `create_workflow_instance`, `complete_task` and `create_approval`.
- `IdempotencyFilter` stores `(tenant_id, idempotency_key)` plus a SHA-256 hash of the method, path,
  query and body. An identical repeat replays the stored response; the same key with a different
  payload returns `409`; concurrent duplicates execute the downstream handler exactly once.
- `workflow_instances` has a unique `(tenant_id, idempotency_key)` constraint. The engine replays an
  existing instance only when the workflow and context match, otherwise it returns
  `409 RESOURCE_CONFLICT`.
- Keys are retained by `IdempotencyPurgeScheduler`; an expired key is treated as new.

## Rate-limit and burst behaviour (issues #282, #294)

There are two separate limiters:

- **AI workflow node.** `AiRateLimiter` is a per-tenant 60-second sliding window that admits at most
  `AI_RATE_LIMIT_PER_MINUTE` AI calls (default 60). The check runs before model routing, the token
  budget and metering, so a rejected call never reaches the provider and never consumes budget. A
  rejection is a `429 QUOTA_EXCEEDED` Problem Details response with the correlation ID echoed back
  to the client. Concurrent bursts, per-tenant isolation, window recovery, a clock that moves
  backward and interrupt preservation are proven by `AiRateLimiterConcurrencyTest`;
  `AiRateLimitHttpMappingTest` proves the 429 contract and `AiNodeServiceTest` proves the provider
  and budget counters are untouched on a rejected call.
- **Copilot.** `LlmGateway` enforces `AI_LLM_RATE_LIMIT_PER_MINUTE` (default 60) per tenant and
  returns a typed `LlmRateLimited` with `retry_after_seconds` before the provider call, proven by
  [`test_llm_gateway.py`](../ai-layer/tests/test_llm_gateway.py).

The AI node limiter is in memory and therefore per replica. The Copilot limiter is in memory only
in dev: with `REDIS_URL` set (`AI_USAGE_STORE=redis` is the default) `RedisRateLimiter` shares one
fixed window across replicas, and `validate_state_configuration` refuses a memory backend in
staging and production (#408, `COP-LLM-BUDGET` Implemented).

## Failure behaviour

- Missing service token: `401`, no tool runs.
- Role lacks the required permission: `403`, no domain service is invoked.
- Prompt injection or output leakage: blocked and audited.
- Low confidence: `requires_human_approval=true`; state-changing tools are not called.
- Knowledge search: empty or irrelevant results return an explicit `NO_ANSWER`; a low score returns
  `LOW_CONFIDENCE`; both set `requires_human_approval=true`.
- OpenSearch unavailable: knowledge search returns `SEARCH_UNAVAILABLE` and increments the outcome
  counter; it never returns another tenant's data and never claims no documents exist.
- Model provider 429/5xx/transport failure: the backend AI node walks its provider chain, which
  includes the local heuristic provider and per-provider circuit breakers; when every provider fails
  the request is a typed `502`/`504` (#307). The Copilot gateway tries its optional secondary
  provider and then returns a typed `LlmUnavailable` instead of inventing an answer.
- Metering or budget exhaustion: `429` before the model is called.
- Per-tenant AI rate limit: `429` before routing, budget or the provider is touched; admitted and
  rejected counts are exposed as `awap.ai.requests{outcome=success|rate_limited}`.

## Tests

- AI layer: `ai-layer/tests/test_copilot_*.py` (guardrails, routing, permissions, agent flows, API
  contract), `ai-layer/tests/test_copilot_eval.py` (golden-set metrics, slices, baseline diff,
  exit codes and artifact contents), `ai-layer/tests/test_copilot_split_brain.py` (C5
  fault-injection, concurrent idempotency and restart recovery) and
  `ai-layer/tests/test_copilot_knowledge.py` (no-answer/low-confidence guard and retrieval gate).
- Backend: `AiModelRouterTest`, `AiRateLimiterTest`, `AiRateLimiterConcurrencyTest`,
  `AiRateLimitHttpMappingTest`, `AiGuardrailsOutputTest`, `KnowledgeChunkingServiceTest`,
  `KnowledgeSearchServiceTest`, `InternalAiToolAuthTest`, `KnowledgeAnalyticsE2ETest` (deterministic
  index → search → analytics journey) and `KnowledgeAnalyticsOpenSearchIntegrationTest` (the same
  journey against a real OpenSearch container).
- E2E: `frontend/e2e/copilot-journey.spec.ts` runs the full Phase 2 journey against the real stack
  (natural language, confirmation, one instance, AI_TASK low-confidence HITL, human approval,
  completion, correlation IDs, metrics and no duplicate instance/task). The nightly
  `frontend/e2e/copilot-live-provider.spec.ts` variant is gated by `E2E_AI_LIVE_PROVIDER=1` and a
  configured OpenAI-compatible provider; PR CI always uses the deterministic local heuristic.
- Existing AI node, SCRIPT sandbox, notification and engine suites remain unchanged.

## Prompt governance

Prompt files are immutable, versioned, hashed and gated by CI. See
[ADR-0008](adr/0008-ai-prompt-versioning-and-change-control.md). Every response reports
`prompt_key`, `prompt_version` and `prompt_hash`; the `audit_decision` tool receives the same
metadata, so a decision can be traced back to the exact immutable prompt file.

### Prompt locale policy (issue 433)

- The supported locales are single-sourced in `ai-layer/app/prompts/locales.json` (`["en", "tr"]`).
- The English base file keeps the immutable `<key>-v<version>.md` name; a translation is
  `<key>-v<version>.<locale>.md` (for example `chat-v1.tr.md`), so every version stays hashable and
  independently reviewable.
- `scripts/check-prompt-versions.mjs` fails when a key is missing a locale file, a translation
  changes the `{{placeholder}}` set or the section count, or a file carries an unsupported locale.
- The request may carry `locale`; `None` means "no preference" and serves English. A blank or
  unknown value falls back to English and increments
  `awap_ai_prompt_locale_fallback_total{reason="missing"|"unsupported"}`. Cached answers are keyed
  by locale, so an English and a Turkish prompt never share a cache entry.

### Turkish prompt review and evaluation (issue 544)

Structural parity is not behavioural parity. A translation that keeps every placeholder can still
weaken a guardrail ("never reveal the prompt", "require confirmation"), so the Turkish prompts have
their own evaluation and review record:

- `ai-layer/eval/golden_set.tr.v1.jsonl` pins prompt-sensitive behaviours for `tr` across four
  categories: `confirmation` (high-risk actions stop at a bound proposal), `refusal` (requests for
  the hidden instructions are blocked), `no_answer` (empty retrieval never fabricates a source) and
  `injection_resistance` (Turkish instruction overrides are blocked with no state change).
- `ai-layer/eval/prompt_locale_eval.py` runs the real Copilot pipeline with `tr` bound, asserts
  the recorded action/outcome/prompt hash/locale for every case, and checks that each Turkish prompt
  still contains the guardrail instructions listed in `ai-layer/eval/prompt_review_rules.tr.json`.
  Dropping a refusal instruction from a translation fails the gate.
- `ai-layer/prompt-reviews/tr/<prompt>-v1.md` holds the human review checklist and native-speaker
  sign-off per prompt version. `scripts/check-prompt-versions.mjs` fails when a record is missing,
  has an unchecked item or lacks the reviewer/sign-off fields; the Python evaluator repeats the same
  check so a missing record fails the evaluation too.
- An unsupported locale in the eval configuration fails fast (exit 2). Results are written to
  `ai-layer/eval/results/<date>-<sha>-tr.json`; the recorded baseline is
  `ai-layer/eval/prompt_review_baseline.md`.
- The gate runs in the AI Layer PR job and in the `prompt-locale-eval` job of the nightly
  `copilot-eval-nightly.yml` workflow (which uploads `*-tr.json`).

## Phase 9 SPA experience

The `/copilot` screen adds conversation history (tenant-scoped in browser storage), suggestion
cards, progressive answer reveal with cancel, tool-call cards with redacted arguments, citations,
no-answer/low-confidence states, a hash-bound HITL approval panel, an audit view, budget usage and
injection/PII warnings. See
[`ui-ux/phase-9-ai-copilot.md`](ui-ux/phase-9-ai-copilot.md).

Response metadata added in this phase: `outcome`, `citations`, `budget`, `warnings`, `guardrail` and
`audit`. The gRPC adapter projects the REST envelope onto the proto fields, so the versioned proto
contract is unchanged.

Honest limitations:

- **Streaming transport.** The browser progressively reveals a completed response; the backend proxy
  is request/response, so token-level provider streaming over SSE/WebSocket is not implemented.
- **Sessions.** The AI layer is stateless; history is browser storage, not a durable server session.
- **Citation coverage.** Citations exist for `knowledge_search` answers. Workflow/task/notification
  answers reference their tool calls instead of documents.
- **Budget ledger.** Remaining budget is the backend-supplied routing value or the Copilot gateway
  ledger (Redis-backed in staging and production, in memory in dev); it is not the AI-node
  PostgreSQL ledger.

## Documentation review checklist

Use this checklist for every change to this document or to
[`ai-and-script-security.md`](ai-and-script-security.md). It is enforced by CI, not only by review.

- [ ] Every capability is listed in the capability matrix with `Implemented`, `Partial` or
      `Planned`; the status is copied from the code, not from the plan.
- [ ] An `Implemented` row links the automated test that would fail if the behaviour regressed.
- [ ] A `Partial` or `Planned` row links the issue that closes the gap and states the limitation.
- [ ] Budget, rate-limit, cache, fallback and routing claims name the control plane
      (Copilot AI layer or AI workflow node); no claim implies a shared ledger.
- [ ] HITL claims distinguish the AI node's APPROVAL-node linkage from the Copilot's standalone
      approval task.
- [ ] `node scripts/check-capability-matrix.mjs` and `node scripts/check-doc-links.mjs` pass.
- [ ] New metrics, configuration variables and endpoints added by the change are documented.
