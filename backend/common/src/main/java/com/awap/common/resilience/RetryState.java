package com.awap.common.resilience;

import java.time.Instant;
import java.util.Objects;

/**
 * Persistent attempt bookkeeping for a {@link RetryPolicy} (issue #421).
 *
 * <p>Callers store {@code attempt} and {@code nextAttemptAt} next to the work item (notification
 * delivery, webhook delivery, saga step); the kernel decides the next instant and the caller
 * persists the returned state. Keeping the state in a value object prevents the off-by-one
 * differences that made the three former retry implementations diverge.
 *
 * @param attempt number of attempts already recorded; {@code 0} means nothing was attempted yet
 * @param nextAttemptAt earliest instant the next attempt may run
 */
public record RetryState(int attempt, Instant nextAttemptAt) {

  public RetryState {
    if (attempt < 0) {
      throw new IllegalArgumentException("attempt must not be negative, but got " + attempt);
    }
    Objects.requireNonNull(nextAttemptAt, "nextAttemptAt");
  }

  /** State of a work item that has not been attempted yet and is due immediately. */
  public static RetryState initial(Instant now) {
    Objects.requireNonNull(now, "now");
    return new RetryState(0, now);
  }

  /**
   * State after a failed attempt, in the total-attempt vocabulary: the attempt counter is
   * incremented and the next instant comes from the policy.
   */
  public RetryState afterFailure(RetryPolicy policy, Instant now, double roll) {
    Objects.requireNonNull(policy, "policy");
    int nextAttempt = attempt + 1;
    return new RetryState(nextAttempt, policy.nextAttemptAt(now, nextAttemptAt, nextAttempt, roll));
  }

  /** Whether the work item may be attempted now. */
  public boolean isDue(Instant now) {
    Objects.requireNonNull(now, "now");
    return !nextAttemptAt.isAfter(now);
  }

  /** Whether the policy still allows another attempt in the total-attempt vocabulary. */
  public boolean hasAttemptsLeft(RetryPolicy policy) {
    return policy.hasAttemptsLeft(attempt);
  }
}
