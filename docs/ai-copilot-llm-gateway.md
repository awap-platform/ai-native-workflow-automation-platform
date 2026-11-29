# Copilot LLM gateway: budget, rate limit, cache and fallback (issue #294)

Every Copilot model call now goes through `app/copilot/llm_gateway.py` instead of calling
`LlmClient` directly.

## Controls

| Control | Behaviour |
|---|---|
| Monthly tenant budget | Reserves `estimated_prompt_tokens + max_output_tokens` under a lock before the provider call. Over-budget raises `LlmBudgetExceeded` (HTTP 429) without a provider call. The reservation is settled to actual completion tokens on success and released on total failure. |
| Per-minute rate limit | Sliding 60-second window per tenant. Exceeding it raises `LlmRateLimited` (HTTP 429) with `Retry-After`. |
| Cache | Tenant + prompt hash + model + message key, LRU + TTL. A hit returns `provider="cache"`, zero token/cost usage and no provider call. |
| Fallback | Optional secondary client. Primary exceptions or empty content fall back and record the neutral reason (`RuntimeError`, `empty`, ...). If every provider fails, `LlmUnavailable` (HTTP 503) is raised; no answer is fabricated. |
| Usage ledger | Idempotent rows keyed by `(tenant, request_key, prompt_hash, model)`. A repeated request key returns the completed result without a second provider call. |

A failed usage write is fail-closed: the gateway raises `LlmUnavailable` rather than returning an
unaudited answer.

## Cost and token estimation

`estimate_tokens(text) = ceil(len(text) / 4)` (minimum 1). Admission reserves the prompt estimate
plus `AI_LLM_MAX_OUTPUT_TOKENS`; the usage row records actual prompt/completion estimates and
`cost_micros = tokens * AI_LLM_COST_MICROS_PER_TOKEN`.

## Response and audit

`CopilotResponse` gains `provider` and `fallback_reason` (also in the protobuf contract, fields 15
and 16). Chat tool calls carry `{provider, cached, fallbackReason}`. The immutable audit payload adds:

- `provider`, `fallbackReason`
- `llmTokens`, `llmCostMicros`
- `cacheHit`

## Errors

| Exception | HTTP | Retry-After |
|---|---|---|
| `LlmBudgetExceeded` | 429 | seconds to the first day of the next month |
| `LlmRateLimited` | 429 | seconds until the oldest request leaves the window |
| `LlmUnavailable` | 503 | 5 seconds (or 30 for a usage-store failure) |

The body carries `code` (`AI_BUDGET_EXCEEDED`, `AI_RATE_LIMITED`, `AI_UNAVAILABLE`) and a
user-facing `detail`.

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `AI_LLM_MONTHLY_BUDGET_TOKENS` | `1000000` | Per-tenant monthly token budget; `0` disables. |
| `AI_LLM_RATE_LIMIT_PER_MINUTE` | `60` | Per-tenant per-minute calls; `0` disables. |
| `AI_LLM_CACHE_TTL_SECONDS` | `30` | LLM text cache TTL; `0` disables. |
| `AI_LLM_CACHE_MAX_ENTRIES` | `256` | Cache size cap. |
| `AI_LLM_COST_MICROS_PER_TOKEN` | `2` | Cost unit used in usage rows. |
| `AI_LLM_MAX_OUTPUT_TOKENS` | `1024` | Reservation headroom. |
| `AI_USAGE_STORE` | `redis` when `REDIS_URL` is set | `redis` or `memory` budget/ledger backend. |
| `AI_CACHE_BACKEND` | `redis` when `REDIS_URL` is set | `redis` or `memory` cache backend. |
| `AI_JOB_STORE` | `redis` when `REDIS_URL` is set | `redis` or `memory` async-job backend. |
| `REDIS_URL` | unset | Shared state endpoint (`rediss://` + ACL in production). |

## Shared state (issue #408)

`AI_USAGE_STORE=redis` (the default when `REDIS_URL` is set) puts the budget, rate limit, usage
ledger and cache in Redis, so two replicas share one quota and one cache:

- budget key `awap:llm:budget:{tenant}:{YYYY-MM}`; admission is a single atomic `INCRBY` and a
  rejected reservation is rolled back, so concurrent replicas cannot admit more than the limit;
- rate key `awap:llm:rate:{tenant}:{minute}` with `INCRBY` + `EXPIRE` (fixed window, `Retry-After`
  to the next minute);
- usage rows `awap:llm:usage:{tenant}` (hash) with idempotent `SET NX` rows and a 40-day TTL;
- cache `awap:llm:cache:{tenant}:{prompt}:{model}:{message}` with `SETEX`;
- completed idempotent results `awap:llm:result:{tenant}:{request_key}` so a replay on another
  replica returns the answer without a second provider call.

`AI_JOB_STORE=redis` moves async jobs to `awap:job:{tenant}:{job_id}` (+ an id index and a hashed
idempotency key), so a job submitted to replica A can be polled on replica B.

**Fail-closed:** every Redis command goes through a short-timeout circuit breaker. A store error
before admission raises `LlmUnavailable` (no provider call), and a failed usage write still raises
instead of returning an unaudited answer. Staging/prod **refuse to start** when any backend is
`memory` (`validate_state_configuration`), because per-replica budgets are unsafe behind a load
balancer. A `rediss://` URL plus a per-service ACL is the production credential.

## Tests

- `tests/test_llm_gateway.py`: exact tokens/cost, cache tenant/model scoping, budget rejection before
  the provider, rate-limit retry-after, fallback reasons, all-failed typed error with reservation
  release, idempotent request keys, fail-closed usage store, concurrent budget/rate admission,
  monthly reset, ledger idempotency/reconciliation, cache eviction.
- `tests/test_llm_gateway_api.py`: 429 budget, 429 rate limit with `Retry-After`, 503 outage.
