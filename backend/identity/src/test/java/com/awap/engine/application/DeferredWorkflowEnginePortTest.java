package com.awap.engine.application;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/** Every deferred call must reach the real port (issue #410). */
class DeferredWorkflowEnginePortTest {

  private static ObjectProvider<WorkflowEnginePort> provider(WorkflowEnginePort port) {
    return new ObjectProvider<>() {
      @Override
      public WorkflowEnginePort getObject() {
        return port;
      }

      @Override
      public WorkflowEnginePort getObject(Object... args) {
        return port;
      }
    };
  }

  @Test
  void delegatesEveryPortOperation() {
    WorkflowEnginePort target = mock(WorkflowEnginePort.class);
    DeferredWorkflowEnginePort port = new DeferredWorkflowEnginePort(provider(target));
    UUID tenantId = UUID.randomUUID();
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.WAITING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n", NodeType.WEBHOOK, "n", "{}", 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n", "WEBHOOK");
    UUID taskId = UUID.randomUUID();
    UUID childInstanceId = UUID.randomUUID();

    port.transition(instance, WorkflowState.FAILED, "action");
    port.log(instance, "n", "WEBHOOK", "action", "payload");
    port.executeNode(instance, node);
    port.advanceFrom(instance, "n");
    port.startSubProcess(instance, node, execution);
    port.recordSagaStep(instance, node, execution);
    port.recordSubProcessSagaStep(instance, "n", execution, childInstanceId);
    port.resumeCompletedNodes(instance);
    port.publishLifecycle(instance, "WORKFLOW_PAUSED");
    port.publishAnalytics(instance, "ANALYTICS", taskId, 5L);

    verify(target).transition(instance, WorkflowState.FAILED, "action");
    verify(target).log(instance, "n", "WEBHOOK", "action", "payload");
    verify(target).executeNode(instance, node);
    verify(target).advanceFrom(instance, "n");
    verify(target).startSubProcess(instance, node, execution);
    verify(target).recordSagaStep(instance, node, execution);
    verify(target).recordSubProcessSagaStep(instance, "n", execution, childInstanceId);
    verify(target).resumeCompletedNodes(instance);
    verify(target).publishLifecycle(instance, "WORKFLOW_PAUSED");
    verify(target).publishAnalytics(instance, "ANALYTICS", taskId, 5L);
  }
}
