package com.awap.support;

import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;
import java.util.UUID;

/** Builders for workflow instance responses in tests that do not care about the process SLA. */
public final class InstanceResponses {

  private InstanceResponses() {}

  public static WorkflowInstanceResponse instance(
      UUID instanceId,
      UUID tenantId,
      UUID definitionId,
      int version,
      String state,
      String idempotencyKey) {
    return new WorkflowInstanceResponse(
        instanceId,
        tenantId,
        definitionId,
        version,
        state,
        "{}",
        idempotencyKey,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }
}
