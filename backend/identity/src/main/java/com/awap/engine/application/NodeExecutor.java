package com.awap.engine.application;

import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.workflow.domain.NodeDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Thin dispatcher for workflow nodes (issue #410). The execution lifecycle lives in {@link
 * NodeExecutionRunner} and every node type is handled by a {@link NodeHandler} resolved through
 * {@link NodeHandlerRegistry}.
 */
@Component
final class NodeExecutor {

  private final NodeExecutionRunner runner;

  @Autowired
  NodeExecutor(
      NodeExecutionRepository nodeExecutionRepository,
      NodeConfigReader configReader,
      NodeRuntime runtime,
      NodeHandlerRegistry handlerRegistry) {
    this.runner =
        new NodeExecutionRunner(nodeExecutionRepository, configReader, runtime, handlerRegistry);
  }

  /** Locates the START node and executes it, kicking off the workflow. */
  void executeStartNode(WorkflowInstance instance) {
    runner.executeStartNode(instance);
  }

  void executeNode(WorkflowInstance instance, NodeDefinition node) {
    runner.executeNode(instance, node);
  }

  void executeNode(WorkflowInstance instance, NodeDefinition node, boolean replayMode) {
    runner.executeNode(instance, node, replayMode);
  }

  void resumeFailedNodes(WorkflowInstance instance) {
    runner.resumeFailedNodes(instance);
  }

  void resumeFailedNodes(WorkflowInstance instance, boolean replayMode) {
    runner.resumeFailedNodes(instance, replayMode);
  }

  void replayFromRecordedState(WorkflowInstance instance) {
    runner.replayFromRecordedState(instance);
  }
}
