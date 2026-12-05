# ADR-0020: One retry and rate-limit kernel in `common`

- **Status:** Accepted
- **Date:** 2026-12-05
- **Issue:** #421 (audit finding C — DRY / code duplication)
- **Related:** [`docs/backend-module-boundaries.md`](../backend-module-boundaries.md),
  [`docs/node-retries.md`](../node-retries.md),
  [`docs/operations-runbook.md`](../operations-runbook.md)

## Context

Three retry policies with the same shape but different code had grown independently:

| Component | Policy class | Delays |
| --- | --- | --- |
| Notification | `NotificationRetryPolicy` | 1s, 5s, 25s |
| Webhook | `WebhookRetryPolicy` | 1s, 5s, 25s, 2m, 10m + 20% jitter |
| Saga compensation | `awap.saga.max-attempts` / `retry-backoff-ms` | constant backoff |

Two servlet filters (`AuthRateLimitFilter`, `GeneralRateLimitFilter`) duplicated the same
`INCR + EXPIRE` Lua body, and `AiRateLimiter` carried a third copy of sliding-window bookkeeping.
Each copy was individually tested, so the behaviour was correct at that moment, but a change to
backoff semantics, jitter or the failure behaviour of a limiter had to be made in three places, and
a bug in one copy diverged silently.

The audit also showed that the two filters disagreed about Redis outages without saying so: the
auth filter failed closed (503) and the general filter let the Redis exception escape as a 500.

## Decision

1. **`com.awap.common.resilience` is the single kernel.** It contains `RetryPolicy`, `RetryState`,
   `SlidingWindowLimiter` (+`Decision`), `WindowCounter`, `RedisLimiter`, `LocalLimiter`,
   `SlidingWindowCounter` and `FailureMode`.
2. **The kernel depends on the JDK only.** `ResilienceArchitectureTest` enforces this with
   ArchUnit, so no Spring, Redis or Caffeine type can leak in. Infrastructure access is expressed
   through two tiny ports: `WindowCounter` (atomic counter) and the caller-supplied
   `java.time.Clock`.
3. **The Lua body exists exactly once.** It is published as
   `RedisLimiter.INCREMENT_SCRIPT`; the Redis adapter (`RedisWindowCounter` in the identity module)
   executes it, so the two filters cannot drift apart.
4. **Transport policies stay where they are, as thin delegators.** `NotificationRetryPolicy` and
   `WebhookRetryPolicy` keep their public API, configuration keys and metric names and delegate the
   arithmetic to `RetryPolicy`. Call sites, dashboards and alerts are untouched.
5. **Failure behaviour is explicit per limiter.** `FailureMode.FAIL_CLOSED` reports
   `Decision.UNAVAILABLE` (caller answers 503) and `FAIL_OPEN` reports `ALLOWED`. Both filters use
   `FAIL_CLOSED`; the general limiter previously leaked a 500, which is now a deliberate 503 with
   `Retry-After`.
6. **Two attempt vocabularies remain, explicitly named.** Notifications count retries after the
   initial delivery (`shouldRetryAfterFailures`), webhooks and saga compensations count total
   attempts (`hasAttemptsLeft`). The kernel supports both instead of forcing one component to
   rewrite its off-by-one semantics.
7. **Jitter is signed in the kernel, positive-only at the call site.** `applyJitter(base, roll)`
   accepts a roll in `[-1, 1]`; the webhook path keeps passing `Math.random()` (0..1), which is
   exactly the behaviour it shipped with.

## Consequences

- One delay-sequence implementation, one window implementation, one failure-mode decision point.
- The characterisation tests of the three policies and the two filters are unchanged and still
  pass; the Redis key prefixes (`rl:auth:`, `rl:`) and the HTTP contract (429 + `Retry-After`,
  503 + `Retry-After`, problem+json bodies) are unchanged.
- New resilience work must add its tests to the kernel, not to a copy. A new limiter needs a
  `FailureMode` decision in its constructor — the compiler forces the author to state it.
- The kernel is not a general-purpose retry library: it deliberately has no scheduler, no metrics
  and no Spring integration. Scheduling stays with the component that owns the work item.
