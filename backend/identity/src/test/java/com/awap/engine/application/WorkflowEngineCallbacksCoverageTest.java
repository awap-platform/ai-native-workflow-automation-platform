package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.ExecutionLogRepository;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.workflow.application.SpelExpressionService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Callback edge paths: illegal transitions, missing collaborators and parent notifications. */
class WorkflowEngineCallbacksCoverageTest {

  private final ExecutionLogRepository logs = mock(ExecutionLogRepository.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final SagaService saga = mock(SagaService.class);
  private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
  private final NodeExecutionRepository executions = mock(NodeExecutionRepository.class);
  private final ExecutionContextRepository contexts = mock(ExecutionContextRepository.class);
  private final SpelExpressionService spel = mock(SpelExpressionService.class);

  private final UUID tenantId = UUID.randomUUID();
  private final UUID definitionId = UUID.randomUUID();

  private WorkflowEngineCallbacks callbacks() {
    return new WorkflowEngineCallbacks(
        logs, outbox, saga, definitions, executions, contexts, spel, new ObjectMapper());
  }

  private WorkflowInstance instance(WorkflowState state) {
    return new WorkflowInstance(tenantId, definitionId, 1, state, null, "{}");
  }

  @Test
  void anIllegalDomainTransitionIsReportedAsAConflict() {
    WorkflowEngineCallbacks callbacks = callbacks();

    assertThatThrownBy(
            () ->
                callbacks.transition(
                    instance(WorkflowState.CANCELLED), WorkflowState.COMPLETED, "x"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
              assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
            });
  }

  @Test
  void completingASubProcessInstanceNotifiesItsParent() {
    UUID parentId = UUID.randomUUID();
    WorkflowInstance child =
        new WorkflowInstance(
            tenantId, definitionId, 1, WorkflowState.RUNNING, null, "{}", parentId, "parent-node");

    callbacks().transition(child, WorkflowState.COMPLETED, "WORKFLOW_COMPLETED");

    verify(outbox)
        .publish(
            eq(tenantId),
            eq("WORKFLOW"),
            eq(child.getId()),
            eq("SUB_PROCESS_COMPLETED"),
            any(SubProcessCompletedEvent.class));
  }

  @Test
  void executeNodeRequiresAnExecutor() {
    WorkflowEngineCallbacks callbacks = callbacks();

    assertThatThrownBy(() -> callbacks.executeNode(instance(WorkflowState.RUNNING), node("n")))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
  }

  @Test
  void startSubProcessRequiresAStartService() {
    WorkflowEngineCallbacks callbacks = callbacks();

    assertThatThrownBy(
            () ->
                callbacks.startSubProcess(
                    instance(WorkflowState.WAITING),
                    node("sub"),
                    new NodeExecution(tenantId, UUID.randomUUID(), "sub", "SUB_PROCESS")))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
  }

  @Test
  void startSubProcessDelegatesToTheStartService() {
    WorkflowEngineCallbacks callbacks = callbacks();
    NodeExecutor executor = mock(NodeExecutor.class);
    WorkflowStartService startService = mock(WorkflowStartService.class);
    callbacks.setNodeExecutor(executor);
    callbacks.setStartService(startService);
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeDefinition node = node("sub");
    NodeExecution execution = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");

    callbacks.startSubProcess(parent, node, execution);

    verify(startService).startSubProcess(callbacks, executor, parent, node, execution);
    verify(executor, org.mockito.Mockito.never()).executeNode(any(), any());
  }

  @Test
  void executeNodeDelegatesWhenTheExecutorIsBound() {
    WorkflowEngineCallbacks callbacks = callbacks();
    NodeExecutor executor = mock(NodeExecutor.class);
    callbacks.setNodeExecutor(executor);
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    NodeDefinition node = node("n");

    callbacks.executeNode(instance, node);

    verify(executor).executeNode(instance, node);
  }

  @Test
  void recordSubProcessSagaStepResolvesTheNode() {
    WorkflowEngineCallbacks callbacks = callbacks();
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeDefinition node = node("sub");
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of(node));
    NodeExecution execution = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
    UUID childId = UUID.randomUUID();

    callbacks.recordSubProcessSagaStep(parent, "sub", execution, childId);

    verify(saga).recordSubProcessCompleted(parent, node, execution, childId);
  }

