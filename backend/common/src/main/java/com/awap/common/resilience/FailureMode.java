package com.awap.common.resilience;

/**
 * What a limiter does when the accounting store cannot be reached (issue #421).
 *
 * <p>Every caller must state this explicitly: the two former filters differed only by accident in
 * how they treated a Redis outage, and the difference was invisible in the code.
 */
public enum FailureMode {

  /** Admit the request and keep counting locally/log-only; refusing traffic is worse. */
  FAIL_OPEN(SlidingWindowLimiter.Decision.ALLOWED),

  /** Refuse the request; the caller answers 503 because it could not check the budget. */
  FAIL_CLOSED(SlidingWindowLimiter.Decision.UNAVAILABLE);

  private final SlidingWindowLimiter.Decision decision;

  FailureMode(SlidingWindowLimiter.Decision decision) {
    this.decision = decision;
  }

  /** The decision reported to the caller when the store fails. */
  public SlidingWindowLimiter.Decision onFailure() {
    return decision;
  }
}
