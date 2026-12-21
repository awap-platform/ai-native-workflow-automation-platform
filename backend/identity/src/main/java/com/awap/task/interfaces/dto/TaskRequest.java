package com.awap.task.interfaces.dto;

import jakarta.validation.constraints.NotBlank;
import java.util.UUID;

/**
 * Request to create a task. {@code taskSlaMinutes} is optional (issue 625): when present the
 * service derives the deadline, source and target from it; a client cannot set an instant.
 */
public record TaskRequest(
    @NotBlank(message = "title is required") String title,
    String description,
    UUID workflowInstanceId,
    UUID nodeExecutionId,
    UUID assigneeId,
    Integer taskSlaMinutes) {

  /** Keeps the original five-field shape for callers without a task SLA. */
  public TaskRequest(
      String title,
      String description,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      UUID assigneeId) {
    this(title, description, workflowInstanceId, nodeExecutionId, assigneeId, null);
  }
}