  @Test
  void advanceAndResumeCompleteNodesUseTheTransitionResolver() {
    WorkflowEngineCallbacks callbacks = callbacks();
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of());
    when(executions.findByWorkflowInstanceIdAndStatus(
            instance.getId(), com.awap.engine.domain.NodeExecutionStatus.COMPLETED))
        .thenReturn(List.of());

    callbacks.advanceFrom(instance, "n");
    callbacks.resumeCompletedNodes(instance);

    verify(executions)
        .findByWorkflowInstanceIdAndStatus(
            instance.getId(), com.awap.engine.domain.NodeExecutionStatus.COMPLETED);
  }

  @Test
  void logWritesAnAuditRow() {
    callbacks().log(instance(WorkflowState.RUNNING), "n", "TASK", "NODE_WAITING", "payload");

    verify(logs).save(any(com.awap.engine.domain.ExecutionLog.class));
  }

  @Test
  void recordSagaStepRequiresASaga() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    NodeDefinition node = node("n");
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n", "TASK");

    callbacks().recordSagaStep(instance, node, execution);

    verify(saga).recordNodeCompleted(instance, node, execution);
  }

  @Test
  void recordSubProcessSagaStepIsANoOpWithoutASaga() {
    WorkflowEngineCallbacks callbacks =
        new WorkflowEngineCallbacks(
            logs, outbox, null, definitions, executions, contexts, spel, new ObjectMapper());
    WorkflowInstance parent = instance(WorkflowState.WAITING);

    callbacks.recordSubProcessSagaStep(
        parent,
        "sub",
        new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS"),
        UUID.randomUUID());

    verify(saga, org.mockito.Mockito.never()).recordSubProcessCompleted(any(), any(), any(), any());
  }

  @Test
  void resolveNodeReturnsEmptyWhenTheDefinitionHasNoMatchingNode() {
    WorkflowEngineCallbacks callbacks = callbacks();
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of());

    callbacks.recordSubProcessSagaStep(
        parent,
        "missing",
        new NodeExecution(tenantId, parent.getId(), "missing", "SUB_PROCESS"),
        UUID.randomUUID());

    verify(saga, org.mockito.Mockito.never()).recordSubProcessCompleted(any(), any(), any(), any());
  }

  private NodeDefinition node(String nodeId) {
    return new NodeDefinition(tenantId, UUID.randomUUID(), nodeId, NodeType.TASK, nodeId, "{}", 0);
  }

  @Test
  void publishAnalyticsAndLifecycleWriteOutboxFacts() {
    WorkflowEngineCallbacks callbacks = callbacks();
    WorkflowInstance instance = instance(WorkflowState.RUNNING);

    callbacks.publishLifecycle(instance, "WORKFLOW_STARTED");
    callbacks.publishAnalytics(instance, "WORKFLOW_STARTED", UUID.randomUUID(), 3L);

    verify(outbox)
        .publish(
            eq(tenantId),
            eq("WORKFLOW"),
            eq(instance.getId()),
            eq("WORKFLOW_STARTED"),
            any(WorkflowLifecycleEvent.class));
    verify(outbox)
        .publish(eq(tenantId), eq("WORKFLOW"), eq(instance.getId()), eq("ANALYTICS_EVENT"), any());
  }

  @Test
  void recordSagaStepSkipsWhenTheSagaIsAbsent() {
    WorkflowEngineCallbacks callbacks =
        new WorkflowEngineCallbacks(
            logs, outbox, null, definitions, executions, contexts, spel, new ObjectMapper());
    WorkflowInstance instance = instance(WorkflowState.RUNNING);

    callbacks.recordSagaStep(
        instance, node("n"), new NodeExecution(tenantId, instance.getId(), "n", "TASK"));

    verify(executions, org.mockito.Mockito.never()).save(any());
  }

  @Test
  void optionalPortMethodsWithoutASagaOrParentAreSafe() {
    WorkflowEngineCallbacks callbacks =
        new WorkflowEngineCallbacks(
            logs, outbox, null, definitions, executions, contexts, spel, new ObjectMapper());
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of());

    callbacks.resumeCompletedNodes(instance);

    org.assertj.core.api.Assertions.assertThatCode(
            () -> callbacks.recordSubProcessSagaStep(instance, "n", null, UUID.randomUUID()))
        .doesNotThrowAnyException();
  }
}
