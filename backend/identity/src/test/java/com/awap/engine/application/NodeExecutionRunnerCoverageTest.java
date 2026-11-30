package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.NodeExecutionStatus;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.task.application.TaskService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runner branches that the facade-level characterisation tests do not reach. */
class NodeExecutionRunnerCoverageTest {

  private final NodeExecutionRepository executions = mock(NodeExecutionRepository.class);
  private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
  private final WorkflowEnginePort port = mock(WorkflowEnginePort.class);
  private final UUID tenantId = UUID.randomUUID();
  private final UUID definitionId = UUID.randomUUID();
  private final NodeConfigReader reader = new NodeConfigReader(new ObjectMapper());

  private WorkflowInstance instance;
  private NodeDefinition node;

  @BeforeEach
  void setUp() {
    instance = new WorkflowInstance(tenantId, definitionId, 1, WorkflowState.RUNNING, null, "{}");
    node = new NodeDefinition(tenantId, UUID.randomUUID(), "n1", NodeType.START, "n1", "{}", 0);
    when(executions.save(any(NodeExecution.class))).thenAnswer(inv -> inv.getArgument(0));
  }

  private NodeExecutionRunner runner(NodeHandlerRegistry registry) {
    NodeRuntime runtime =
        new NodeRuntime(
            definitions,
            mock(TaskService.class),
            mock(UserRepository.class),
            null,
            null,
            null,
            null,
            null,
            null,
            port);
    return new NodeExecutionRunner(executions, reader, runtime, registry);
  }

  private NodeHandlerRegistry registryThrowing(RuntimeException failure) {
    NodeHandler handler =
        new NodeHandler() {
          @Override
          public NodeType type() {
            return NodeType.FORM;
          }

          @Override
          public NodeExecutionResult execute(NodeExecutionContext context) {
            throw failure;
          }
        };
    return new NodeHandlerRegistry(List.of(handler));
  }

  @Test
  void executeStartNodeFailsClosedWhenNoStartNodeExists() {
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of());

