package com.awap.engine.application;

import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;

/**
 * Result of starting a workflow instance: either the freshly created instance or the replayed
 * existing instance for an idempotent double submission (issue #411).
 *
 * <p>{@code replayed} lets the HTTP layer answer {@code 200} for a correct re-submission instead of
 * a misleading {@code 201} or a {@code 5xx} for the losing side of a start race.
 */
public record WorkflowStartResult(WorkflowInstanceResponse instance, boolean replayed) {

  public static WorkflowStartResult created(WorkflowInstanceResponse instance) {
    return new WorkflowStartResult(instance, false);
  }

  public static WorkflowStartResult replayed(WorkflowInstanceResponse instance) {
    return new WorkflowStartResult(instance, true);
  }
}
