package com.awap.task.interfaces.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Public representation of a task.
 *
 * <p>The lifecycle timestamps and escalation deadline are additive fields (UI/UX phase 3). They let
 * the work item inbox render an accurate SLA countdown against server time instead of guessing a
 * deadline on the client. {@code slaSource} (APPROVAL, TASK or MANUAL, null for legacy rows) and
 * {@code slaTargetMinutes} expose the SLA origin and target (issue 625).
 */
public record TaskResponse(
    UUID id,
    UUID tenantId,
    UUID workflowInstanceId,
    String title,
    String description,
    UUID assigneeId,
    String status,
    long version,
    String decisionComment,
    String taskType,
    boolean escalated,
    Instant escalateAt,
    Instant createdAt,
    Instant updatedAt,
    Instant completedAt,
    String slaSource,
    Integer slaTargetMinutes) {

  /** Keeps the pre-issue-625 shape for callers that only build lifecycle fixtures. */
  public TaskResponse(
      UUID id,
      UUID tenantId,
      UUID workflowInstanceId,
      String title,
      String description,
      UUID assigneeId,
      String status,
      long version,
      String decisionComment,
      String taskType,
      boolean escalated,
      Instant escalateAt,
      Instant createdAt,
      Instant updatedAt,
      Instant completedAt) {
    this(
        id,
        tenantId,
        workflowInstanceId,
        title,
        description,
        assigneeId,
        status,
        version,
        decisionComment,
        taskType,
        escalated,
        escalateAt,
        createdAt,
        updatedAt,
        completedAt,
        null,
        null);
  }
}