    assertThatThrownBy(() -> runner(NodeHandlerRegistry.standard()).executeStartNode(instance))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_INVALID_DEFINITION));
  }

  @Test
  void terminalInstancesAreSkipped() {
    instance = new WorkflowInstance(tenantId, definitionId, 1, WorkflowState.COMPLETED, null, "{}");

    runner(NodeHandlerRegistry.standard()).executeNode(instance, node);

    verify(executions, never()).findByWorkflowInstanceIdAndNodeId(any(), anyString());
  }

  @Test
  void replaySuppressesAnExternalCallWithoutRecordedOutput() {
    NodeDefinition webhook =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n1", NodeType.WEBHOOK, "hook", "{}", 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n1", "WEBHOOK");
    execution.start();
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.of(execution));

    runner(NodeHandlerRegistry.standard()).executeNode(instance, webhook, true);

    assertThat(execution.getStatus()).isEqualTo(NodeExecutionStatus.FAILED);
    assertThat(execution.getError()).contains("not repeated during replay");
    verify(port).transition(instance, WorkflowState.FAILED, "REPLAY_EXTERNAL_CALL_SUPPRESSED");
    verify(port)
        .log(
            instance,
            "n1",
            "WEBHOOK",
            "NODE_REPLAY_SKIPPED",
            "external call was not repeated during replay");
  }

  @Test
  void aHandlerTimeoutWithoutAGuardIsPersistedAsAFailure() {
    NodeDefinition form =
        new NodeDefinition(
            tenantId,
            UUID.randomUUID(),
            "n1",
            NodeType.FORM,
            "form",
            "{\"retryPolicy\":{\"maxAttempts\":1,\"delaysMs\":[1000]}}",
            0);
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.empty());
    NodeTimeoutException timeout =
        new NodeTimeoutException("FORM", "n1", Duration.ZERO, Duration.ofMillis(5));

    runner(registryThrowing(timeout)).executeNode(instance, form);

    verify(port).transition(instance, WorkflowState.FAILED, "NODE_FAILED");
  }

  @Test
  void aRejectedTimeoutIsPersistedAsAFailure() {
    NodeDefinition form =
        new NodeDefinition(
            tenantId,
            UUID.randomUUID(),
            "n1",
            NodeType.FORM,
            "form",
            "{\"retryPolicy\":{\"maxAttempts\":1,\"delaysMs\":[1000]}}",
            0);
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.empty());

    runner(
            registryThrowing(
                new NodeTimeoutRejectedException("FORM", "n1", new IllegalStateException("full"))))
        .executeNode(instance, form);

    verify(port).transition(instance, WorkflowState.FAILED, "NODE_FAILED");
  }

  @Test
  void anInterruptedExecutionIsRecordedAndRethrown() {
    NodeDefinition form =
        new NodeDefinition(
            tenantId,
            UUID.randomUUID(),
            "n1",
            NodeType.FORM,
            "form",
            "{\"retryPolicy\":{\"maxAttempts\":1,\"delaysMs\":[1000]}}",
            0);
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.empty());

    NodeInterruptedExecutionException interrupted =
        new NodeInterruptedExecutionException("FORM", "n1", new InterruptedException());
    assertThatThrownBy(() -> runner(registryThrowing(interrupted)).executeNode(instance, form))
        .isSameAs(interrupted);
    verify(port).transition(instance, WorkflowState.FAILED, "NODE_FAILED");
  }

  @Test
  void resumeFailedNodesReDrivesTheMatchingNode() {
    NodeExecution failed = new NodeExecution(tenantId, instance.getId(), "n1", "START");
    failed.start();
    failed.fail("boom");
    when(executions.findByWorkflowInstanceIdAndStatus(instance.getId(), NodeExecutionStatus.FAILED))
        .thenReturn(List.of(failed));
    when(executions.findByWorkflowInstanceIdAndStatus(
            instance.getId(), NodeExecutionStatus.TIMED_OUT))
        .thenReturn(List.of());
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.of(failed));
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of(node));
    when(definitions.transitionsOf(definitionId, 1)).thenReturn(List.of());

    runner(NodeHandlerRegistry.standard()).resumeFailedNodes(instance);

    assertThat(failed.getStatus()).isEqualTo(NodeExecutionStatus.COMPLETED);
    verify(port).advanceFrom(instance, "n1");
  }

  @Test
  void replayResetsRunningExecutionsAndReplaysThem() {
    NodeExecution running = new NodeExecution(tenantId, instance.getId(), "n1", "START");
    running.start();
    when(executions.findByWorkflowInstanceIdOrderByCreatedAtAsc(instance.getId()))
        .thenReturn(List.of(running));
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.of(running));
    when(definitions.nodesOf(definitionId, 1)).thenReturn(List.of(node));
    when(definitions.transitionsOf(definitionId, 1)).thenReturn(List.of());

    runner(NodeHandlerRegistry.standard()).replayFromRecordedState(instance);

    assertThat(running.getStatus()).isEqualTo(NodeExecutionStatus.COMPLETED);
    verify(executions, org.mockito.Mockito.atLeastOnce()).save(running);
    verify(port).advanceFrom(instance, "n1");
  }

  @Test
  void replayWithNoUnfinishedNodesIsANoOp() {
    when(executions.findByWorkflowInstanceIdOrderByCreatedAtAsc(instance.getId()))
        .thenReturn(List.of());

    runner(NodeHandlerRegistry.standard()).replayFromRecordedState(instance);

    verify(executions, never()).save(any(NodeExecution.class));
  }

  @Test
  void replayReusesAnExternalOutputWithoutCallingTheProviderAgain() {
    NodeDefinition webhook =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n1", NodeType.WEBHOOK, "hook", "{}", 0);
    NodeExecution recorded = new NodeExecution(tenantId, instance.getId(), "n1", "WEBHOOK");
    recorded.complete("{\"ok\":true}");
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.of(recorded));

    runner(NodeHandlerRegistry.standard()).executeNode(instance, webhook, true);

    verify(port).log(instance, "n1", "WEBHOOK", "NODE_REPLAYED", "output replayed");
    verify(port).advanceFrom(instance, "n1");
  }

  @Test
  void executorExposesTheReplayModeResumeVariant() {
    when(executions.findByWorkflowInstanceIdAndStatus(instance.getId(), NodeExecutionStatus.FAILED))
        .thenReturn(List.of());
    when(executions.findByWorkflowInstanceIdAndStatus(
            instance.getId(), NodeExecutionStatus.TIMED_OUT))
        .thenReturn(List.of());
    NodeRuntime runtime =
        new NodeRuntime(
            definitions,
            mock(TaskService.class),
            mock(UserRepository.class),
            null,
            null,
            null,
            null,
            null,
            null,
            port);
    NodeExecutor executor =
        new NodeExecutor(executions, reader, runtime, NodeHandlerRegistry.standard());

    executor.resumeFailedNodes(instance, true);

    verify(executions)
        .findByWorkflowInstanceIdAndStatus(instance.getId(), NodeExecutionStatus.TIMED_OUT);
  }

  @Test
  void completedOrWaitingExecutionsAreSkipped() {
    NodeExecution done = new NodeExecution(tenantId, instance.getId(), "n1", "START");
    done.start();
    done.complete("{}");
    when(executions.findByWorkflowInstanceIdAndNodeId(instance.getId(), "n1"))
        .thenReturn(Optional.of(done));

    runner(NodeHandlerRegistry.standard()).executeNode(instance, node);

    verify(executions, never()).save(eq(done));
  }
}
