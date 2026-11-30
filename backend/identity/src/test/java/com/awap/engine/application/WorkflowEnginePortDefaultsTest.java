package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThatCode;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Default port capabilities are safe no-ops for collaborator-limited implementations. */
class WorkflowEnginePortDefaultsTest {

  @Test
  void optionalCapabilitiesAreNoOps() {
    WorkflowEnginePort port =
        new WorkflowEnginePort() {
          @Override
          public void transition(WorkflowInstance instance, WorkflowState target, String action) {}

          @Override
          public void log(
              WorkflowInstance instance,
              String nodeId,
              String nodeType,
              String action,
              String payload) {}

          @Override
          public void executeNode(WorkflowInstance instance, NodeDefinition node) {}

          @Override
          public void advanceFrom(WorkflowInstance instance, String fromNodeId) {}

          @Override
          public void startSubProcess(
              WorkflowInstance parent, NodeDefinition node, NodeExecution execution) {}

          @Override
          public void recordSagaStep(
              WorkflowInstance instance, NodeDefinition node, NodeExecution execution) {}
        };
    UUID tenantId = UUID.randomUUID();
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n", NodeType.TASK, "n", "{}", 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n", "TASK");

    assertThatCode(
            () -> {
              port.recordSubProcessSagaStep(instance, "n", execution, UUID.randomUUID());
              port.resumeCompletedNodes(instance);
              port.publishLifecycle(instance, "WORKFLOW_PAUSED");
              port.publishAnalytics(instance, "ANALYTICS", UUID.randomUUID(), 1L);
            })
        .doesNotThrowAnyException();
  }
}
