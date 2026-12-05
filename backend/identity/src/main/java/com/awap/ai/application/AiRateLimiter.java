package com.awap.ai.application;

import com.awap.common.resilience.SlidingWindowCounter;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Per-tenant sliding-window limiter for AI provider calls. It complements the monthly token budget:
 * a burst of cheap prompts cannot starve other tenants even when the token budget is healthy.
 *
 * <p>The window arithmetic lives in the shared {@link SlidingWindowCounter} (issue #421), which was
 * extracted from this class; the public surface and the per-minute configuration key are unchanged.
 */
@Component
public class AiRateLimiter {

  private static final Duration WINDOW = Duration.ofSeconds(60L);

  private final int limitPerMinute;
  private final SlidingWindowCounter counter;

  @Autowired
  public AiRateLimiter(@Value("${awap.ai.rate-limit-per-minute:60}") int limitPerMinute) {
    this(limitPerMinute, Clock.systemUTC());
  }

  AiRateLimiter(int limitPerMinute, Clock clock) {
    this.limitPerMinute = Math.max(1, limitPerMinute);
    this.counter = new SlidingWindowCounter(WINDOW, clock);
  }

  public boolean tryAcquire(UUID tenantId) {
    return counter.tryAcquire(tenantId.toString(), limitPerMinute);
  }

  public int limitPerMinute() {
    return limitPerMinute;
  }

  /** Hits recorded for the tenant inside the current window; for metrics and tests. */
  int recordedFor(UUID tenantId) {
    return counter.count(tenantId.toString());
  }
}
