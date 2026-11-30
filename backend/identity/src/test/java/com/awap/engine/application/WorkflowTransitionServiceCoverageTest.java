package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.ExecutionContext;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.NodeExecutionStatus;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapperImpl;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Transition-service edge paths not reached by the facade characterisation tests. */
class WorkflowTransitionServiceCoverageTest {

  private final WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
  private final NodeExecutionRepository executions = mock(NodeExecutionRepository.class);
  private final ExecutionContextRepository contexts = mock(ExecutionContextRepository.class);
  private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
  private final NodeExecutor executor = mock(NodeExecutor.class);
  private final WorkflowEnginePort port = mock(WorkflowEnginePort.class);

  private final UUID tenantId = UUID.randomUUID();
  private final UUID definitionId = UUID.randomUUID();
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final NodeConfigReader reader = new NodeConfigReader(objectMapper);

  private WorkflowTransitionService service() {
    return new WorkflowTransitionService(
        instances,
        executions,
        contexts,
        definitions,
        new EngineMapperImpl(),
        reader,
        objectMapper,
        null);
  }

  private WorkflowInstance instance(WorkflowState state) {
    return new WorkflowInstance(tenantId, definitionId, 1, state, null, "{}");
  }

  @Test
  void onNodeCompletedFailsWhenTheExecutionIsUnknown() {
    when(executions.findById(any())).thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                service()
                    .onNodeCompleted(
                        port,
                        new NodeCompletedEvent(
                            tenantId, UUID.randomUUID(), UUID.randomUUID(), "{}")))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Test
  void subProcessEventForAnUnknownParentIsIgnored() {
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.empty());

    service()
        .onSubProcessCompleted(
            port,
            new SubProcessCompletedEvent(
                tenantId, UUID.randomUUID(), "sub", UUID.randomUUID(), true));

    verify(executions, never()).save(any());
  }

  @Test
  void subProcessEventForACompletedNodeIsIgnored() {
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeExecution completed = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
    completed.start();
    completed.complete("{}");
    when(instances.findByIdAndTenantIdAndDeletedFalse(parent.getId(), tenantId))
        .thenReturn(Optional.of(parent));
    when(executions.findByWorkflowInstanceIdAndNodeId(parent.getId(), "sub"))
        .thenReturn(Optional.of(completed));

    service()
        .onSubProcessCompleted(
            port,
            new SubProcessCompletedEvent(tenantId, parent.getId(), "sub", UUID.randomUUID(), true));

    verify(executions, never()).save(any());
  }

  @Test
  void webhookDeadLetterFailsTheNodeAndInstance() {
    WorkflowInstance instance = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "hook", "WEBHOOK");
    execution.waitForExternal();
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findById(execution.getId())).thenReturn(Optional.of(execution));

    service()
        .failNodeFromWebhookDelivery(port, tenantId, instance.getId(), execution.getId(), "dead");

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.FAILED);
    verify(port).transition(instance, WorkflowState.FAILED, "WEBHOOK_DELIVERY_DEAD");
  }

  @Test
  void webhookDeadLetterIsIdempotentForATerminalNode() {
    WorkflowInstance instance = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "hook", "WEBHOOK");
    execution.fail("already dead");
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findById(execution.getId())).thenReturn(Optional.of(execution));

    service()
        .failNodeFromWebhookDelivery(port, tenantId, instance.getId(), execution.getId(), "again");

    verify(executions, never()).save(any());
  }

  @Test
  void resumeDueNodeWithoutAResumeInstantIsANoOp() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n", "DELAY");
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n"))
        .thenReturn(Optional.of(execution));

    service().resumeDueNode(port, executor, tenantId, instance.getId(), "n");

    verify(executions, never()).save(any());
  }

  @Test
  void resumeDueNodeRetriesAFailedNode() {
    WorkflowInstance instance = instance(WorkflowState.FAILED);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n", "TASK");
    execution.start();
    execution.fail("boom");
    execution.scheduleResume(Instant.now());
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n", NodeType.TASK, "n", "{}", 0);
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n"))
        .thenReturn(Optional.of(execution));
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of(node));

    service().resumeDueNode(port, executor, tenantId, instance.getId(), "n");

    verify(port).transition(instance, WorkflowState.RUNNING, "NODE_RETRY_STARTED");
    verify(executor).executeNode(instance, node);
  }

  @Test
  void completeNodeWithBlankOutputSkipsTheContextMerge() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "f", "FORM");
    execution.start();
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "f"))
        .thenReturn(Optional.of(execution));

    service().completeNode(port, tenantId, instance.getId(), "f", "");

    verify(contexts, never()).save(any(ExecutionContext.class));
  }

  @Test
  void completeNodeMergesJsonAndToleratesMalformedStoredVariables() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "f", "FORM");
    execution.start();
    ExecutionContext context = new ExecutionContext(tenantId, instance.getId(), "not-json");
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "f"))
        .thenReturn(Optional.of(execution));
    when(contexts.findByWorkflowInstanceId(instance.getId())).thenReturn(Optional.of(context));
    when(contexts.save(any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));

    service().completeNode(port, tenantId, instance.getId(), "f", "{\"a\":1}");

    assertThat(context.getVariablesJson()).contains("\"a\":1").contains("\"f\"");
  }

  @Test
  void completeNodeToleratesNonJsonOutput() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "f", "FORM");
    execution.start();
    ExecutionContext context = new ExecutionContext(tenantId, instance.getId(), "{}");
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "f"))
        .thenReturn(Optional.of(execution));
    when(contexts.findByWorkflowInstanceId(instance.getId())).thenReturn(Optional.of(context));

    service().completeNode(port, tenantId, instance.getId(), "f", "not-json");

    verify(contexts, never()).save(any(ExecutionContext.class));
  }

  @Test
  void completeNodeFailsWhenTheInstanceIsUnknown() {
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> service().completeNode(port, tenantId, UUID.randomUUID(), "f", "{}"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Test
  void completeNodeFailsWhenTheExecutionIsUnknown() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "f"))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> service().completeNode(port, tenantId, instance.getId(), "f", "{}"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }
}
