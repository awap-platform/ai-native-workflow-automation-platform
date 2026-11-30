package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapper;
import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;
import com.awap.webhook.application.WebhookDeliveryService;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Retry, replay, crash recovery and manual termination of workflow instances (issue #410).
 *
 * <p>All methods join the facade transaction and delegate node re-driving to {@link NodeExecutor}.
 */
@Service
public class WorkflowRecoveryService {

  private final WorkflowInstanceRepository instanceRepository;
  private final EngineMapper engineMapper;
  private final WebhookDeliveryService webhookDeliveryService;

  @Autowired
  public WorkflowRecoveryService(
      WorkflowInstanceRepository instanceRepository,
      EngineMapper engineMapper,
      WebhookDeliveryService webhookDeliveryService) {
    this.instanceRepository = instanceRepository;
    this.engineMapper = engineMapper;
    this.webhookDeliveryService = webhookDeliveryService;
  }

  @Transactional
  public WorkflowInstanceResponse retry(
      WorkflowEnginePort port, NodeExecutor nodeExecutor, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    port.transition(instance, WorkflowState.RUNNING, "WORKFLOW_RETRIED");
    nodeExecutor.resumeFailedNodes(instance);
    return engineMapper.toResponse(instance);
  }

  @Transactional
  public WorkflowInstanceResponse replay(
      WorkflowEnginePort port, NodeExecutor nodeExecutor, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    prepareForReplay(port, instance, "WORKFLOW_REPLAYED");
    nodeExecutor.replayFromRecordedState(instance);
    return engineMapper.toResponse(instance);
  }

  /** Crash recovery: continues RUNNING/FAILED instances from the last durable execution state. */
  @Transactional
  public WorkflowInstanceResponse recover(
      WorkflowEnginePort port, NodeExecutor nodeExecutor, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    prepareForReplay(port, instance, "WORKFLOW_RECOVERED");
    nodeExecutor.resumeFailedNodes(instance);
    return engineMapper.toResponse(instance);
  }

  @Transactional
  public WorkflowInstanceResponse fail(WorkflowEnginePort port, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    port.transition(instance, WorkflowState.FAILED, "WORKFLOW_FAILED");
    return engineMapper.toResponse(instance);
  }

  @Transactional
  public WorkflowInstanceResponse cancel(WorkflowEnginePort port, UUID tenantId, UUID id) {
    WorkflowInstance instance = find(tenantId, id);
    port.transition(instance, WorkflowState.CANCELLED, "WORKFLOW_CANCELLED");
    if (webhookDeliveryService != null) {
      webhookDeliveryService.cancelForInstance(tenantId, id, Instant.now());
    }
    return engineMapper.toResponse(instance);
  }

  private void prepareForReplay(WorkflowEnginePort port, WorkflowInstance instance, String action) {
    if (instance.getState() == WorkflowState.PAUSED) {
      guarded(instance::resume);
    }
    if (instance.getState() == WorkflowState.FAILED) {
      port.transition(instance, WorkflowState.RUNNING, action);
    } else if (instance.getState() == WorkflowState.WAITING) {
      instance.transitionTo(WorkflowState.RUNNING);
    }
    port.log(instance, null, null, action, "Deterministic replay from recorded execution state.");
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
}
