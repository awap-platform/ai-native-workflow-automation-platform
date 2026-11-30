package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionLogRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapper;
import com.awap.engine.interfaces.dto.ExecutionLogResponse;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;
import com.awap.workflow.domain.NodeDefinition;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workflow engine facade: keeps the public API and the transaction boundary while delegating
 * instance lifecycle to {@link WorkflowStartService}, node transitions to {@link
 * WorkflowTransitionService} and recovery to {@link WorkflowRecoveryService} (issue #410).
 *
 * <p>The port implementation moved to {@link WorkflowEngineCallbacks} so the extracted services,
 * node handlers and transition resolver never depend back on this facade.
 */
@Service
public class WorkflowEngineService {

  private final WorkflowInstanceRepository instanceRepository;
  private final ExecutionLogRepository executionLogRepository;
  private final EngineMapper engineMapper;
  private final WorkflowStartService startService;
  private final WorkflowTransitionService transitionService;
  private final WorkflowRecoveryService recoveryService;
  private final WorkflowEngineCallbacks callbacks;
  private final NodeExecutor nodeExecutor;

  @Autowired
  public WorkflowEngineService(
      WorkflowInstanceRepository instanceRepository,
      ExecutionLogRepository executionLogRepository,
      EngineMapper engineMapper,
      WorkflowStartService startService,
      WorkflowTransitionService transitionService,
      WorkflowRecoveryService recoveryService,
      WorkflowEngineCallbacks callbacks,
      NodeExecutor nodeExecutor) {
    this.instanceRepository = instanceRepository;
    this.executionLogRepository = executionLogRepository;
    this.engineMapper = engineMapper;
    this.startService = startService;
    this.transitionService = transitionService;
    this.recoveryService = recoveryService;
    this.callbacks = callbacks;
    this.nodeExecutor = nodeExecutor;
  }

  @Transactional
  public WorkflowInstanceResponse start(UUID tenantId, StartWorkflowRequest request) {
    return startService.start(callbacks, nodeExecutor, tenantId, request);
  }

  @Transactional
  public void startSubProcess(
      WorkflowInstance parent, NodeDefinition node, NodeExecution execution) {
    callbacks.startSubProcess(parent, node, execution);
  }

  /** Resumes the parent node when a sub-process instance reaches a terminal state. */
  @EventListener
  @Transactional
  public void onSubProcessCompleted(SubProcessCompletedEvent event) {
    transitionService.onSubProcessCompleted(callbacks, event);
  }

  public List<WorkflowInstanceResponse> list(UUID tenantId) {
    return instanceRepository.findByTenantIdAndDeletedFalseOrderByCreatedAtDesc(tenantId).stream()
        .map(engineMapper::toResponse)
        .toList();
  }

  public WorkflowInstanceResponse get(UUID tenantId, UUID id) {
    return engineMapper.toResponse(find(tenantId, id));
  }

  public List<ExecutionLogResponse> logs(UUID tenantId, UUID id) {
    find(tenantId, id);
    return executionLogRepository.findByWorkflowInstanceIdOrderByCreatedAtAsc(id).stream()
        .map(engineMapper::toLogResponse)
        .toList();
  }

  @Transactional
  public WorkflowInstanceResponse completeNode(
      UUID tenantId, UUID instanceId, String nodeId, String outputJson) {
    return transitionService.completeNode(callbacks, tenantId, instanceId, nodeId, outputJson);
  }

  @Transactional
  public void rejectNode(NodeRejectedEvent event) {
    transitionService.rejectNode(callbacks, event);
  }

  @EventListener
  @Transactional
  public void onNodeCompleted(NodeCompletedEvent event) {
    transitionService.onNodeCompleted(callbacks, event);
  }

  @Transactional
  public WorkflowInstanceResponse retry(UUID tenantId, UUID id) {
    return recoveryService.retry(callbacks, nodeExecutor, tenantId, id);
  }

  @Transactional
  public WorkflowInstanceResponse replay(UUID tenantId, UUID id) {
    return recoveryService.replay(callbacks, nodeExecutor, tenantId, id);
  }

  /** Crash recovery: continues RUNNING/FAILED instances from the last durable execution state. */
  @Transactional
  public WorkflowInstanceResponse recover(UUID tenantId, UUID id) {
    return recoveryService.recover(callbacks, nodeExecutor, tenantId, id);
  }

  @Transactional
  public WorkflowInstanceResponse complete(UUID tenantId, UUID id) {
    return transitionService.complete(callbacks, tenantId, id);
  }

  @Transactional
  public WorkflowInstanceResponse fail(UUID tenantId, UUID id) {
    return recoveryService.fail(callbacks, tenantId, id);
  }

  @Transactional
  public WorkflowInstanceResponse cancel(UUID tenantId, UUID id) {
    return recoveryService.cancel(callbacks, tenantId, id);
  }

  /**
   * Dead-letter path: the durable webhook queue exhausted its attempt budget. Fails the waiting
   * node and the instance so the failure is visible instead of silently vanishing.
   */
  @Transactional
  public void failNodeFromWebhookDelivery(
      UUID tenantId, UUID instanceId, UUID nodeExecutionId, String reason) {
    transitionService.failNodeFromWebhookDelivery(
        callbacks, tenantId, instanceId, nodeExecutionId, reason);
  }

  @Transactional
  public WorkflowInstanceResponse pause(UUID tenantId, UUID id) {
    return transitionService.pause(callbacks, tenantId, id);
  }

  @Transactional
  public WorkflowInstanceResponse resume(UUID tenantId, UUID id) {
    return transitionService.resume(callbacks, tenantId, id);
  }

  /**
   * Resumes a delayed node or retries a failed node whose scheduled instant has elapsed.
   * Idempotent: only executions with a pending resume instant are processed.
   */
  @Transactional
  public WorkflowInstanceResponse resumeDueNode(UUID tenantId, UUID instanceId, String nodeId) {
    return transitionService.resumeDueNode(callbacks, nodeExecutor, tenantId, instanceId, nodeId);
  }

  public void executeNode(WorkflowInstance instance, NodeDefinition node) {
    callbacks.executeNode(instance, node);
  }

  public void advanceFrom(WorkflowInstance instance, String fromNodeId) {
    callbacks.advanceFrom(instance, fromNodeId);
  }

  public void recordSagaStep(
      WorkflowInstance instance, NodeDefinition node, NodeExecution execution) {
    callbacks.recordSagaStep(instance, node, execution);
  }

  public void transition(WorkflowInstance instance, WorkflowState target, String action) {
    callbacks.transition(instance, target, action);
  }

  public void log(
      WorkflowInstance instance, String nodeId, String nodeType, String action, String payload) {
    callbacks.log(instance, nodeId, nodeType, action, payload);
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
}
