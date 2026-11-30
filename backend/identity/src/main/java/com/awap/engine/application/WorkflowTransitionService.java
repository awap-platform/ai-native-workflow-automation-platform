package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.NodeExecutionStatus;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapper;
import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;
import com.awap.webhook.application.WebhookDeliveryService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Drives node completion, rejection, pause/resume and webhook callbacks (issue #410).
 *
 * <p>Every public method joins the transaction opened by the facade; node execution itself is
 * delegated to {@link NodeExecutor}.
 */
@Service
public class WorkflowTransitionService {

  private final WorkflowInstanceRepository instanceRepository;
  private final NodeExecutionRepository nodeExecutionRepository;
  private final ExecutionContextRepository executionContextRepository;
  private final WorkflowDefinitionService workflowDefinitionService;
  private final EngineMapper engineMapper;
  private final NodeConfigReader configReader;
  private final ObjectMapper objectMapper;
  private final WebhookDeliveryService webhookDeliveryService;

  @Autowired
  public WorkflowTransitionService(
      WorkflowInstanceRepository instanceRepository,
      NodeExecutionRepository nodeExecutionRepository,
      ExecutionContextRepository executionContextRepository,
      WorkflowDefinitionService workflowDefinitionService,
      EngineMapper engineMapper,
      NodeConfigReader configReader,
      ObjectMapper objectMapper,
      WebhookDeliveryService webhookDeliveryService) {
    this.instanceRepository = instanceRepository;
    this.nodeExecutionRepository = nodeExecutionRepository;
    this.executionContextRepository = executionContextRepository;
    this.workflowDefinitionService = workflowDefinitionService;
    this.engineMapper = engineMapper;
    this.configReader = configReader;
    this.objectMapper = objectMapper;
    this.webhookDeliveryService = webhookDeliveryService;
  }

  @Transactional
  public WorkflowInstanceResponse completeNode(
      WorkflowEnginePort port, UUID tenantId, UUID instanceId, String nodeId, String outputJson) {
    WorkflowInstance instance = find(tenantId, instanceId);
    NodeExecution execution = findNodeExecution(instanceId, nodeId);
    if (execution.getStatus() != NodeExecutionStatus.COMPLETED) {
      execution.complete(outputJson);
      nodeExecutionRepository.save(execution);
      recordSagaStep(port, instance, nodeId, execution);
      mergeOutputIntoContext(instance, nodeId, outputJson);
      port.log(instance, nodeId, execution.getNodeType(), "NODE_COMPLETED", outputJson);
    }
    // Completing the node that put the instance into WAITING (AI HITL) resumes the instance before
    // its outgoing transitions are evaluated (issue #304).
    if (instance.getState() == WorkflowState.WAITING) {
      instance.transitionTo(WorkflowState.RUNNING);
    }
    port.advanceFrom(instance, nodeId);
    return engineMapper.toResponse(instance);
  }

  /**
   * Rejection path for an AI HITL approval task (issue #304). A rejected node is failed and the
   * instance reaches a deterministic FAILED terminal state; it is never resumed as a completion.
   */
  @Transactional
  public void rejectNode(WorkflowEnginePort port, NodeRejectedEvent event) {
    WorkflowInstance instance = find(event.tenantId(), event.workflowInstanceId());
    NodeExecution execution =
        nodeExecutionRepository.findById(event.nodeExecutionId()).orElse(null);
    if (execution == null
        || execution.getStatus() == NodeExecutionStatus.COMPLETED
        || execution.getStatus() == NodeExecutionStatus.FAILED) {
      return;
    }
    execution.fail(event.reason());
    nodeExecutionRepository.save(execution);
    port.log(
        instance, execution.getNodeId(), execution.getNodeType(), "NODE_REJECTED", event.reason());
    if (instance.getState() != WorkflowState.FAILED) {
      port.transition(instance, WorkflowState.FAILED, "AI_HITL_REJECTED");
    }
  }

  @Transactional
  public void onNodeCompleted(WorkflowEnginePort port, NodeCompletedEvent event) {
    NodeExecution execution =
        nodeExecutionRepository
            .findById(event.nodeExecutionId())
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.RESOURCE_NOT_FOUND,
                        HttpStatus.NOT_FOUND,
                        "Node execution not found."));
    completeNode(
        port,
        event.tenantId(),
        event.workflowInstanceId(),
        execution.getNodeId(),
        event.outputJson());
  }

  /** Resumes the parent node when a sub-process instance reaches a terminal state. */
  @Transactional
  public void onSubProcessCompleted(WorkflowEnginePort port, SubProcessCompletedEvent event) {
    WorkflowInstance parent =
        instanceRepository
            .findByIdAndTenantIdAndDeletedFalse(event.parentInstanceId(), event.tenantId())
            .orElse(null);
    if (parent == null) {
      return;
    }
    NodeExecution execution =
        nodeExecutionRepository
            .findByWorkflowInstanceIdAndNodeId(parent.getId(), event.parentNodeId())
            .orElse(null);
    if (execution == null
        || execution.getStatus() == NodeExecutionStatus.COMPLETED
        || execution.getStatus().isFailed()) {
      return;
    }
    if (event.success()) {
      execution.complete(
          "{\"subProcessInstanceId\":\""
              + event.childInstanceId()
              + "\",\"status\":\"COMPLETED\"}");
      nodeExecutionRepository.save(execution);
      port.recordSubProcessSagaStep(
          parent, event.parentNodeId(), execution, event.childInstanceId());
      mergeOutputIntoContext(parent, event.parentNodeId(), execution.getOutputJson());
      port.log(
          parent, event.parentNodeId(), "SUB_PROCESS", "NODE_COMPLETED", execution.getOutputJson());
      if (parent.getState() == WorkflowState.WAITING) {
        parent.transitionTo(WorkflowState.RUNNING);
      }
      port.advanceFrom(parent, event.parentNodeId());
    } else {
      execution.fail("Sub-process " + event.childInstanceId() + " failed.");
      nodeExecutionRepository.save(execution);
      port.log(parent, event.parentNodeId(), "SUB_PROCESS", "NODE_FAILED", execution.getError());
      guarded(() -> port.transition(parent, WorkflowState.FAILED, "SUB_PROCESS_FAILED"));
    }
  }

  @Transactional
  public WorkflowInstanceResponse complete(WorkflowEnginePort port, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    port.transition(instance, WorkflowState.COMPLETED, "WORKFLOW_COMPLETED");
    return engineMapper.toResponse(instance);
  }

  /**
   * Dead-letter path: the durable webhook queue exhausted its attempt budget. Fails the waiting
   * node and the instance so the failure is visible instead of silently vanishing.
   */
  @Transactional
  public void failNodeFromWebhookDelivery(
      WorkflowEnginePort port,
      UUID tenantId,
      UUID instanceId,
      UUID nodeExecutionId,
      String reason) {
    WorkflowInstance instance = find(tenantId, instanceId);
    NodeExecution execution = nodeExecutionRepository.findById(nodeExecutionId).orElse(null);
    if (execution == null
        || execution.getStatus() == NodeExecutionStatus.COMPLETED
        || execution.getStatus() == NodeExecutionStatus.FAILED) {
      return;
    }
    execution.fail(reason);
    nodeExecutionRepository.save(execution);
    port.log(instance, execution.getNodeId(), execution.getNodeType(), "NODE_FAILED", reason);
    if (instance.getState() != WorkflowState.FAILED) {
      port.transition(instance, WorkflowState.FAILED, "WEBHOOK_DELIVERY_DEAD");
    }
  }

  @Transactional
  public WorkflowInstanceResponse pause(WorkflowEnginePort port, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    guarded(instance::pause);
    port.log(instance, null, null, "WORKFLOW_PAUSED", "Workflow instance paused.");
    port.publishLifecycle(instance, "WORKFLOW_PAUSED");
    return engineMapper.toResponse(instance);
  }

  @Transactional
  public WorkflowInstanceResponse resume(WorkflowEnginePort port, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    guarded(instance::resume);
    port.log(instance, null, null, "WORKFLOW_RESUMED", "Workflow instance resumed.");
    port.publishLifecycle(instance, "WORKFLOW_RESUMED");
    // Re-drive completed nodes whose outgoing transitions were skipped while the
    // instance was paused, so resume actually continues execution instead of
    // leaving the workflow stuck in RUNNING.
    port.resumeCompletedNodes(instance);
    return engineMapper.toResponse(instance);
  }

  /**
   * Resumes a delayed node or retries a failed node whose scheduled instant has elapsed.
   * Idempotent: only executions with a pending resume instant are processed.
   */
  @Transactional
  public WorkflowInstanceResponse resumeDueNode(
      WorkflowEnginePort port,
      NodeExecutor nodeExecutor,
      UUID tenantId,
      UUID instanceId,
      String nodeId) {
    WorkflowInstance instance = find(tenantId, instanceId);
    NodeExecution execution = findNodeExecution(instanceId, nodeId);
    if (execution.getResumeAt() == null) {
      return engineMapper.toResponse(instance);
    }
    if (execution.getStatus() == NodeExecutionStatus.WAITING) {
      execution.clearResumeAt();
      execution.complete("{}");
      nodeExecutionRepository.save(execution);
      port.log(instance, nodeId, execution.getNodeType(), "NODE_COMPLETED", null);
      port.advanceFrom(instance, nodeId);
      return engineMapper.toResponse(instance);
    }
    if (execution.getStatus().isFailed()) {
      execution.resetForRetry();
      nodeExecutionRepository.save(execution);
      if (instance.getState() == WorkflowState.FAILED) {
        port.transition(instance, WorkflowState.RUNNING, "NODE_RETRY_STARTED");
      }
      port.log(instance, nodeId, execution.getNodeType(), "NODE_RETRY_STARTED", null);
      workflowDefinitionService
          .nodesOf(instance.getWorkflowDefinitionId(), instance.getWorkflowVersion())
          .stream()
          .filter(node -> node.getNodeId().equals(nodeId))
          .findFirst()
          .ifPresent(node -> nodeExecutor.executeNode(instance, node));
    }
    return engineMapper.toResponse(instance);
  }

  private void recordSagaStep(
      WorkflowEnginePort port, WorkflowInstance instance, String nodeId, NodeExecution execution) {
    resolveNode(instance, nodeId).ifPresent(node -> port.recordSagaStep(instance, node, execution));
  }

  private Optional<NodeDefinition> resolveNode(WorkflowInstance instance, String nodeId) {
    return workflowDefinitionService
        .nodesOf(instance.getWorkflowDefinitionId(), instance.getWorkflowVersion())
        .stream()
        .filter(node -> node.getNodeId().equals(nodeId))
        .findFirst();
  }

  private void mergeOutputIntoContext(WorkflowInstance instance, String nodeId, String outputJson) {
    if (outputJson == null || outputJson.isBlank()) {
      return;
    }
    executionContextRepository
        .findByWorkflowInstanceId(instance.getId())
        .ifPresent(
            context -> {
              Map<String, Object> variables = new LinkedHashMap<>(readVariables(instance.getId()));
              try {
                JsonNode parsed = objectMapper.readTree(outputJson);
                if (parsed.isObject()) {
                  parsed
                      .fields()
                      .forEachRemaining(entry -> variables.put(entry.getKey(), entry.getValue()));
                }
                variables.put(nodeId, parsed);
                context.setVariablesJson(objectMapper.writeValueAsString(variables));
                executionContextRepository.save(context);
              } catch (JsonProcessingException ignored) {
                // non-JSON node output: leave variables untouched
              }
            });
  }

  private Map<String, Object> readVariables(UUID instanceId) {
    return executionContextRepository
        .findByWorkflowInstanceId(instanceId)
        .map(
            context -> {
              try {
                return objectMapper.readValue(
                    context.getVariablesJson(), new TypeReference<Map<String, Object>>() {});
              } catch (JsonProcessingException ex) {
                return Map.<String, Object>of();
              }
            })
        .orElse(Map.of());
  }

  private WorkflowInstance find(UUID tenantId, UUID id) {
    return instanceRepository
        .findByIdAndTenantIdAndDeletedFalse(id, tenantId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.RESOURCE_NOT_FOUND,
                    HttpStatus.NOT_FOUND,
                    "Workflow instance not found."));
  }

  private void guarded(Runnable action) {
    try {
      action.run();
    } catch (IllegalStateException ex) {
      throw new AwapException(ErrorCode.VALIDATION_FAILED, HttpStatus.CONFLICT, ex.getMessage());
    }
  }

  private NodeExecution findNodeExecution(UUID instanceId, String nodeId) {
    return nodeExecutionRepository
        .findByWorkflowInstanceIdAndNodeId(instanceId, nodeId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.RESOURCE_NOT_FOUND,
                    HttpStatus.NOT_FOUND,
                    "Node execution not found."));
  }
}
