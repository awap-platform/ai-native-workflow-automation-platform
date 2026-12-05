package com.awap.common.resilience;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Shared retry kernel for every component that retries work (issue #421).
 *
 * <p>Three independently grown retry implementations (notification, webhook, saga compensation)
 * shared the same shape but different code, so a change to backoff semantics, jitter or the lease
 * concept had to be made in three places. This class is the single implementation; the transport
 * specific policies keep their public API and configuration keys and delegate here.
 *
 * <p>The kernel is framework-free and clock-agnostic, which keeps {@code common.resilience}
 * dependent on the JDK only (enforced by {@code ResilienceArchitectureTest}). It never produces a
 * negative or zero delay, so a wall-clock rollback cannot schedule an attempt before the previous
 * one.
 *
 * <p>Two attempt vocabularies exist in the platform and both are supported without ambiguity: the
 * <em>retry budget</em> form used by notifications ({@code maxAttempts} counts retries after the
 * initial delivery, so {@code failedAttempts > maxAttempts} is exhausted) and the <em>total
 * attempt</em> form used by webhooks and saga compensations ({@code maxAttempts} counts the first
 * attempt as well, so {@code attemptsMade >= maxAttempts} is exhausted). Callers keep the form they
 * already use: {@link #isExhausted(int)} / {@link #nextAttemptAt(Instant, Instant, int)} for the
 * retry-budget form and {@link #hasAttemptsLeft(int)} / {@link #nextDelay(int)} for the total
 * attempt form.
 */
public final class RetryPolicy {

  /** No jitter: the configured delay sequence is used verbatim. */
  public static final double NO_JITTER = 0.0;

  private static final Duration MINIMUM_DELAY = Duration.ofMillis(1L);

  private final int maxAttempts;
  private final List<Duration> delays;
  private final double jitterRatio;
  private final Duration lease;

  private RetryPolicy(int maxAttempts, List<Duration> delays, double jitterRatio, Duration lease) {
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be at least 1, but got " + maxAttempts);
    }
    if (delays == null || delays.isEmpty()) {
      throw new IllegalArgumentException("At least one retry delay is required.");
    }
    List<Duration> copy = new ArrayList<>(delays.size());
    for (Duration delay : delays) {
      if (delay == null) {
        throw new IllegalArgumentException("Retry delays must not be null.");
      }
      if (delay.isNegative() || delay.isZero()) {
        throw new IllegalArgumentException(
            "Retry delays must be strictly positive, but got " + delay.toMillis() + " ms.");
      }
      copy.add(delay);
    }
    if (jitterRatio < 0 || jitterRatio > 1) {
      throw new IllegalArgumentException("jitterRatio must be within [0, 1].");
    }
    if (lease == null || lease.isNegative()) {
      throw new IllegalArgumentException("lease must not be null or negative.");
    }
    this.maxAttempts = maxAttempts;
    this.delays = List.copyOf(copy);
    this.jitterRatio = jitterRatio;
    this.lease = lease;
  }

  /** Builds a policy from explicit parts; {@code lease} may be {@link Duration#ZERO}. */
  public static RetryPolicy of(
      int maxAttempts, List<Duration> delays, double jitterRatio, Duration lease) {
    return new RetryPolicy(maxAttempts, delays, jitterRatio, lease);
  }

  /** Builds a deterministic policy (no jitter, no lease) from a delay sequence. */
  public static RetryPolicy exact(int maxAttempts, List<Duration> delays) {
    return new RetryPolicy(maxAttempts, delays, NO_JITTER, Duration.ZERO);
  }

  /** Builds a deterministic policy from a single delay, used by the saga compensation path. */
  public static RetryPolicy fixed(Duration delay, int maxAttempts) {
    return linear(delay, 1.0d, maxAttempts);
  }

  /**
   * Builds a linear backoff policy: the n-th retry waits {@code initial * factor^(n-1)}.
   *
   * <p>This is the shape the saga compensation path always had (factor {@code 1.0}, i.e. a constant
   * delay). Making it an explicit factory keeps the shape visible instead of hiding a constant
   * delay inside a list of one element.
   */
  public static RetryPolicy linear(Duration initial, double factor, int maxAttempts) {
    if (initial == null || initial.isNegative() || initial.isZero()) {
      throw new IllegalArgumentException("initial delay must be strictly positive.");
    }
    if (!(factor >= 1.0d)) {
      throw new IllegalArgumentException("factor must be at least 1.0.");
    }
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be at least 1, but got " + maxAttempts);
    }
    List<Duration> delays = new ArrayList<>(maxAttempts);
    double millis = initial.toMillis();
    for (int index = 0; index < maxAttempts; index++) {
      delays.add(Duration.ofMillis(Math.max(1L, Math.round(millis))));
      millis *= factor;
      if (millis > Long.MAX_VALUE / 2.0d) {
        millis = Long.MAX_VALUE / 2.0d;
      }
    }
    return new RetryPolicy(maxAttempts, delays, NO_JITTER, Duration.ZERO);
  }

  /**
   * Parses a comma-separated millisecond list such as {@code 1000,5000,25000}.
   *
   * <p>Blank entries are ignored so a trailing comma in a deployment property is not a crash; an
   * empty or non-numeric specification is rejected.
   */
  public static RetryPolicy fromCommaSeparated(String spec, int maxAttempts) {
    if (spec == null || spec.isBlank()) {
      throw new IllegalArgumentException("Retry delays must not be blank.");
    }
    List<Duration> parsed = new ArrayList<>();
    for (String value : spec.split(",")) {
      String trimmed = value.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      try {
        parsed.add(Duration.ofMillis(Long.parseLong(trimmed)));
      } catch (NumberFormatException ex) {
        throw new IllegalArgumentException(
            "Retry delays must be a comma-separated list of milliseconds: " + spec, ex);
      }
    }
    if (parsed.isEmpty()) {
      throw new IllegalArgumentException("Retry delays must not be blank.");
    }
    return exact(maxAttempts, parsed);
  }

  public int maxAttempts() {
    return maxAttempts;
  }

  public List<Duration> delays() {
    return delays;
  }

  public double jitterRatio() {
    return jitterRatio;
  }

  /** Lease granted to a single worker while it owns an attempt; {@link Duration#ZERO} for none. */
  public Duration lease() {
    return lease;
  }

  /**
   * Base delay after {@code attempt} attempts were recorded (1-based); attempts beyond the
   * configured list reuse the longest delay.
   */
  public Duration nextDelay(int attempt) {
    int index = Math.min(Math.max(attempt, 1), delays.size()) - 1;
    return delays.get(index);
  }

  /**
   * Base delay with jitter applied.
   *
   * <p>{@code roll} must be within {@code [-1, 1]}. A non-negative roll reproduces the
   * positive-only jitter the webhook delivery path always used (pass {@code Math.random()}); a roll
   * spanning the whole range stays within {@code +/- jitterRatio}. The result is never below one
   * millisecond.
   */
  public Duration nextDelay(int attempt, double roll) {
    return applyJitter(nextDelay(attempt), roll);
  }

  /**
   * Applies the jitter roll to an arbitrary base delay.
   *
   * <p>Extracted so a caller that already holds a base delay (the webhook path jitters the delay it
   * just selected) does not have to re-derive it from an attempt index.
   */
  public Duration applyJitter(Duration base, double roll) {
    Objects.requireNonNull(base, "base");
    if (roll < -1.0d || roll > 1.0d || Double.isNaN(roll)) {
      throw new IllegalArgumentException("roll must be within [-1, 1].");
    }
    if (jitterRatio == NO_JITTER) {
      return base;
    }
    long jittered = base.toMillis() + Math.round(base.toMillis() * jitterRatio * roll);
    return jittered < 1L ? MINIMUM_DELAY : Duration.ofMillis(jittered);
  }

  /**
   * True when the total-attempt budget still allows another attempt.
   *
   * @param attemptsMade number of attempts already performed, the initial attempt included
   */
  public boolean hasAttemptsLeft(int attemptsMade) {
    return attemptsMade < maxAttempts;
  }

  /**
   * True when the retry budget is spent in the total-attempt vocabulary: the number of attempts
   * already made reached or passed {@code maxAttempts}.
   */
  public boolean isExhausted(int attemptsMade) {
    return !hasAttemptsLeft(attemptsMade);
  }

  /**
   * True when a failed attempt should be retried in the retry-budget vocabulary used by
   * notifications: {@code failedAttempts} counts failures after the initial delivery.
   */
  public boolean shouldRetryAfterFailures(int failedAttempts) {
    return failedAttempts <= maxAttempts;
  }

  /** Convenience combination: retry only when the error is retryable and budget remains. */
  public boolean shouldRetry(int attemptsMade, boolean retryableError) {
    return retryableError && hasAttemptsLeft(attemptsMade);
  }

  /**
   * Next schedule for an attempt that just failed.
   *
   * @param now the current (possibly rolled-back) clock value
   * @param lastAttemptAt when the failed attempt was recorded, may be null or in the future if the
   *     clock moved backwards
   * @param attempt the number of the attempt that just failed
   */
  public Instant nextAttemptAt(Instant now, Instant lastAttemptAt, int attempt) {
    return nextAttemptAt(now, lastAttemptAt, attempt, 0.0d);
  }

  /** Next schedule for an attempt that just failed, with the jitter roll applied to the delay. */
  public Instant nextAttemptAt(Instant now, Instant lastAttemptAt, int attempt, double roll) {
    Objects.requireNonNull(now, "now");
    Instant base = lastAttemptAt != null && lastAttemptAt.isAfter(now) ? lastAttemptAt : now;
    return base.plus(nextDelay(attempt, roll));
  }

  /**
   * Claims due work for {@code lease}: a caller may start an attempt only when it holds a lease
   * that has not expired. Returns the deadline for the attempt started at {@code now}.
   */
  public Instant leaseDeadline(Instant now) {
    Objects.requireNonNull(now, "now");
    return now.plus(lease);
  }
}
