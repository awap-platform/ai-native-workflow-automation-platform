package com.awap.common.resilience;

import java.time.Duration;

/**
 * Per-key request budget shared by every rate limiter in the platform (issue #421).
 *
 * <p>Before this abstraction two servlet filters duplicated the same {@code INCR + EXPIRE} Lua
 * script and a third component carried its own sliding-window bookkeeping. The decision surface is
 * a tri-state instead of a boolean on purpose: a limiter backed by an unreachable store has to tell
 * the caller whether the request was refused by the budget ({@link Decision#LIMITED}) or could not
 * be evaluated at all ({@link Decision#UNAVAILABLE}), because the two produce different HTTP status
 * codes.
 */
public interface SlidingWindowLimiter {

  /** Evaluates and, when allowed, records one request for {@code key}. */
  Decision acquire(String key);

  /** Requests allowed per window. */
  long limit();

  /** Length of the accounting window. */
  Duration window();

  /** Outcome of one {@link #acquire(String)} call. */
  enum Decision {
    /** The request is within the budget and has been recorded. */
    ALLOWED,
    /** The budget is exhausted; the caller must answer 429 (Too Many Requests). */
    LIMITED,
    /** The budget could not be evaluated; the caller answers 503 (fails closed) or allows. */
    UNAVAILABLE
  }
}
