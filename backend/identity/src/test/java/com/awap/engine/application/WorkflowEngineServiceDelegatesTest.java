package com.awap.engine.application;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionLogRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapper;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The facade keeps the legacy port-style delegates and forwards them to the callbacks. */
class WorkflowEngineServiceDelegatesTest {

  private final WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
  private final ExecutionLogRepository logs = mock(ExecutionLogRepository.class);
  private final EngineMapper mapper = mock(EngineMapper.class);
  private final WorkflowStartService startService = mock(WorkflowStartService.class);
  private final WorkflowTransitionService transitionService = mock(WorkflowTransitionService.class);
  private final WorkflowRecoveryService recoveryService = mock(WorkflowRecoveryService.class);
  private final WorkflowEngineCallbacks callbacks = mock(WorkflowEngineCallbacks.class);
  private final NodeExecutor executor = mock(NodeExecutor.class);

  private WorkflowEngineService facade() {
    return new WorkflowEngineService(
        instances,
        logs,
        mapper,
        startService,
        transitionService,
        recoveryService,
        callbacks,
        executor);
  }

  @Test
  void portStyleOperationsAreForwardedToTheCallbacks() {
    WorkflowEngineService facade = facade();
    UUID tenantId = UUID.randomUUID();
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n", NodeType.TASK, "n", "{}", 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n", "TASK");

    facade.executeNode(instance, node);
    facade.advanceFrom(instance, "n");
    facade.recordSagaStep(instance, node, execution);
    facade.transition(instance, WorkflowState.FAILED, "x");
    facade.log(instance, "n", "TASK", "NODE_WAITING", "p");

    verify(callbacks).executeNode(instance, node);
    verify(callbacks).advanceFrom(instance, "n");
    verify(callbacks).recordSagaStep(instance, node, execution);
    verify(callbacks).transition(instance, WorkflowState.FAILED, "x");
    verify(callbacks).log(instance, "n", "TASK", "NODE_WAITING", "p");
  }

  @Test
  void webhookDeadLetterIsForwardedToTheTransitionService() {
    UUID tenantId = UUID.randomUUID();
    UUID instanceId = UUID.randomUUID();
    UUID executionId = UUID.randomUUID();

    facade().failNodeFromWebhookDelivery(tenantId, instanceId, executionId, "dead");

    verify(transitionService)
        .failNodeFromWebhookDelivery(callbacks, tenantId, instanceId, executionId, "dead");
  }

  @Test
  void startDelegatesToTheStartService() {
    UUID tenantId = UUID.randomUUID();
    StartWorkflowRequest request = new StartWorkflowRequest(UUID.randomUUID(), null, "{}");

    facade().start(tenantId, request);

    verify(startService).start(callbacks, executor, tenantId, request);
  }

  @Test
  void listAndGetUseTheRepositoryAndMapper() {
    UUID tenantId = UUID.randomUUID();
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    when(instances.findByTenantIdAndDeletedFalseOrderByCreatedAtDesc(tenantId))
        .thenReturn(List.of(instance));
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));

    facade().list(tenantId);
    facade().get(tenantId, instance.getId());

    verify(mapper, org.mockito.Mockito.times(2)).toResponse(instance);
  }
}
