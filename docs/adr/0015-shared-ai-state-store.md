# ADR-0015: Shared AI state for a multi-replica Copilot

- **Status:** Accepted
- **Date:** 2026-11-29
- **Issue:** #408
- **Related:** #294 (gateway), #290 (async jobs/response cache), #409 (metrics scrape),
  `docs/ai-copilot-llm-gateway.md`, `docs/ai-latency-and-async-jobs.md`

## Context

Every quota mechanism in the AI layer lived in process memory: the monthly token budget, the
per-minute rate limit, the usage ledger, the prompt/response cache and the async job registry.
Production runs two replicas (and `UVICORN_WORKERS` scales the same state again), so the effective
budget and rate limit were multiplied, the cache hit rate was divided, and a job submitted to one
replica returned 404 when polled from another.

## Decision

1. **Redis implementations behind the existing seams.** `RedisUsageStore`, `RedisBudget`,
   `RedisRateLimiter`, `RedisLlmCache`, `RedisResponseCache` and `RedisJobStore` implement the same
   duck-typed interfaces as the in-memory classes. Tests and dev keep the memory versions.
2. **Atomic admission without Lua.** Budget admission is a single `INCRBY` on
   `awap:llm:budget:{tenant}:{YYYY-MM}`. A reservation is admitted only when the post-increment
   value is within the limit; a rejected increment is rolled back with `DECRBY`. Redis serialises
   increments, so concurrent replicas cannot admit more than the limit. `settle` applies
   `actual - estimate` and `release` subtracts the estimate. This is easier to reason about and to
   test than a Lua script, and the invariant is the same for a single-key counter.
3. **Rate limit.** A fixed-window counter `awap:llm:rate:{tenant}:{minute}` with `INCRBY` +
   `EXPIRE`; the 429 carries `Retry-After` to the next minute.
4. **Idempotency.** Usage rows are `SET NX` entries in a per-tenant hash with a 40-day TTL.
   Completed request results are stored at `awap:llm:result:{tenant}:{request_key}`; a concurrent
   duplicate sees the in-flight marker and receives `503` instead of calling the provider twice.
5. **Jobs and caches.** Jobs are JSON documents at `awap:job:{tenant}:{id}` with an id→tenant index
   and a hashed idempotency key. The whole-response cache and the prompt cache are `SETEX` entries;
   tenant ids are part of every key.
6. **Fail closed.** All Redis calls go through `RedisState`: 200 ms socket timeouts, no retries and
   a 5-second circuit breaker. A store failure before admission raises `LlmUnavailable` with no
   provider call; a failed usage write still raises instead of returning an unaudited answer. A
   cache failure degrades to a miss only after admission has succeeded.
7. **Startup guard.** `AI_USAGE_STORE`, `AI_CACHE_BACKEND` and `AI_JOB_STORE` select `redis` or
   `memory`; a `redis` selection requires `REDIS_URL`; staging/prod refuse `memory` at startup.
8. **Metrics.** `prometheus_client` counters/histograms mirror the existing JSON metrics and are
   served at `/metrics`; Prometheus aggregates them across replicas.

## Consequences

- One tenant budget, one rate window, one cache and one job registry exist per deployment, not per
  replica.
- Redis is now a hard dependency for LLM calls in staging/prod. A Redis outage fails Copilot calls
  closed; this is the documented cost guarantee trade-off.
- The memory backend remains for tests/dev and is refused in staging/prod.
- Every key has a TTL and tenant-scoped cardinality; `DBSIZE` and Redis latency should be monitored.

## Known limitations / follow-ups

- The gateway is synchronous while the FastAPI handlers are async; the sync Redis client runs with
  a 200 ms timeout. Converting the gateway to `redis.asyncio` end to end is a follow-up if the
  blocking time becomes visible in p95.
- There is no nightly reconciliation job comparing Redis to a second durable ledger because there
  is only one ledger: totals are computed from the same idempotent rows. `reconcile(tenant)`
  returns rows/tokens/cost for operators and a future audit export.
- `RedisJobStore` relies on TTL rather than a global capacity counter; a Redis memory policy must
  keep the job namespace bounded. The memory backend still enforces `AI_JOB_MAX_JOBS`.
- `/metrics` is intentionally unauthenticated on the internal-only AI layer (#401); Prometheus
  reaches it through the backend/observability network path added with #409.
