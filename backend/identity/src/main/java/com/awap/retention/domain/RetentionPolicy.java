package com.awap.retention.domain;

import java.time.Instant;

/**
 * Effective retention policy for one data class (issue 654).
 *
 * <p>The window is bounded between one day and ten years and enforced in the database check
 * constraint as well as at the API boundary. The expiry predicate is half-open: a row exactly at
 * the cutoff stays.
 */
public record RetentionPolicy(RetentionDataClass dataClass, int retentionDays) {

  public static final int MIN_RETENTION_DAYS = 1;
  public static final int MAX_RETENTION_DAYS = 3650;

  public RetentionPolicy {
    if (dataClass == null) {
      throw new IllegalArgumentException("The retention data class is mandatory.");
    }
    if (retentionDays < MIN_RETENTION_DAYS || retentionDays > MAX_RETENTION_DAYS) {
      throw new IllegalArgumentException(
          "Retention days must be between "
              + MIN_RETENTION_DAYS
              + " and "
              + MAX_RETENTION_DAYS
              + ".");
    }
  }

  /** Cutoff below which rows may be purged; rows exactly at it stay. */
  public Instant cutoff(Instant now) {
    return now.minusSeconds(retentionDays * 86_400L);
  }

  /** Whether a row last updated at {@code timestamp} may be purged at {@code now}. */
  public boolean isExpired(Instant timestamp, Instant now) {
    return timestamp.isBefore(cutoff(now));
  }
}
