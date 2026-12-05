package com.awap.common.resilience;

import java.time.Duration;
import java.util.Objects;

/**
 * Limiter over a shared, atomic fixed-window counter, used by the Redis-backed filters (issue
 * #421).
 *
 * <p>The Lua body lives here, once. It is the definition of the accounting contract: increment the
 * counter and set the window expiry only when the key is created, so a burst inside one window
 * cannot extend the window (the classic sliding-expiry bug).
 *
 * <p>When the counter fails, the configured {@link FailureMode} decides the outcome: {@code
 * FAIL_CLOSED} reports {@link SlidingWindowLimiter.Decision#UNAVAILABLE} (the caller answers 503,
 * which is what auth endpoints must do so brute-force protection cannot be bypassed by taking Redis
 * down) and {@code FAIL_OPEN} reports {@code ALLOWED} (observational metering, used where refusing
 * traffic is worse than admitting it).
 */
public final class RedisLimiter implements SlidingWindowLimiter {

  /** The single canonical atomic counter script; {@code ARGV[1]} is the window in seconds. */
  public static final String INCREMENT_SCRIPT =
      "local current = redis.call('INCR', KEYS[1]) "
          + "if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end "
          + "return current";

  private final WindowCounter counter;
  private final long limit;
  private final Duration window;
  private final FailureMode failureMode;

  public RedisLimiter(WindowCounter counter, long limit, Duration window, FailureMode failureMode) {
    this.counter = Objects.requireNonNull(counter, "counter");
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be at least 1, but got " + limit);
    }
    if (window == null || window.isNegative() || window.isZero()) {
      throw new IllegalArgumentException("window must be strictly positive.");
    }
    this.limit = limit;
    this.window = window;
    this.failureMode = Objects.requireNonNull(failureMode, "failureMode");
  }

  @Override
  public Decision acquire(String key) {
    Objects.requireNonNull(key, "key");
    try {
      long current = counter.incrementAndGet(key, window);
      return current > limit ? Decision.LIMITED : Decision.ALLOWED;
    } catch (RuntimeException ex) {
      return failureMode.onFailure();
    }
  }

  @Override
  public long limit() {
    return limit;
  }

  @Override
  public Duration window() {
    return window;
  }

  public FailureMode failureMode() {
    return failureMode;
  }
}
