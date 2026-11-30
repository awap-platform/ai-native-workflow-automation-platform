package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.ExecutionLog;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.ExecutionLogRepository;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.workflow.application.SpelExpressionService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Implements {@link WorkflowEnginePort} for the extracted collaborators (issue #410).
 *
 * <p>This is the single place that mutates lifecycle state and writes audit/outbox facts. The
 * facade never implements the port itself, so {@link NodeExecutor}, the node handlers and {@link
 * TransitionResolver} can depend on it without a bean cycle.
 */
@Component
final class WorkflowEngineCallbacks implements WorkflowEnginePort {

  private final ExecutionLogRepository executionLogRepository;
  private final OutboxEventPublisher outboxEventPublisher;
  private final SagaService sagaService;
  private final WorkflowDefinitionService workflowDefinitionService;
  private final TransitionResolver transitionResolver;

  private NodeExecutor nodeExecutor;
  private WorkflowStartService startService;

  @Autowired
  WorkflowEngineCallbacks(
      ExecutionLogRepository executionLogRepository,
      OutboxEventPublisher outboxEventPublisher,
      SagaService sagaService,
      WorkflowDefinitionService workflowDefinitionService,
      NodeExecutionRepository nodeExecutionRepository,
      ExecutionContextRepository executionContextRepository,
      SpelExpressionService spelExpressionService,
      ObjectMapper objectMapper) {
    this.executionLogRepository = executionLogRepository;
    this.outboxEventPublisher = outboxEventPublisher;
    this.sagaService = sagaService;
    this.workflowDefinitionService = workflowDefinitionService;
    this.transitionResolver =
        new TransitionResolver(
            nodeExecutionRepository,
            workflowDefinitionService,
            executionContextRepository,
            spelExpressionService,
            objectMapper,
            this);
  }

  @Autowired(required = false)
  void setNodeExecutor(NodeExecutor nodeExecutor) {
    this.nodeExecutor = nodeExecutor;
  }

  @Autowired(required = false)
  void setStartService(WorkflowStartService startService) {
    this.startService = startService;
  }

  @Override
  public void transition(WorkflowInstance instance, WorkflowState target, String action) {
    try {
      instance.transitionTo(target);
    } catch (IllegalStateException ex) {
      throw new AwapException(ErrorCode.VALIDATION_FAILED, HttpStatus.CONFLICT, ex.getMessage());
    }
    log(instance, null, null, action, "State advanced to " + target);
    if (sagaService != null) {
      if (target == WorkflowState.FAILED) {
        sagaService.compensateWorkflowFailure(instance, action);
      } else if (target == WorkflowState.COMPLETED) {
        sagaService.markWorkflowCompleted(instance);
      }
    }
    if (target == WorkflowState.COMPLETED || target == WorkflowState.FAILED) {
      long durationMs =
          Math.max(0L, Duration.between(instance.getCreatedAt(), Instant.now()).toMillis());
      publishAnalytics(
          instance,
          target == WorkflowState.COMPLETED ? "WORKFLOW_COMPLETED" : "WORKFLOW_FAILED",
          null,
          durationMs);
      // Terminal state: the notification producer turns this into a durable request. It runs in
      // this transaction, so the outbox row commits with the state change.
      publishLifecycle(
          instance, target == WorkflowState.COMPLETED ? "WORKFLOW_COMPLETED" : "WORKFLOW_FAILED");
      notifyParent(instance, target == WorkflowState.COMPLETED);
    }
  }

  @Override
  public void log(
      WorkflowInstance instance, String nodeId, String nodeType, String action, String payload) {
    executionLogRepository.save(
        new ExecutionLog(
            instance.getTenantId(), instance.getId(), nodeId, nodeType, action, payload));
  }

  @Override
  public void executeNode(WorkflowInstance instance, NodeDefinition node) {
    requireNodeExecutor().executeNode(instance, node);
  }

  @Override
  public void advanceFrom(WorkflowInstance instance, String fromNodeId) {
    transitionResolver.advanceFrom(instance, fromNodeId);
  }

  @Override
  public void startSubProcess(
      WorkflowInstance parent, NodeDefinition node, NodeExecution execution) {
    if (startService == null) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.SERVICE_UNAVAILABLE,
          "Workflow start service is not available.");
    }
    startService.startSubProcess(this, requireNodeExecutor(), parent, node, execution);
  }

  @Override
  public void recordSagaStep(
      WorkflowInstance instance, NodeDefinition node, NodeExecution execution) {
    if (sagaService != null) {
      sagaService.recordNodeCompleted(instance, node, execution);
    }
  }

  @Override
  public void recordSubProcessSagaStep(
      WorkflowInstance parent, String nodeId, NodeExecution execution, UUID childInstanceId) {
    if (sagaService == null) {
      return;
    }
    resolveNode(parent, nodeId)
        .ifPresent(
            node ->
                sagaService.recordSubProcessCompleted(parent, node, execution, childInstanceId));
  }

  @Override
  public void resumeCompletedNodes(WorkflowInstance instance) {
    transitionResolver.resumeCompletedNodes(instance);
  }

  @Override
  public void publishLifecycle(WorkflowInstance instance, String eventType) {
    outboxEventPublisher.publish(
        instance.getTenantId(),
        "WORKFLOW",
        instance.getId(),
        eventType,
        new WorkflowLifecycleEvent(
            instance.getTenantId(),
            instance.getId(),
            instance.getWorkflowDefinitionId(),
            eventType,
            instance.getState().name()));
  }

  @Override
  public void publishAnalytics(
      WorkflowInstance instance, String eventType, UUID taskId, long durationMs) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tenantId", instance.getTenantId().toString());
    payload.put("eventType", eventType);
    payload.put("workflowInstanceId", instance.getId().toString());
    payload.put("taskId", taskId == null ? null : taskId.toString());
    payload.put("durationMs", durationMs);
    payload.put("timestamp", Instant.now().toEpochMilli());
    outboxEventPublisher.publish(
        instance.getTenantId(), "WORKFLOW", instance.getId(), "ANALYTICS_EVENT", payload);
  }

  private void notifyParent(WorkflowInstance instance, boolean success) {
    if (instance.getParentInstanceId() == null || instance.getParentNodeId() == null) {
      return;
    }
    outboxEventPublisher.publish(
        instance.getTenantId(),
        "WORKFLOW",
        instance.getId(),
        "SUB_PROCESS_COMPLETED",
        new SubProcessCompletedEvent(
            instance.getTenantId(),
            instance.getParentInstanceId(),
            instance.getParentNodeId(),
            instance.getId(),
            success));
  }

  private Optional<NodeDefinition> resolveNode(WorkflowInstance instance, String nodeId) {
    return workflowDefinitionService
        .nodesOf(instance.getWorkflowDefinitionId(), instance.getWorkflowVersion())
        .stream()
        .filter(node -> node.getNodeId().equals(nodeId))
        .findFirst();
  }

  private NodeExecutor requireNodeExecutor() {
    if (nodeExecutor == null) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.SERVICE_UNAVAILABLE,
          "Workflow node executor is not available.");
    }
    return nodeExecutor;
  }
}
