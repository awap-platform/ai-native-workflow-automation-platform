package com.awap.task.application;

import java.time.Instant;
import java.util.UUID;

/**
 * A task lifecycle fact (issue #203). Written to the transactional outbox by {@link TaskService}
 * and fanned out in-process so the notification module can turn it into a durable notification
 * request without the task module depending on notification.
 *
 * @param eventType TASK_ASSIGNED, TASK_APPROVED, TASK_REJECTED, TASK_COMPLETED, TASK_ESCALATED or
 *     TASK_REMINDER
 * @param actorId user that performed the transition, {@code null} for system/creation paths
 * @param ownerId task creator from JPA auditing, used as the recipient fallback after the assignee
 * @param slaSource APPROVAL, TASK or MANUAL when the task carries an SLA, else {@code null}
 * @param businessKeySuffix optional extra segment for the notification dedupe business key, so a
 *     reminder per offset is distinct (issue 626); {@code null} for ordinary lifecycle facts
 * @param deadlineAt task SLA deadline when the event is a reminder, so the template can render it
 */
public record TaskLifecycleEvent(
    UUID tenantId,
    UUID taskId,
    String eventType,
    String title,
    UUID assigneeId,
    UUID ownerId,
    UUID actorId,
    UUID workflowInstanceId,
    String slaSource,
    String businessKeySuffix,
    Instant deadlineAt) {

  /** Keeps the original eight-field event shape for callers without SLA metadata. */
  public TaskLifecycleEvent(
      UUID tenantId,
      UUID taskId,
      String eventType,
      String title,
      UUID assigneeId,
      UUID ownerId,
      UUID actorId,
      UUID workflowInstanceId) {
    this(
        tenantId,
        taskId,
        eventType,
        title,
        assigneeId,
        ownerId,
        actorId,
        workflowInstanceId,
        null,
        null,
        null);
  }

  /** Keeps the nine-field shape for callers without reminder metadata (issue 625). */
  public TaskLifecycleEvent(
      UUID tenantId,
      UUID taskId,
      String eventType,
      String title,
      UUID assigneeId,
      UUID ownerId,
      UUID actorId,
      UUID workflowInstanceId,
      String slaSource) {
    this(
        tenantId,
        taskId,
        eventType,
        title,
        assigneeId,
        ownerId,
        actorId,
        workflowInstanceId,
        slaSource,
        null,
        null);
  }
}
