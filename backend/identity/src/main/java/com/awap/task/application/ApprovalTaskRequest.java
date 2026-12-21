package com.awap.task.application;

import com.awap.task.domain.TaskSlaSource;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Request for a real APPROVAL task (issue #288).
 *
 * <p>{@code nodeExecutionId} is the AI node execution that triggered the HITL handover, so the
 * approval is linked back to the exact AI decision. {@code escalateAt} carries the APPROVAL SLA and
 * {@code slaTargetMinutes} its configured {@code approvalSlaMinutes} target (issue 625); an
 * approval deadline always wins over a task SLA.
 */
public record ApprovalTaskRequest(
    String title,
    String description,
    UUID workflowInstanceId,
    UUID nodeExecutionId,
    UUID assigneeId,
    List<String> approvers,
    Instant escalateAt,
    Integer slaTargetMinutes,
    List<Integer> reminderOffsetsMinutes) {

  /** Convenience constructor for callers without an explicit SLA target or reminders. */
  public ApprovalTaskRequest(
      String title,
      String description,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      UUID assigneeId,
      List<String> approvers,
      Instant escalateAt) {
    this(
        title,
        description,
        workflowInstanceId,
        nodeExecutionId,
        assigneeId,
        approvers,
        escalateAt,
        null,
        null);
  }

  /** Convenience constructor for callers without reminder offsets. */
  public ApprovalTaskRequest(
      String title,
      String description,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      UUID assigneeId,
      List<String> approvers,
      Instant escalateAt,
      Integer slaTargetMinutes) {
    this(
        title,
        description,
        workflowInstanceId,
        nodeExecutionId,
        assigneeId,
        approvers,
        escalateAt,
        slaTargetMinutes,
        null);
  }

  /** The approval SLA is always sourced as APPROVAL. */
  public TaskSlaSource source() {
    return TaskSlaSource.APPROVAL;
  }
}
