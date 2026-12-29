package com.awap.engine.domain;

import java.time.Duration;
import java.time.Instant;

/**
 * Retention window and batch bounds for execution logs (issue 653).
 *
 * <p>The window is half-open: a row created strictly before {@code now - retention} is expired, a
 * row created exactly at the cutoff stays. The default of seven days matches the outbox archive
 * window so the execution log is never dropped before the event that produced it. The upper bound
 * keeps a misconfiguration from turning retention into unbounded storage growth.
 */
public record ExecutionLogRetentionPolicy(
    Duration retention, int batchSize, boolean archiveEnabled) {

  public static final Duration MAX_RETENTION = Duration.ofDays(3650);
  public static final int MAX_BATCH_SIZE = 5000;

  public ExecutionLogRetentionPolicy {
    if (retention == null) {
      throw new IllegalArgumentException("The execution log retention window is mandatory.");
    }
    if (retention.isZero() || retention.isNegative()) {
      throw new IllegalArgumentException("The execution log retention window must be positive.");
    }
    if (retention.compareTo(MAX_RETENTION) > 0) {
      throw new IllegalArgumentException(
          "The execution log retention window must not exceed "
              + MAX_RETENTION.toDays()
              + " days.");
    }
    if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
      throw new IllegalArgumentException(
          "The execution log batch size must be between 1 and " + MAX_BATCH_SIZE + ".");
    }
  }

  /** Cutoff below which rows may be purged; rows created exactly at it stay. */
  public Instant cutoff(Instant now) {
    return now.minus(retention);
  }

  /** Whether a row created at {@code createdAt} may be purged at {@code now}. */
  public boolean isExpired(Instant createdAt, Instant now) {
    return createdAt.isBefore(cutoff(now));
  }
}
