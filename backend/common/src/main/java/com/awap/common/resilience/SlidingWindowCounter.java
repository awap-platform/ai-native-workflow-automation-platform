package com.awap.common.resilience;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Exact sliding-window request counter (issue #421).
 *
 * <p>The AI provider limiter used this shape to guarantee that a burst of cheap prompts cannot
 * starve other tenants inside one minute even when the monthly token budget is healthy. The
 * bookkeeping now lives here instead of inside that component, so the window arithmetic exists
 * once; the fixed-window limiters share {@link SlidingWindowLimiter} and this class is the exact
 * (no bucket boundary) variant for small per-key limits.
 *
 * <p>The clock is injected so rollover is tested deterministically.
 */
public final class SlidingWindowCounter {

  private final Duration window;
  private final Clock clock;
  private final Map<String, Deque<Instant>> windows = new ConcurrentHashMap<>();

  public SlidingWindowCounter(Duration window, Clock clock) {
    if (window == null || window.isNegative() || window.isZero()) {
      throw new IllegalArgumentException("window must be strictly positive.");
    }
    this.window = window;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Records one hit when fewer than {@code limit} hits fell inside the window, otherwise refuses
   * without recording.
   */
  public boolean tryAcquire(String key, long limit) {
    Objects.requireNonNull(key, "key");
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be at least 1, but got " + limit);
    }
    Instant now = clock.instant();
    Instant cutoff = now.minus(window);
    Deque<Instant> hits = windows.computeIfAbsent(key, ignored -> new ArrayDeque<>());
    synchronized (hits) {
      // A hit that sits exactly on the cutoff stays inside the window, matching the AI limiter
      // this bookkeeping was extracted from.
      while (!hits.isEmpty() && hits.peekFirst().isBefore(cutoff)) {
        hits.removeFirst();
      }
      if (hits.size() >= limit) {
        return false;
      }
      hits.addLast(now);
      return true;
    }
  }

  /** Hits recorded for {@code key} inside the current window; for tests and metrics. */
  public int count(String key) {
    Deque<Instant> hits = windows.get(key);
    if (hits == null) {
      return 0;
    }
    Instant cutoff = clock.instant().minus(window);
    synchronized (hits) {
      // A hit that sits exactly on the cutoff stays inside the window, matching the AI limiter
      // this bookkeeping was extracted from.
      while (!hits.isEmpty() && hits.peekFirst().isBefore(cutoff)) {
        hits.removeFirst();
      }
      return hits.size();
    }
  }

  public Duration window() {
    return window;
  }
}
