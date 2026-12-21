package com.awap.engine.application;

import java.time.Instant;
import java.util.UUID;

/**
 * Trigger event for a customer SLA notification (issue 628). The reminder detector publishes {@code
 * SLA_WARNING} at a configured warning offset and the breach detector publishes {@code SLA_BREACH}
 * once per missed deadline.
 *
 * @param deadlineId stable per-deadline identity {@code <SCOPE>:<subjectId>:<deadlineEpochMillis>}
 * @param offsetSeconds warning offset for {@code SLA_WARNING}, {@code null} otherwise
 */
public record SlaNotificationEvent(
    UUID tenantId,
    String eventType,
    String scope,
    UUID subjectId,
    UUID taskId,
    UUID workflowInstanceId,
    String source,
    String severity,
    Instant deadlineAt,
    String title,
    String deadlineId,
    Long offsetSeconds) {

  public static final String WARNING = "SLA_WARNING";
  public static final String BREACH = "SLA_BREACH";

  /** Deduplication key: one warning and one breach per deadline and event type. */
  public String dedupeKey() {
    return eventType + ":" + deadlineId;
  }
}
