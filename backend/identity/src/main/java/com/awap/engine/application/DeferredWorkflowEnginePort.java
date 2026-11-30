package com.awap.engine.application;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.workflow.domain.NodeDefinition;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Lazy delegate that breaks the callbacks <-> executor wiring cycle.
 *
 * <p>{@link WorkflowEngineCallbacks} resolves the executor through setter injection, so the runtime
 * and timeout guard must not request the callbacks bean while it is still being populated. They
 * receive this delegate instead and only resolve the real port on the first actual node execution.
 */
final class DeferredWorkflowEnginePort implements WorkflowEnginePort {

  private final ObjectProvider<WorkflowEnginePort> provider;

  DeferredWorkflowEnginePort(ObjectProvider<WorkflowEnginePort> provider) {
    this.provider = provider;
  }

  private WorkflowEnginePort target() {
    return provider.getObject();
  }

  @Override
  public void transition(WorkflowInstance instance, WorkflowState target, String action) {
    target().transition(instance, target, action);
  }

  @Override
  public void log(
      WorkflowInstance instance, String nodeId, String nodeType, String action, String payload) {
    target().log(instance, nodeId, nodeType, action, payload);
  }

  @Override
  public void executeNode(WorkflowInstance instance, NodeDefinition node) {
    target().executeNode(instance, node);
  }

  @Override
  public void advanceFrom(WorkflowInstance instance, String fromNodeId) {
    target().advanceFrom(instance, fromNodeId);
  }

  @Override
  public void startSubProcess(
      WorkflowInstance parent, NodeDefinition node, NodeExecution execution) {
    target().startSubProcess(parent, node, execution);
  }

  @Override
  public void recordSagaStep(
      WorkflowInstance instance, NodeDefinition node, NodeExecution execution) {
    target().recordSagaStep(instance, node, execution);
  }

  @Override
  public void recordSubProcessSagaStep(
      WorkflowInstance parent, String nodeId, NodeExecution execution, UUID childInstanceId) {
    target().recordSubProcessSagaStep(parent, nodeId, execution, childInstanceId);
  }

  @Override
  public void resumeCompletedNodes(WorkflowInstance instance) {
    target().resumeCompletedNodes(instance);
  }

  @Override
  public void publishLifecycle(WorkflowInstance instance, String eventType) {
    target().publishLifecycle(instance, eventType);
  }

  @Override
  public void publishAnalytics(
      WorkflowInstance instance, String eventType, UUID taskId, long durationMs) {
    target().publishAnalytics(instance, eventType, taskId, durationMs);
  }
}
