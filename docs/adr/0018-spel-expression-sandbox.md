# ADR-0018: SpEL expression sandbox — one validation path, bounded executor

- Status: Accepted
- Date: 2026-12-02
- Issue: #417

## Context

Workflow transition conditions are evaluated with Spring Expression Language. Validation was
asymmetric: `problems()` ran at publish time, while `evaluate()` parsed and executed any string it
received. A stored expression that bypassed validation (BPMN import, manual fix, older release)
was therefore evaluated with no denylist at all. Evaluation used an unbounded cached thread pool,
and a timed-out task kept running because SpEL does not poll the interrupt flag.

## Decision

1. **One validation path.** `evaluate()` (both overloads) calls `assertSafeAndParse()`, which runs
   the same length, denylist, nesting-depth, identifier-count and parse checks as `problems()`.
   A legacy-invalid expression is rejected with `VALIDATION_FAILED` and counted as
   `awap_expression_rejected_total{reason="legacy_invalid"}`.
2. **Bounded expression cache.** Parsed expressions are cached in Caffeine (2,048 entries, 10-minute
   TTL), so ten evaluations of the same condition parse once.
3. **Explicit function whitelist.** `SimpleEvaluationContext` uses a custom `MethodResolver` that
   only permits the documented `SpelFunctions` methods (`hasRole`, `hasAnyRole`, `matches`,
   `length`, `isEmpty`, `size`, `upper`, `lower`, `coalesce`, `abs`). Any other method call fails.
4. **Bounded executor.** `ThreadPoolExecutor(8, 8, 60s, ArrayBlockingQueue(64), AbortPolicy)`.
   Rejection returns `EXPRESSION_BUSY` with HTTP 429 semantics.
5. **Leak observability.** `awap_expression_active_threads` and
   `awap_expression_abandoned_threads` gauges, plus
   `awap_expression_rejected_total{reason=busy|legacy_invalid|timeout|non_primitive}`. A Prometheus
   alert fires when abandoned threads stay above zero for five minutes.
6. **Guards before parsing.** Maximum 2,000 characters, 40 nesting levels and 200 identifiers.
   Variable maps must contain JSON primitives only.

## Consequences

- Publish-time and run-time validation cannot diverge.
- A pathological expression can occupy at most one of eight workers and the queue is bounded, so a
  burst degrades into `EXPRESSION_BUSY` instead of JVM thread exhaustion.
- Existing stored expressions must be audited with
  [`backend/scripts/audit-spel-expressions.sql`](../../backend/scripts/audit-spel-expressions.sql)
  before a release that relies on the runtime denylist.
- The whitelist must be extended deliberately when a new context getter or function is needed;
  reflective method calls are not available.
