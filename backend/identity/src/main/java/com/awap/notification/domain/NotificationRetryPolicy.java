package com.awap.notification.domain;

import com.awap.common.resilience.RetryPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Backoff policy for notification retries: the shipped default is one initial attempt plus three
 * retries with delays 1s, 5s and 25s ({@code maxAttempts = 3}).
 *
 * <p>The arithmetic lives in the shared {@link RetryPolicy} kernel (issue #421); this class keeps
 * the notification vocabulary and its configuration keys unchanged so the delivery pipeline,
 * dashboards and alerts are untouched. The policy is framework-free and clock-agnostic; it never
 * returns a negative delay, so a wall-clock rollback (an NTP correction or a clock that jumps
 * backwards) cannot make {@code next_attempt_at} earlier than the last attempt.
 *
 * <p>{@code maxAttempts} is the retry budget after the initial delivery. A failure after the {@code
 * maxAttempts}-th retry exhausts the policy, so the default produces the delay sequence 1s, 5s, 25s
 * and dead-letters the delivery when the fourth provider call also fails.
 */
public final class NotificationRetryPolicy {

  public static final long[] DEFAULT_DELAYS_MS = {1_000L, 5_000L, 25_000L};
  public static final int DEFAULT_MAX_ATTEMPTS = 3;

  private final RetryPolicy kernel;

  public NotificationRetryPolicy(long[] delaysMs, int maxAttempts) {
    if (delaysMs == null || delaysMs.length == 0) {
      throw new IllegalArgumentException("At least one retry delay is required.");
    }
    List<Duration> delays = new ArrayList<>(delaysMs.length);
    for (long delayMs : delaysMs) {
      delays.add(Duration.ofMillis(delayMs));
    }
    this.kernel = RetryPolicy.exact(maxAttempts, delays);
  }

  private NotificationRetryPolicy(RetryPolicy kernel) {
    this.kernel = kernel;
  }

  public static NotificationRetryPolicy defaults() {
    return new NotificationRetryPolicy(DEFAULT_DELAYS_MS, DEFAULT_MAX_ATTEMPTS);
  }

  /** Parses a comma-separated millisecond list such as {@code 1000,5000,25000}. */
  public static NotificationRetryPolicy fromCommaSeparated(String spec, int maxAttempts) {
    return new NotificationRetryPolicy(RetryPolicy.fromCommaSeparated(spec, maxAttempts));
  }

  /** The shared kernel behind this policy; exposed for characterisation tests. */
  public RetryPolicy kernel() {
    return kernel;
  }

  public int maxAttempts() {
    return kernel.maxAttempts();
  }

  public long[] delaysMs() {
    List<Duration> delays = kernel.delays();
    long[] millis = new long[delays.size()];
    for (int index = 0; index < delays.size(); index++) {
      millis[index] = delays.get(index).toMillis();
    }
    return millis;
  }

  /** Delay before the next attempt, after {@code attempt} failed attempts have been recorded. */
  public Duration delayAfter(int attempt) {
    return kernel.nextDelay(attempt);
  }

  /**
   * True when the retry budget is spent: the initial attempt plus {@code maxAttempts} retries have
   * failed, so no further attempt may be scheduled.
   */
  public boolean isExhausted(int failedAttempts) {
    return !kernel.shouldRetryAfterFailures(failedAttempts);
  }

  /**
   * Next schedule for an attempt that just failed.
   *
   * @param now the current (possibly rolled-back) clock value
   * @param lastAttemptAt when the failed attempt was recorded, may be in the future if the clock
   *     moved backwards
   * @param attempt the number of the attempt that just failed
   */
  public Instant nextAttemptAt(Instant now, Instant lastAttemptAt, int attempt) {
    return kernel.nextAttemptAt(now, lastAttemptAt, attempt);
  }
}
