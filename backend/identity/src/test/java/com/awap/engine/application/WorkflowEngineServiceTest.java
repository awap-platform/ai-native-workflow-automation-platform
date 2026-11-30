package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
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
import com.awap.engine.infrastructure.ExecutionLogRepository;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.task.application.TaskService;
import com.awap.usage.application.UsageMeteringService;
import com.awap.usage.domain.UsageMetric;
import com.awap.workflow.application.SpelExpressionService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.awap.workflow.domain.WorkflowDefinition;
import com.awap.workflow.domain.WorkflowStatus;
import com.awap.workflow.domain.WorkflowVersion;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class WorkflowEngineServiceTest {

  @Mock private WorkflowInstanceRepository instanceRepository;
  @Mock private ExecutionLogRepository executionLogRepository;
  @Mock private WorkflowDefinitionService workflowDefinitionService;
  @Mock private NodeExecutionRepository nodeExecutionRepository;
  @Mock private ExecutionContextRepository executionContextRepository;
  @Mock private TaskService taskService;
  @Mock private SpelExpressionService spelExpressionService;
  @Mock private UserRepository userRepository;
  @Mock private OutboxEventPublisher outboxEventPublisher;
  @Mock private UsageMeteringService usageMeteringService;

  private WorkflowEngineService service;
  private final UUID tenantId = UUID.randomUUID();
  private final UUID workflowDefinitionId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    service =
        EngineTestGraph.build(
                instanceRepository,
                executionLogRepository,
                workflowDefinitionService,
                nodeExecutionRepository,
                executionContextRepository,
                taskService,
                spelExpressionService,
                userRepository,
                outboxEventPublisher,
                usageMeteringService,
                null,
                new ObjectMapper())
            .facade;
  }

  private WorkflowInstance instance(WorkflowState state) {
    return new WorkflowInstance(tenantId, workflowDefinitionId, 1, state, null, "{}");
  }

  private void stubFoundInstance(WorkflowInstance instance) {
    when(instanceRepository.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.of(instance));
  }

  /**
   * Stubs the idempotent insert and the caller's re-fetch of the managed row, returning the copy
   * the start flow advances.
   */
  private WorkflowInstance stubCreatedInstance(WorkflowDefinition definition) {
    WorkflowInstance managedCopy =
        new WorkflowInstance(
            tenantId,
            definition.getId(),
            definition.getCurrentVersion(),
            WorkflowState.CREATED,
            null,
            "{}");
    when(instanceRepository.insertIfAbsent(
            any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(1);
    when(instanceRepository.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.of(managedCopy));
    return managedCopy;
  }

  @Test
  void startRejectsUnpublishedDefinition() {
    UUID definitionId = UUID.randomUUID();
    when(workflowDefinitionService.getPublished(tenantId, definitionId))
        .thenThrow(
            new AwapException(
                ErrorCode.VALIDATION_FAILED,
                HttpStatus.BAD_REQUEST,
                "Workflow definition is not published."));

    assertThatThrownBy(
            () -> service.start(tenantId, new StartWorkflowRequest(definitionId, null, "{}")))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void startCreatesInstanceAndExecutesStartNode() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    when(workflowDefinitionService.getPublished(tenantId, workflowDefinitionId))
        .thenReturn(definition);
    stubCreatedInstance(definition);
    when(executionContextRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    when(workflowDefinitionService.nodesOf(definition.getId(), 1))
        .thenReturn(
            List.of(
                new NodeDefinition(
                    tenantId, UUID.randomUUID(), "start", NodeType.START, "start", null, 0)));
    when(workflowDefinitionService.transitionsOf(definition.getId(), 1)).thenReturn(List.of());
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(any(), anyString()))
        .thenReturn(Optional.empty());
    when(nodeExecutionRepository.save(any(NodeExecution.class)))
        .thenAnswer(inv -> inv.getArgument(0));

    WorkflowInstanceResponse response =
        service
            .start(tenantId, new StartWorkflowRequest(workflowDefinitionId, null, "{}"))
            .instance();

    assertThat(response.state()).isEqualTo("RUNNING");
    verify(usageMeteringService)
        .reserve(
            eq(tenantId),
            eq(UsageMetric.WORKFLOW_EXECUTION),
            eq(1L),
            startsWith("usage:workflow-started:"));
  }

  @Test
  void startAdvancesTheManagedCopyReFetchedAfterInsert() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    when(workflowDefinitionService.getPublished(tenantId, workflowDefinitionId))
        .thenReturn(definition);
    WorkflowInstance managedCopy = stubCreatedInstance(definition);
    when(executionContextRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    when(workflowDefinitionService.nodesOf(definition.getId(), 1))
        .thenReturn(
            List.of(
                new NodeDefinition(
                    tenantId, UUID.randomUUID(), "start", NodeType.START, "start", null, 0)));
    when(workflowDefinitionService.transitionsOf(definition.getId(), 1)).thenReturn(List.of());
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(any(), anyString()))
        .thenReturn(Optional.empty());
    when(nodeExecutionRepository.save(any(NodeExecution.class)))
        .thenAnswer(inv -> inv.getArgument(0));

    WorkflowInstanceResponse response =
        service
            .start(tenantId, new StartWorkflowRequest(workflowDefinitionId, null, "{}"))
            .instance();

    assertThat(response.id()).isEqualTo(managedCopy.getId());
    assertThat(managedCopy.getState()).isEqualTo(WorkflowState.RUNNING);
    // The native insert participates in the caller's transaction and leaves the row in CREATED; the
    // idempotency helper re-fetches the managed row, which the start flow advances to RUNNING.
    verify(instanceRepository)
        .insertIfAbsent(
            any(),
            eq(tenantId),
            eq(definition.getId()),
            eq(definition.getCurrentVersion()),
            eq(WorkflowState.CREATED.name()),
            any(),
            any());
  }

  @Test
  void startRejectsWhenQuotaIsExceeded() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    when(workflowDefinitionService.getPublished(tenantId, workflowDefinitionId))
        .thenReturn(definition);
    stubCreatedInstance(definition);
    org.mockito.Mockito.doThrow(
            new AwapException(
                ErrorCode.QUOTA_EXCEEDED,
                HttpStatus.TOO_MANY_REQUESTS,
                "Daily quota of 1000 workflow_executions exceeded."))
        .when(usageMeteringService)
        .reserve(eq(tenantId), eq(UsageMetric.WORKFLOW_EXECUTION), eq(1L), anyString());

    assertThatThrownBy(
            () ->
                service.start(tenantId, new StartWorkflowRequest(workflowDefinitionId, null, "{}")))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
  }

  @Test
  void completeTransitionsToCompleted() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    stubFoundInstance(instance);

    WorkflowInstanceResponse response = service.complete(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("COMPLETED");
  }

  @Test
  void failTransitionsToFailed() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    stubFoundInstance(instance);

    WorkflowInstanceResponse response = service.fail(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("FAILED");
  }

  @Test
  void cancelTransitionsToCancelled() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    stubFoundInstance(instance);

    WorkflowInstanceResponse response = service.cancel(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("CANCELLED");
  }

  @Test
  void transitionPublishesCompletedAndFailedLifecycleEvents() {
    WorkflowInstance completed = instance(WorkflowState.RUNNING);
    service.transition(completed, WorkflowState.COMPLETED, "WORKFLOW_COMPLETED");
    ArgumentCaptor<Object> completedPayload = ArgumentCaptor.forClass(Object.class);
    verify(outboxEventPublisher)
        .publish(
            eq(tenantId),
            eq("WORKFLOW"),
            eq(completed.getId()),
            eq("WORKFLOW_COMPLETED"),
            completedPayload.capture());
    assertThat(completedPayload.getValue()).isInstanceOf(WorkflowLifecycleEvent.class);

    WorkflowInstance failed = instance(WorkflowState.RUNNING);
    service.transition(failed, WorkflowState.FAILED, "WORKFLOW_FAILED");
    ArgumentCaptor<Object> failedPayload = ArgumentCaptor.forClass(Object.class);
    verify(outboxEventPublisher)
        .publish(
            eq(tenantId),
            eq("WORKFLOW"),
            eq(failed.getId()),
            eq("WORKFLOW_FAILED"),
            failedPayload.capture());
    assertThat(((WorkflowLifecycleEvent) failedPayload.getValue()).state()).isEqualTo("FAILED");
  }

  @Test
  void retryTransitionsFailedInstanceToRunning() {
    WorkflowInstance instance = instance(WorkflowState.FAILED);
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndStatus(
            any(), eq(NodeExecutionStatus.FAILED)))
        .thenReturn(List.of());

    WorkflowInstanceResponse response = service.retry(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("RUNNING");
  }

  @Test
  void replayTransitionsFailedInstanceToRunning() {
    WorkflowInstance instance = instance(WorkflowState.FAILED);
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findByWorkflowInstanceIdOrderByCreatedAtAsc(instance.getId()))
        .thenReturn(List.of());

    WorkflowInstanceResponse response = service.replay(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("RUNNING");
  }

  @Test
  void pauseTransitionsRunningInstanceToPaused() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    stubFoundInstance(instance);

    WorkflowInstanceResponse response = service.pause(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("PAUSED");
    verify(outboxEventPublisher)
        .publish(eq(tenantId), eq("WORKFLOW"), eq(instance.getId()), eq("WORKFLOW_PAUSED"), any());
  }

  @Test
  void pauseRejectsTerminalInstance() {
    WorkflowInstance instance = instance(WorkflowState.COMPLETED);
    stubFoundInstance(instance);

    assertThatThrownBy(() -> service.pause(tenantId, instance.getId()))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void resumeTransitionsPausedInstanceToRunningAndReDrivesCompletedNodes() {
    WorkflowInstance instance = instance(WorkflowState.PAUSED);
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndStatus(
            instance.getId(), NodeExecutionStatus.COMPLETED))
        .thenReturn(List.of());

    WorkflowInstanceResponse response = service.resume(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("RUNNING");
    verify(nodeExecutionRepository)
        .findByWorkflowInstanceIdAndStatus(instance.getId(), NodeExecutionStatus.COMPLETED);
  }

  @Test
  void resumeDueNodeCompletesWaitingNode() {
    WorkflowInstance instance = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "delay", "DELAY");
    execution.waitForExternal();
    execution.scheduleResume(Instant.now().plusSeconds(10));
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(instance.getId(), "delay"))
        .thenReturn(Optional.of(execution));
    when(workflowDefinitionService.nodesOf(any(), anyInt())).thenReturn(List.of());
    when(executionContextRepository.findByWorkflowInstanceId(any())).thenReturn(Optional.empty());

    service.resumeDueNode(tenantId, instance.getId(), "delay");

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.COMPLETED);
    assertThat(execution.getResumeAt()).isNull();
  }

  @Test
  void onNodeCompletedResumesAWaitingAiNodeExactlyOnce() {
    WorkflowInstance instance = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "ai-1", "AI_TASK");
    execution.waitForExternal();
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(instance.getId(), "ai-1"))
        .thenReturn(Optional.of(execution));
    when(nodeExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
    when(workflowDefinitionService.nodesOf(any(), anyInt())).thenReturn(List.of());
    when(executionContextRepository.findByWorkflowInstanceId(any())).thenReturn(Optional.empty());
    NodeCompletedEvent event =
        new NodeCompletedEvent(tenantId, instance.getId(), execution.getId(), "{}");

    service.onNodeCompleted(event);
    service.onNodeCompleted(event);

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.COMPLETED);
    assertThat(instance.getState()).isEqualTo(WorkflowState.RUNNING);
    verify(nodeExecutionRepository, org.mockito.Mockito.times(1)).save(execution);
  }

  @Test
  void rejectNodeFailsTheAiNodeAndInstanceWithoutResuming() {
    WorkflowInstance instance = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "ai-1", "AI_TASK");
    execution.waitForExternal();
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

    service.rejectNode(
        new NodeRejectedEvent(tenantId, instance.getId(), execution.getId(), "not acceptable"));

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.FAILED);
    assertThat(instance.getState()).isEqualTo(WorkflowState.FAILED);
    verify(nodeExecutionRepository).save(execution);
  }

  @Test
  void rejectNodeIsIdempotentAfterTheTerminalState() {
    WorkflowInstance instance = instance(WorkflowState.FAILED);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "ai-1", "AI_TASK");
    execution.fail("already rejected");
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

    service.rejectNode(
        new NodeRejectedEvent(tenantId, instance.getId(), execution.getId(), "again"));

    verify(nodeExecutionRepository, never()).save(execution);
  }

  @Test
  void completeNodeCompletesRunningExecutionAndAdvances() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "form", "FORM");
    execution.start();
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(instance.getId(), "form"))
        .thenReturn(Optional.of(execution));
    when(workflowDefinitionService.nodesOf(any(), anyInt())).thenReturn(List.of());
    when(executionContextRepository.findByWorkflowInstanceId(any())).thenReturn(Optional.empty());

    WorkflowInstanceResponse response =
        service.completeNode(tenantId, instance.getId(), "form", "{}");

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.COMPLETED);
    assertThat(response.state()).isEqualTo("RUNNING");
  }

  @Test
  void recoverContinuesFailedInstanceFromRecordedState() {
    WorkflowInstance instance = instance(WorkflowState.FAILED);
    stubFoundInstance(instance);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndStatus(
            instance.getId(), NodeExecutionStatus.FAILED))
        .thenReturn(List.of());

    WorkflowInstanceResponse response = service.recover(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("RUNNING");
  }

  @Test
  void subProcessSuccessCompletesParentNodeAndAdvances() {
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
    execution.waitForExternal();
    stubFoundInstance(parent);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(parent.getId(), "sub"))
        .thenReturn(Optional.of(execution));
    when(executionContextRepository.findByWorkflowInstanceId(parent.getId()))
        .thenReturn(Optional.empty());
    when(workflowDefinitionService.nodesOf(any(), anyInt())).thenReturn(List.of());

    service.onSubProcessCompleted(
        new SubProcessCompletedEvent(tenantId, parent.getId(), "sub", UUID.randomUUID(), true));

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.COMPLETED);
    assertThat(parent.getState()).isEqualTo(WorkflowState.RUNNING);
  }

  @Test
  void subProcessFailureFailsParentInstance() {
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
    execution.waitForExternal();
    stubFoundInstance(parent);
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(parent.getId(), "sub"))
        .thenReturn(Optional.of(execution));

    service.onSubProcessCompleted(
        new SubProcessCompletedEvent(tenantId, parent.getId(), "sub", UUID.randomUUID(), false));

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.FAILED);
    assertThat(parent.getState()).isEqualTo(WorkflowState.FAILED);
  }

  @Test
  void subProcessExplicitVersionPinsChildAndRecordsParentContext() {
    UUID childDefinitionId = UUID.randomUUID();
    WorkflowVersion pinned =
        new WorkflowVersion(tenantId, childDefinitionId, 1, "{}", WorkflowStatus.PUBLISHED);
    when(workflowDefinitionService.getPublishedVersion(tenantId, childDefinitionId, 1))
        .thenReturn(pinned);
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
    execution.waitForExternal();
    NodeDefinition subNode = subProcessNode(childDefinitionId, "1");
    stubChildStart(childDefinitionId, 1);

    service.startSubProcess(parent, subNode, execution);

    ArgumentCaptor<WorkflowInstance> captor = ArgumentCaptor.forClass(WorkflowInstance.class);
    verify(instanceRepository).save(captor.capture());
    WorkflowInstance child = captor.getValue();
    assertThat(child.getWorkflowDefinitionId()).isEqualTo(childDefinitionId);
    assertThat(child.getWorkflowVersion()).isEqualTo(1);
    assertThat(child.getParentInstanceId()).isEqualTo(parent.getId());
    assertThat(child.getParentNodeId()).isEqualTo("sub");
    assertThat(parent.getContextJson()).contains("\"childDefinitionVersion\":1");
    assertThat(child.getContextJson()).isEqualTo(parent.getContextJson());
    verify(workflowDefinitionService, never()).getCurrentPublishedVersion(any(), any());
  }

  @Test
  void subProcessWithoutVersionPinsCurrentPublishedVersion() {
    UUID childDefinitionId = UUID.randomUUID();
    WorkflowVersion current =
        new WorkflowVersion(tenantId, childDefinitionId, 2, "{}", WorkflowStatus.PUBLISHED);
    when(workflowDefinitionService.getCurrentPublishedVersion(tenantId, childDefinitionId))
        .thenReturn(current);
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
    execution.waitForExternal();
    NodeDefinition subNode = subProcessNode(childDefinitionId, null);
    stubChildStart(childDefinitionId, 2);

    service.startSubProcess(parent, subNode, execution);

    ArgumentCaptor<WorkflowInstance> captor = ArgumentCaptor.forClass(WorkflowInstance.class);
    verify(instanceRepository).save(captor.capture());
    assertThat(captor.getValue().getWorkflowVersion()).isEqualTo(2);
    assertThat(parent.getContextJson()).contains("\"childDefinitionVersion\":2");
    verify(workflowDefinitionService, never()).getPublishedVersion(any(), any(), anyInt());
  }

  @Test
  void subProcessDeletedChildDefinitionFailsBeforeCreatingChild() {
    UUID childDefinitionId = UUID.randomUUID();
    when(workflowDefinitionService.getPublishedVersion(tenantId, childDefinitionId, 1))
        .thenThrow(
            new AwapException(
                ErrorCode.WORKFLOW_VERSION_NOT_FOUND,
                HttpStatus.NOT_FOUND,
                "Workflow version 1 was not found."));
    WorkflowInstance parent = instance(WorkflowState.WAITING);
    NodeExecution execution = new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
    execution.waitForExternal();
    NodeDefinition subNode = subProcessNode(childDefinitionId, "1");

    assertThatThrownBy(() -> service.startSubProcess(parent, subNode, execution))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_VERSION_NOT_FOUND);
              assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND);
            });
    verify(instanceRepository, never()).save(any(WorkflowInstance.class));
  }

  private NodeDefinition subProcessNode(UUID childDefinitionId, String version) {
    String config =
        version == null
            ? "{\"workflowDefinitionId\":\"" + childDefinitionId + "\"}"
            : "{\"workflowDefinitionId\":\""
                + childDefinitionId
                + "\",\"version\":"
                + version
                + "}";
    return new NodeDefinition(
        tenantId, UUID.randomUUID(), "sub", NodeType.SUB_PROCESS, "sub", config, 0);
  }

  private void stubChildStart(UUID childDefinitionId, int version) {
    when(instanceRepository.save(any(WorkflowInstance.class)))
        .thenAnswer(inv -> inv.getArgument(0));
    when(workflowDefinitionService.nodesOf(childDefinitionId, version))
        .thenReturn(
            List.of(
                new NodeDefinition(
                    tenantId, UUID.randomUUID(), "start", NodeType.START, "start", null, 0)));
    when(workflowDefinitionService.transitionsOf(childDefinitionId, version)).thenReturn(List.of());
    when(executionContextRepository.findByWorkflowInstanceId(any())).thenReturn(Optional.empty());
    when(executionContextRepository.save(any(ExecutionContext.class)))
        .thenAnswer(inv -> inv.getArgument(0));
    when(nodeExecutionRepository.findByWorkflowInstanceIdAndNodeId(any(), anyString()))
        .thenReturn(Optional.empty());
    when(nodeExecutionRepository.save(any(NodeExecution.class)))
        .thenAnswer(inv -> inv.getArgument(0));
  }

  @Test
  void listMapsInstances() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    when(instanceRepository.findByTenantIdAndDeletedFalseOrderByCreatedAtDesc(tenantId))
        .thenReturn(List.of(instance));

    List<WorkflowInstanceResponse> responses = service.list(tenantId);

    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).state()).isEqualTo("RUNNING");
  }

  @Test
  void getMapsInstance() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);
    stubFoundInstance(instance);

    WorkflowInstanceResponse response = service.get(tenantId, instance.getId());

    assertThat(response.state()).isEqualTo("RUNNING");
  }

  @Test
  void startUsesIdempotencyKeyWhenProvided() {
    WorkflowInstance existing = instance(WorkflowState.RUNNING);
    when(instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.of(existing));

    WorkflowInstanceResponse response =
        service
            .start(tenantId, new StartWorkflowRequest(workflowDefinitionId, "key-1", "{}"))
            .instance();

    assertThat(response.state()).isEqualTo("RUNNING");
    verify(instanceRepository).findByTenantIdAndIdempotencyKey(tenantId, "key-1");
  }

  @Test
  void startReplaysWhenTheContextsAreBothNull() {
    WorkflowInstance existing =
        new WorkflowInstance(
            tenantId, workflowDefinitionId, 1, WorkflowState.RUNNING, "key-1", null);
    when(instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.of(existing));

    WorkflowInstanceResponse response =
        service
            .start(tenantId, new StartWorkflowRequest(workflowDefinitionId, "key-1", null))
            .instance();

    assertThat(response.state()).isEqualTo("RUNNING");
  }

  @Test
  void startRejectsTheSameKeyWithADifferentWorkflow() {
    WorkflowInstance existing =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, "key-1", "{}");
    when(instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.of(existing));

    assertThatThrownBy(
            () ->
                service.start(
                    tenantId, new StartWorkflowRequest(workflowDefinitionId, "key-1", "{}")))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex -> {
              AwapException awap = (AwapException) ex;
              assertThat(awap.errorCode()).isEqualTo(ErrorCode.RESOURCE_CONFLICT);
              assertThat(awap.status()).isEqualTo(HttpStatus.CONFLICT);
            });
  }

  @Test
  void startRejectsTheSameKeyWithADifferentContext() {
    WorkflowInstance existing =
        new WorkflowInstance(
            tenantId, workflowDefinitionId, 1, WorkflowState.RUNNING, "key-1", "{\"a\":1}");
    when(instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.of(existing));

    assertThatThrownBy(
            () ->
                service.start(
                    tenantId, new StartWorkflowRequest(workflowDefinitionId, "key-1", "{\"b\":2}")))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void startReplaysTheWinnerWhenTheInsertCollides() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    UUID definitionId = definition.getId();
    when(workflowDefinitionService.getPublished(tenantId, definitionId)).thenReturn(definition);
    WorkflowInstance winner =
        new WorkflowInstance(tenantId, definitionId, 1, WorkflowState.RUNNING, "key-1", "{}");
    // The initial lookup misses; the conditional insert then reports zero rows and the re-read
    // finds the committed winner.
    when(instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.empty(), Optional.of(winner));
    when(instanceRepository.insertIfAbsent(
            any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(0);

    WorkflowInstanceResponse response =
        service.start(tenantId, new StartWorkflowRequest(definitionId, "key-1", "{}")).instance();

    assertThat(response.id()).isEqualTo(winner.getId());
    assertThat(response.state()).isEqualTo("RUNNING");
    verify(usageMeteringService, never()).reserve(any(), any(), anyLong(), anyString());
  }

  @Test
  void startFailsWhenTheInsertedInstanceCannotBeRefetched() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    when(workflowDefinitionService.getPublished(tenantId, workflowDefinitionId))
        .thenReturn(definition);
    when(instanceRepository.insertIfAbsent(
            any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(1);
    when(instanceRepository.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                service.start(tenantId, new StartWorkflowRequest(workflowDefinitionId, null, "{}")))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }
}
