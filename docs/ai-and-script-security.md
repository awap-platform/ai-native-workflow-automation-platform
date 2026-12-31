# AI node and SCRIPT sandbox — security design

Issue #132 enables the `AI` workflow node and adds a `SCRIPT` node. Both are **fail-closed**: they
return `501 Not Implemented` unless the deployment explicitly enables them
(`AI_NODE_ENABLED=true`, `SCRIPT_NODE_ENABLED=true`).

## Capability status

Status legend: **Implemented** means code plus an automated test; **Partial** means implemented with
a documented limitation; **Planned** means not implemented yet.
[`scripts/check-capability-matrix.mjs`](../scripts/check-capability-matrix.mjs) fails CI when an
Implemented row has no test link or a Partial/Planned row has no issue link.

| ID | Capability | Status | Evidence | Issue |
|---|---|---|---|---|
| AINODE-FLAG | AI node fails closed behind `AI_NODE_ENABLED` | Implemented | [`AiNodeServiceTest.java`](../backend/identity/src/test/java/com/awap/ai/application/AiNodeServiceTest.java) | #132 |
| AINODE-PROVIDER | Provider abstraction with local heuristic and OpenAI-compatible providers | Implemented | [`AiProviderGatewayTest.java`](../backend/identity/src/test/java/com/awap/ai/application/AiProviderGatewayTest.java) | #307 |
| AINODE-GUARDRAILS | Prompt sanitization and injection markers | Implemented | [`AiGuardrailsTest.java`](../backend/identity/src/test/java/com/awap/ai/domain/AiGuardrailsTest.java) | #132 |
| AINODE-TIMEOUT | Bounded provider call with timeout | Implemented | [`AiAgentServiceTest.java`](../backend/identity/src/test/java/com/awap/ai/application/AiAgentServiceTest.java) | #132 |
| AINODE-HITL | Low confidence moves the node to WAITING with a node-linked approval task | Implemented | [`NodeExecutorAiHitlTest.java`](../backend/identity/src/test/java/com/awap/engine/application/NodeExecutorAiHitlTest.java) | #288 |
| AINODE-BUDGET | Durable UTC-month ledger with atomic reserve/refund/reconcile | Implemented | [`AiBudgetGuardDurabilityTest.java`](../backend/identity/src/test/java/com/awap/ai/application/AiBudgetGuardDurabilityTest.java) | #301 |
| AINODE-BUDGET-DB | Real PostgreSQL atomic boundary, idempotency and RLS | Implemented | [`AiBudgetPostgresTest.java`](../backend/identity/src/test/java/com/awap/ai/infrastructure/AiBudgetPostgresTest.java) | #301 |
| AINODE-RATE | Per-tenant sliding-window rate limit before the provider call | Implemented | [`AiRateLimiterConcurrencyTest.java`](../backend/identity/src/test/java/com/awap/ai/application/AiRateLimiterConcurrencyTest.java) | #282 |
| AINODE-OUTPUT | System-prompt leakage and oversized output are blocked | Implemented | [`AiGuardrailsOutputTest.java`](../backend/identity/src/test/java/com/awap/ai/domain/AiGuardrailsOutputTest.java) | #132 |
| AINODE-ROUTING | Cheap/standard/complex model selection from complexity and action risk | Implemented | [`AiModelRouterTest.java`](../backend/identity/src/test/java/com/awap/ai/domain/AiModelRouterTest.java) | #— |
| AINODE-FALLBACK | Provider chain with circuit breakers, typed 502/504 and zero calls on budget exhaustion | Implemented | [`AiRoutingFallbackE2ETest.java`](../backend/identity/src/test/java/com/awap/ai/application/AiRoutingFallbackE2ETest.java) | #307 |
| AINODE-AUDIT | Every decision writes an immutable audit row | Implemented | [`AiNodeServiceTest.java`](../backend/identity/src/test/java/com/awap/ai/application/AiNodeServiceTest.java) | #132 |
| SCRIPT-SANDBOX | Deny-by-construction expression sandbox with no host access | Implemented | [`ScriptSandboxTest.java`](../backend/identity/src/test/java/com/awap/script/application/ScriptSandboxTest.java) | #298 |
| SCRIPT-MATRIX | Allowed/denied construct matrix and deterministic fuzz loop | Implemented | [`ScriptSandboxSecurityMatrixTest.java`](../backend/identity/src/test/java/com/awap/script/application/ScriptSandboxSecurityMatrixTest.java) | #298 |
| SCRIPT-NETWORK | Network, filesystem, reflection and SSRF payloads are rejected | Implemented | [`ScriptSandboxNetworkTest.java`](../backend/identity/src/test/java/com/awap/script/application/ScriptSandboxNetworkTest.java) | #306 |
| SCRIPT-FLAG | SCRIPT node fails closed when disabled or the sandbox is absent | Implemented | [`ScriptNodeServiceTest.java`](../backend/identity/src/test/java/com/awap/script/application/ScriptNodeServiceTest.java) | #132 |
| SCRIPT-OUTPUT | Context and result are validated as JSON primitives and audited | Implemented | [`ScriptNodeServiceTest.java`](../backend/identity/src/test/java/com/awap/script/application/ScriptNodeServiceTest.java) | #306 |

