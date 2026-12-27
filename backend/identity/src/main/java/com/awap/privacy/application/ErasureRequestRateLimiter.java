package com.awap.privacy.application;

import com.awap.common.api.ErrorCode;
import com.awap.common.api.RateLimitedException;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Per-actor budget for data subject request mutations (issue 651).
 *
 * <p>An erasure is irreversible, so the administrative endpoints that create, verify and execute a
 * request are rate limited per actor in addition to the role check. The counter is in-process (the
 * window is a defensive budget, not an availability guarantee) and expires after the window.
 */
@Component
public class ErasureRequestRateLimiter {

  private static final String KEY_PREFIX = "dsr:";

  private final boolean enabled;
  private final int limit;
  private final long windowSeconds;
  private final Cache<String, AtomicInteger> counters;

  public ErasureRequestRateLimiter(
      @Value("${awap.privacy.rate-limit.enabled:true}") boolean enabled,
      @Value("${awap.privacy.rate-limit.limit:10}") int limit,
      @Value("${awap.privacy.rate-limit.window-seconds:60}") long windowSeconds) {
    this.enabled = enabled;
    this.limit = Math.max(1, limit);
    this.windowSeconds = Math.max(1, windowSeconds);
    this.counters =
        Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(this.windowSeconds))
            .maximumSize(10_000)
            .build();
  }

  /** A limiter that allows every call, used by unit tests that are not about the budget. */
  public static ErasureRequestRateLimiter disabled() {
    return new ErasureRequestRateLimiter(false, 10, 60);
  }

  /** Counts one action for the actor and fails with 429 once the window budget is spent. */
  public void check(UUID actorId) {
    if (!enabled) {
      return;
    }
    String key = KEY_PREFIX + actorId;
    AtomicInteger counter = counters.get(key, ignored -> new AtomicInteger());
    if (counter.incrementAndGet() > limit) {
      throw new RateLimitedException(
          ErrorCode.DATA_SUBJECT_REQUEST_RATE_LIMITED,
          "Too many data subject request actions. Retry later.",
          windowSeconds);
    }
  }
}
