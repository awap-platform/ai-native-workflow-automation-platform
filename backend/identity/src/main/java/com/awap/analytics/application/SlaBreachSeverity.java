package com.awap.analytics.application;

import java.time.Duration;

/** SLA breach severity derived from how late a deadline was detected (issue 627). */
public enum SlaBreachSeverity {
  LOW,
  MEDIUM,
  HIGH,
  CRITICAL;

  /** Bounded values only; anything unexpected normalizes to a single metric bucket. */
  public static final String UNKNOWN_TAG = "UNKNOWN";

  private static final long LOW_LIMIT_MS = Duration.ofMinutes(1).toMillis();
  private static final long MEDIUM_LIMIT_MS = Duration.ofMinutes(15).toMillis();
  private static final long HIGH_LIMIT_MS = Duration.ofMinutes(60).toMillis();

  /** Maps overdue milliseconds to a bounded severity bucket. */
  public static SlaBreachSeverity fromOverdueMs(long overdueMs) {
    if (overdueMs <= LOW_LIMIT_MS) {
      return LOW;
    }
    if (overdueMs <= MEDIUM_LIMIT_MS) {
      return MEDIUM;
    }
    if (overdueMs <= HIGH_LIMIT_MS) {
      return HIGH;
    }
    return CRITICAL;
  }

  /** Normalizes an arbitrary tag value to a known severity or the single UNKNOWN bucket. */
  public static String normalizeTag(String raw) {
    if (raw == null) {
      return UNKNOWN_TAG;
    }
    String upper = raw.trim().toUpperCase();
    for (SlaBreachSeverity value : values()) {
      if (value.name().equals(upper)) {
        return upper;
      }
    }
    return UNKNOWN_TAG;
  }
}
