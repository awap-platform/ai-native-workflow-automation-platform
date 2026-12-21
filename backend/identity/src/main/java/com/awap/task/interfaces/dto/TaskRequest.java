package com.awap.task.interfaces.dto;

import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.UUID;

/**
 * Request to create a task. {@code taskSlaMinutes} is optional (issue 625): when present the
 * service derives the deadline, source and target from it; a client cannot set an instant. {@code
 * reminderOffsetsMinutes} is optional (issue 626): ascending minutes before the deadline at which a
 * reminder fires; it requires a task SLA and at most five offsets.
 */
public record TaskRequest(
    @NotBlank(message = "title is required") String title,
    String description,
    UUID workflowInstanceId,
    UUID nodeExecutionId,
    UUID assigneeId,
    Integer taskSlaMinutes,
    List<Integer> reminderOffsetsMinutes) {

  /** Keeps the original five-field shape for callers without a task SLA. */
  public TaskRequest(
      String title,
      String description,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      UUID assigneeId) {
    this(title, description, workflowInstanceId, nodeExecutionId, assigneeId, null, null);
  }

  /** Keeps the six-field shape for callers without reminder offsets. */
  public TaskRequest(
      String title,
      String description,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      UUID assigneeId,
      Integer taskSlaMinutes) {
    this(title, description, workflowInstanceId, nodeExecutionId, assigneeId, taskSlaMinutes, null);
  }
}
