package com.awap.engine.application;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.workflow.domain.NodeDefinition;
import java.util.UUID;

/**
 * Callbacks the extracted engine collaborators need from the engine coordinator. {@link
 * WorkflowEngineCallbacks} implements this interface so {@link NodeExecutionRunner}, the node
 * handlers and {@link TransitionResolver} never depend back on the concrete facade, avoiding a
 * Spring bean cycle.
 */
interface WorkflowEnginePort {

  void transition(WorkflowInstance instance, WorkflowState target, String action);

  void log(
      WorkflowInstance instance, String nodeId, String nodeType, String action, String payload);

  void executeNode(WorkflowInstance instance, NodeDefinition node);

  void advanceFrom(WorkflowInstance instance, String fromNodeId);

  void startSubProcess(WorkflowInstance parent, NodeDefinition node, NodeExecution execution);

  void recordSagaStep(WorkflowInstance instance, NodeDefinition node, NodeExecution execution);

  default void recordSubProcessSagaStep(
      WorkflowInstance parent, String nodeId, NodeExecution execution, UUID childInstanceId) {
    // Optional capability: deployments without a saga service simply skip the compensation row.
  }

  default void resumeCompletedNodes(WorkflowInstance instance) {
    // Optional capability: only the real coordinator re-drives completed nodes after a pause.
  }

  default void publishLifecycle(WorkflowInstance instance, String eventType) {
    // Optional capability: the coordinator writes the notification lifecycle fact to the outbox.
  }

  default void publishAnalytics(
      WorkflowInstance instance, String eventType, UUID taskId, long durationMs) {
    // Optional capability: the coordinator writes the analytics fact to the outbox.
  }
}