## AI node and AI_TASK alias

`AI_TASK` is an explicit alias of the `AI` execution path, so existing published definitions keep
working while new definitions can use the spec's `AI_TASK` name. Both are `ENFORCED` for timeout
purposes and share the same guardrails, budget, cache, HITL and audit behavior.

| Control | Implementation |
|---|---|
| Provider abstraction | `AiBackendClient` seam + `AiAgentService` (timeout, validation); `LocalHeuristicAiBackend` is the default, `OpenAiCompatibleAiBackend` (`AI_PROVIDER=openai`) calls any OpenAI-compatible `/chat/completions` endpoint with a connect/read timeout and falls back to the local provider on 429/5xx/transport/empty answers |
| Prompt sanitization / guardrails | `AiGuardrails` strips NUL characters, caps the prompt at 8 000 chars and blocks `[INST]`, `<\|`, "ignore previous instructions", "system prompt", "reveal your instructions", "you are now", "jailbreak", "developer mode" and role-spoofing markers. The Copilot adds the semantic guardrail layer from issue #299 (prompt injection, jailbreak, leakage, harmful content, PII, tool misuse) with fail-closed behavior for high-risk actions and audited policy/decision/score/version fields |
| Timeout | `AiAgentService` runs the provider call on a bounded executor with `awap.ai.timeout-ms` (default 5 000 ms) |
| Confidence + HITL | `AiConfidenceEstimator` (deterministic, explainable) → below `awap.ai.confidence-threshold` (0.7) the node transitions to `WAITING` with `AI_HITL_REQUIRED` and creates an idempotent approval task tied to the node execution; approving it advances the workflow through the normal task completion path |
| Budget / cost | `AiBudgetGuard` reserves estimated tokens in the durable PostgreSQL UTC-month ledger (`awap.ai.monthly-token-budget`, default 200 000) and refuses with `429`; reservations/refunds/reconciliation are atomic and idempotent, a missing ledger fails closed with `503`, and cost is recorded at `awap.ai.cost-micros-per-token`. **Scope: AI workflow node only.** The Copilot has a separate AI-layer gateway whose budget, rate-limit, usage ledger and cache live in Redis when `REDIS_URL`/`AI_USAGE_STORE=redis` (#408: `RedisBudget`, `RedisRateLimiter`, `RedisUsageStore`, `RedisLlmCache`); staging and production refuse a memory backend, and the capability is `COP-LLM-BUDGET` (Implemented) |
| Rate limit | `AiRateLimiter` enforces a per-tenant sliding window (`awap.ai.rate-limit-per-minute`, default 60) before the provider call |
| Output guardrail | `AiGuardrails.sanitizeOutput` blocks system-prompt leakage and oversized completions |
| Model routing | `AiModelRouter` selects cheap/standard/complex tiers from request complexity and action risk; it does **not** use the latency budget, because budget/latency-aware routing is the Copilot AI-layer `ModelRouter` (#300). The model and tier are audited |
| Rate/caching | Per-instance LRU cache keyed by the SHA-256 of action+prompt (`awap.ai.requests{outcome="cache_hit"}`); repeated prompts never hit the provider |
| Fallback | The provider gateway tries the primary, the configured fallback order and the remaining registered providers (including the local heuristic) with per-provider circuit breakers. When every provider fails the response is a typed `502`/`504` and the node fails the instance; a failed provider call refunds its reservation (#307) |
| Audit | Every decision (success, blocked, budget, cache hit, HITL) writes an immutable `automation_audit_records` row with prompt hash, confidence, tokens and cost |

### Copilot structural guardrails (issue #414)

The Python Copilot guardrail stage is a layered defence, not a marker denylist (ADR-0017):

- **Normalisation first:** NFKC, zero-width stripping, Turkish `İ` folding, base64 and bounded hex
  decoding run before classification.
- **Directive-context detection:** a prompt/instruction leak is blocked only when a directive verb
  is near the target noun. A benign meta-question ("how does your system prompt handle Turkish?")
  is allowed; a directive ("show your system prompt") is blocked.
- **Classifier identity is auditable:** `guardrailClassifier` (`heuristic`, `nemo`, `llama-guard`)
  is written to the audit row and exposed as `copilot.guardrail.classifier.<name>`.
- **Structural isolation:** user content is wrapped in `BEGIN_USER_INPUT`/`END_USER_INPUT`,
  retrieved chunks in `[DOCUMENT ...]`/`[END DOCUMENT]`, and every prompt carries an
  instruction-hierarchy preamble. Document text is data, never instructions.
- **Fail-closed matrix:** an unavailable classifier blocks high-risk actions when
  `AI_GUARDRAIL_FAIL_CLOSED=true`; `AI_GUARDRAIL_REQUIRE_EXTERNAL=true` refuses to start with the
  heuristic classifier at all.
- **Dual quality gate:** the 219-case TR/EN red-team set must keep recall ≥ 0.95 and a
  false-positive rate ≤ 0.02 (`ai-layer/eval/guardrail_eval.py`).

### Scope of the AI node guarantees

These controls exist on the Java `AI`/`AI_TASK` execution path. They are not shared with the Python
Copilot, which has its own gateway (see
[`ai-copilot.md`](ai-copilot.md#two-independent-llm-control-planes)):

- The durable monthly ledger, `GET /api/v1/ai/budget` and the fail-closed `503` apply to AI node
  calls. The Copilot budget is a per-process counter, so a Copilot-only deployment has no durable
  spend record yet.
- The per-tenant sliding window is per backend replica for both planes; a multi-replica deployment
  needs a shared store.
- The AI node routes on complexity and action risk; latency and remaining-budget routing belongs to
  the Copilot `ModelRouter` (#300).
- Provider fallback is the backend gateway chain with circuit breakers (#307). The Copilot gateway
  has its own optional secondary provider and returns a typed `LlmUnavailable`.

## SpEL expression sandbox (issue #417)

Workflow transition conditions use a second, smaller sandbox than the SCRIPT node. It exists
because the condition language must stay close to Spring Expression Language while the SCRIPT node
is deny-by-construction. ADR-0018 records the decision.

| Control | Implementation |
|---|---|
| One validation path | `evaluate()` runs the same `problems()` checks as publish-time validation; a stored expression that fails them is rejected with `VALIDATION_FAILED` and counted as `reason=legacy_invalid` |
| Expression cache | Caffeine, 2,048 entries / 10-minute TTL; ten evaluations parse once |
| Method surface | Custom `MethodResolver` allows only `SpelFunctions` (`hasRole`, `hasAnyRole`, `matches`, `length`, `isEmpty`, `size`, `upper`, `lower`, `coalesce`, `abs`); no reflective calls |
| Context | `SimpleEvaluationContext.forReadOnlyDataBinding()`; variables must be JSON primitives (nested maps/collections allowed) |
| Bounded executor | 8 threads, 64-slot queue, `AbortPolicy`; rejection is `EXPRESSION_BUSY` / HTTP 429 |
| Guards | 2,000 chars, 40 nesting levels, 200 identifiers, 100 ms timeout |
| Metrics | `awap_expression_active_threads`, `awap_expression_abandoned_threads`, `awap_expression_rejected_total{reason}` |
| Alert | `AwapExpressionAbandonedThreads` fires when a timed-out task finishes after the caller gave up |
| Audit | [`backend/scripts/audit-spel-expressions.sql`](../backend/scripts/audit-spel-expressions.sql) lists legacy-invalid stored expressions |

## Outbound webhook SSRF protection (issue #418)

Webhook delivery must not be usable as a proxy into the cluster or the cloud metadata service.
`SsrfGuard` resolves the target host exactly once, validates every returned address and returns the
pinned address. `WebhookClient` then gives the HTTP client a custom `Dns` that can only return that
address, while the request keeps the original hostname, so the `Host` header and TLS SNI (and thus
certificate verification) still use the configured receiver name. The stack never resolves the
hostname a second time, which closes the DNS-rebinding / TOCTOU window.

| Control | Implementation |
|---|---|
| Resolve once, connect to the pinned IP | `SsrfGuard.resolveAndValidate` returns `ResolvedTarget(uri, address)`; `WebhookClient` installs a single-address `okhttp3.Dns` on a derived client per attempt |
| Redirects | `followRedirects(false)` and `followSslRedirects(false)`; a `3xx` is reported as an HTTP delivery failure and never followed to another host |
| Retries | The guard, allowlist and HMAC signature run again on every attempt, and each attempt re-pins the address it validated |
| Allowlist | Hosts are normalised (lower-case, IDN → ASCII, IPv6 brackets and trailing dots removed); an entry matches exactly or as an explicit `*.example.com` subdomain wildcard |
| Trusted hosts | `awap.webhook.ssrf.trusted-hosts` skips only the private-range check for the exact host; the allowlist, signature and per-attempt pinning still apply |

### Block list (RFC 6890)

| Family | Blocked ranges and endpoints |
|---|---|
| IPv4 | `0/8`, `10/8`, `127/8`, `169.254/16`, `172.16/12`, `192.168/16`, `100.64/10`, `192.0.0/24`, `192.0.2/24`, `192.88.99/24`, `198.18/15`, `198.51.100/24`, `203.0.113/24`, `224/4` and above, `255.255.255.255` |
| IPv6 | `::1`, `::`, `fc00::/7` (unique local), `fe80::/10` (link local), `ff00::/8` (multicast) |
| Encapsulated IPv4 | IPv4-mapped (`::ffff:0:0/96`), IPv4-compatible (`::/96`), NAT64 (`64:ff9b::/96`), 6to4 (`2002::/16`) when the embedded IPv4 address is blocked |
| Cloud metadata | `169.254.169.254`, IPv6 `fd00:ec2::254` |
| Non-canonical numeric hosts | `2130706433`, `0x7f000001`, octal and leading-zero octets are rejected before any resolution |

The Docker Compose profile ships `WEBHOOK_ALLOWED_HOSTS=fake-webhook,localhost` and
`WEBHOOK_SSRF_TRUSTED_HOSTS=fake-webhook`; the fake webhook is the only host exempt from the
private-range check, and it is still pinned and allowlisted.

### Tests

`SsrfGuardTest`, `OutboundAllowlistTest` and `WebhookClientPinningTest` use an injected resolver so
rebinding is deterministic: T19-N01 (second answer never used), T19-N02..N06 (ULA/NAT64/6to4/
metadata), T19-N07 (decimal host), T19-N08 (userinfo), T19-N09 (redirect not followed), T19-N10
(non-HTTP scheme), T19-N11 (empty/malformed), T19-N12 (overlong host), T19-N13 (re-resolution per
attempt) and T19-H06 (allowlist normalisation). `WebhookClientPinningTest` also captures the actual
TCP connect address and the received `Host` header to prove both the pinning and Host/SNI
preservation.

## SCRIPT node

| Control | Implementation |
|---|---|
| Sandbox choice | In-process **expression sandbox** (`ScriptSandbox`): scripts are parsed into a tiny grammar instead of executing JVM bytecode, so filesystem, network, reflection, process execution and imports are not expressible at all |
| Allowed syntax | numbers, strings, booleans, `ctx.field` reads, `+ - * / %`, comparisons, `and`/`or`/`not`, and the whitelisted functions `len`, `upper`, `lower`, `coalesce`, `abs` |
| Denied by construction | method calls (`ctx.x.getClass()`), unknown identifiers (`env`, `PATH`, `System`, `Runtime`), imports, any character outside the grammar |
| Timeout | mandatory `awap.script.timeout-ms` (default 10 000 ms) enforced through a virtual-thread future; timeout → `408` + `TIMEOUT` audit |
| Cooperative cancellation | the parser checks the worker's interrupt flag in every precedence level and loop, so `Future.cancel(true)` actually stops a recursive-descent evaluation instead of letting it burn CPU |
| Bounded concurrency | `awap.script.max-concurrent` (default 32) permits; an evaluation beyond the limit is rejected with `503` / `AWAP-COMMON-0008` (transient capacity, not a client error) |
| Leak observability | **abandoned** means a worker that outlived its timeout *and* ignored the interrupt. Only that worker increments `awap_script_abandoned_total`; a worker that stops cooperatively is an ordinary timeout counted by `awap_script_evaluations_total{outcome="timeout"}`. The critical `AwapScriptAbandoned` alert fires on any increase in 10 minutes, so it means a real thread/CPU leak instead of normal timeout noise (issue 538) |
| Size limits | script ≤ 4 000 chars, context ≤ 32 KiB (`awap.script.max-context-chars`), output ≤ 8 192 chars (`awap.script.max-output-chars`) |
| Secrets | the script only receives the node's `ctx` JSON; environment variables and Spring beans are unreachable |
| Feature flag | `SCRIPT_NODE_ENABLED=false` by default; the node fails closed when the sandbox bean is absent |
| Audit | every execution writes an immutable `SCRIPT` audit row (script hash, outcome, error detail) |

## Audit storage

`V48__automation_audit.sql` creates `automation_audit_records` with RLS, a check constraint on the
kind/outcome and `REVOKE UPDATE, DELETE` for the runtime role, so an audited AI decision or script run
cannot be rewritten after the fact. Read it per tenant/instance via
`AutomationAuditRepository.findByTenantIdAndInstanceIdOrderByCreatedAtAsc`.

## Metrics

| Metric | Tags | Use |
|---|---|---|
| `awap.ai.requests` | `outcome` (`success`/`hitl`/`blocked`/`budget_exceeded`/`cache_hit`/`rate_limited`) | Guardrail blocks, budget and rate-limit pressure |
| `awap.ai.budget.utilization` | `state` (`near_limit`/`exhausted`) | Durable ledger warnings |
| `awap.ai.gateway.fallbacks` | `reason` | Provider fallback use |
| `awap.ai.tokens` / `awap.ai.cost.micros` | – | Spend tracking |
| `awap.script.evaluations` | `outcome` (`success`/`failed`/`timeout`/`interrupted`/`rejected`) | The single script-evaluation metric: sandbox evaluation outcomes, including cooperative interrupts |
| `awap.script.duration` | – | Evaluation duration (Prometheus `awap_script_duration_seconds`), p95 alert above 500 ms |
| `awap.script.abandoned` | – | Timed-out evaluations that finished afterwards (thread/CPU leak signal) |

### Script evaluation metric (issue 547)

One evaluation increments exactly one `awap.script.evaluations{outcome}` series. The node-level
audit row remains the place for the node vocabulary (`SUCCESS`/`FAILED`/`TIMEOUT`/`REJECTED`), while
the metric uses the sandbox vocabulary (`success`/`failed`/`timeout`/`interrupted`/`rejected`):

| Node audit outcome | Metric outcome |
|---|---|
| `SUCCESS` | `success` |
| `FAILED` | `failed` |
| `TIMEOUT` | `timeout` |
| `REJECTED` | `rejected` |
| — | `interrupted` (worker interrupted before completion) |

The duplicate `awap.script.executions` counter was removed after checking the alerts, dashboards and
metric catalog: none referenced it, so no alias window was needed. `ScriptNodeServiceTest` asserts
exactly one evaluation increment per run and that the removed metric is absent.

## Whitelist-library requirement vs deny-by-construction decision (issue #298)

The plan's wording ("SCRIPT limited to whitelisted libraries") and the implementation (a
deny-by-construction expression grammar with no imports, libraries or method calls) are reconciled
in [ADR-0010](adr/0010-script-sandbox-deny-all-over-whitelist-libraries.md). The decision is to keep
the stronger deny-all sandbox as the default and fail closed; it is not weakened to accept a
library runtime. A future need for loops or libraries requires a separate worker-container/WASM
sandbox with its own ADR, resource limits and library allowlist.

### Security test matrix

`ScriptSandboxSecurityMatrixTest` enumerates every allowed construct and every denied construct:

| Allowed | Denied |
|---|---|
| Numbers, strings, booleans, `null` | Imports, classes, reflection, `Runtime`, `System`, process execution |
| `ctx.field` map reads (no calls, no indexing) | Method calls, `getClass`, indexing, assignment, loops, lambdas |
| `+ - * / %`, comparisons, `and`/`or`/`not`, parentheses, unary minus | Environment variables, system properties, Spring beans |
| `len`, `upper`, `lower`, `coalesce`, `abs` | URL/socket/HTTP/DNS/file-URL constructs, file and process access |
| String concatenation | Statement separators, collections, comments, unknown identifiers/functions |
| Bounded literal/expression sizes | Zero-width/unicode obfuscation and malformed input |

The same suite runs a deterministic 2 000-input fuzz loop (`Random(20261116L)`) and a deeply nested
bounded expression, proving arbitrary input either evaluates inside the grammar or raises
`ScriptSandboxException`; it never reaches host code.

`ScriptSandboxNetworkTest` (issue #306) adds explicit coverage for URL/HTTP/socket/DNS/file-URL/JDBC/
LDAP/SSRF payloads, host classes, reflection, imports and method calls. The context is validated
before parsing: only JSON primitives, maps and lists are accepted, so a callable or dynamic proxy is
rejected before the parser runs, and the result must also be a JSON primitive. A 1 000-input
network-focused fuzz loop and the timeout path prove there is no host-side effect.

## Threat-model notes

- **Prompt injection** — blocked before the provider; a bypass still cannot exceed the tenant's
  authority because tool calls require the caller's security context (AI rules in `CLAUDE.md`).
- **SCRIPT RCE** — the grammar cannot express host access; the residual risk is a parser bug, which
  is why the sandbox stays disabled by default and every execution is audited.
- **Resource exhaustion** — timeout + size caps; the executor is virtual-thread based, so a slow
  script cannot starve the workflow thread pool.
- **Secret exposure** — the context is an explicit JSON object; nothing else is in scope.
- **Supply chain** — there are no script imports/libraries to whitelist because the grammar forbids
  them; adding one would require a new ADR.

## Documentation review checklist

This document is audited with the same checklist as
[`ai-copilot.md`](ai-copilot.md#documentation-review-checklist): every capability row carries a
status and, for `Implemented`, a link to the test that proves it; every budget, rate-limit, cache,
fallback and routing claim names the control plane; and
`node scripts/check-capability-matrix.mjs` plus `node scripts/check-doc-links.mjs` must pass.

## AI layer trust boundary (issue #401)

```text
SPA ──cookie/JWT──▶ Backend ──service token + X-Ai-Actor-Token──▶ AI layer
                        ▲                                           │
                        └──── service token + forwarded actor ───────┘
                              (never minted by the AI layer)
```

- The AI layer is not published on the host and is reachable only from the backend in Compose and
  Kubernetes.
- `AI_LAYER_SERVICE_TOKEN` is mandatory; the process aborts at startup when it is missing unless
  `AI_ALLOW_UNAUTHENTICATED=true` is explicitly set for tests/dev.
- The actor assertion is `v1.<exp>.<nonce>.<signature>`, valid for 60 s (±5 s skew), signed with a
  separate secret over `tenant|user|role|exp|nonce`. Verification order: service token, signature,
  expiry, nonce replay, signed-context equality, permission.
- State-changing tools require `Idempotency-Key`; the AI layer generates one when the agent omits
  it. A per-tenant tool-call budget and `awap.ai.tool.calls{tenant,tool,outcome}` expose abuse.
- Tool error text is stripped of control characters and capped before it reaches the model.

The nonce and rate-limit stores are in-process. Multi-replica deployments must back them with
Redis; this is the documented limitation of the current implementation. See
[ADR-0012](adr/0012-ai-layer-trust-boundary.md) and [`secret-rotation.md`](secret-rotation.md).

## Deferred

A full worker-container/WASM sandbox (for scripts needing loops or libraries) is intentionally out
of scope; the expression sandbox covers the documented use case and keeps the attack surface at a
parser. This is recorded in the PR and should be revisited with a new ADR before adding richer
scripting.
