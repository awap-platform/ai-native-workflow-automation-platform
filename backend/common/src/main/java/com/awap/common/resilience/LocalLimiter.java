package com.awap.common.resilience;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory fixed-window limiter with the same accounting contract as the Redis-backed one (issue
 * #421).
 *
 * <p>It is the explicit local fallback for deployments without Redis and for tests: the window
 * starts at the first recorded request and expires {@code window} later, exactly like {@code INCR}
 * followed by {@code EXPIRE} on the first increment. The map is bounded so a hostile client cannot
 * grow the process heap with unique keys; expired entries are evicted when the bound is reached.
 *
 * <p>The clock is injected, so window rollover is tested without sleeping.
 */
public final class LocalLimiter implements SlidingWindowLimiter {

  /** Upper bound on tracked keys, matching the previous Caffeine fallback. */
  public static final int MAX_KEYS = 10_000;

  private final long limit;
  private final Duration window;
  private final Clock clock;
  private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

  public LocalLimiter(long limit, Duration window, Clock clock) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be at least 1, but got " + limit);
    }
    if (window == null || window.isNegative() || window.isZero()) {
      throw new IllegalArgumentException("window must be strictly positive.");
    }
    this.limit = limit;
    this.window = window;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public Decision acquire(String key) {
    Objects.requireNonNull(key, "key");
    Instant now = clock.instant();
    if (windows.size() >= MAX_KEYS) {
      evictExpired(now);
    }
    Window current =
        windows.compute(
            key,
            (ignored, existing) ->
                existing == null || !now.isBefore(existing.start.plus(window))
                    ? new Window(now, new AtomicLong())
                    : existing);
    return current.count.incrementAndGet() > limit ? Decision.LIMITED : Decision.ALLOWED;
  }

  /** Number of requests recorded for {@code key} in the current window; for tests and metrics. */
  public long count(String key) {
    Window current = windows.get(key);
    if (current == null || !clock.instant().isBefore(current.start.plus(window))) {
      return 0L;
    }
    return current.count.get();
  }

  /** Tracked key count; exposed so tests can assert the bound is enforced. */
  public int trackedKeys() {
    return windows.size();
  }

  @Override
  public long limit() {
    return limit;
  }

  @Override
  public Duration window() {
    return window;
  }

  private void evictExpired(Instant now) {
    windows.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().start.plus(window)));
  }

  private record Window(Instant start, AtomicLong count) {}
}
