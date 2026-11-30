package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.ai.application.AiNodeService;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.script.application.ScriptNodeService;
import com.awap.task.application.ApprovalTaskRequest;
import com.awap.task.application.TaskService;
import com.awap.webhook.application.WebhookAttemptResult;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/** Direct handler contract coverage for the handlers not exercised through the facade. */
class NodeHandlerCoverageTest {

  private final NodeExecutionRepository executions = mock(NodeExecutionRepository.class);
  private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
  private final TaskService tasks = mock(TaskService.class);
  private final UserRepository users = mock(UserRepository.class);
  private final WorkflowEnginePort port = mock(WorkflowEnginePort.class);
  private final AiNodeService ai = mock(AiNodeService.class);
  private final ScriptNodeService scripts = mock(ScriptNodeService.class);
  private final NodeConfigReader reader = new NodeConfigReader(new ObjectMapper());

  private final UUID tenantId = UUID.randomUUID();

  private NodeRuntime runtime() {
    return new NodeRuntime(definitions, tasks, users, null, null, null, ai, scripts, null, port);
  }

  private NodeExecutionContext context(NodeType type, String config) {
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n1", type, "Node one", config, 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n1", type.name());
    return new NodeExecutionContext(instance, node, execution, null, executions, reader, runtime());
  }

  @Test
  void aliasHandlersExposeTheirCanonicalType() {
    assertThat(new DecisionNodeHandler().type()).isEqualTo(NodeType.DECISION);
    assertThat(new MergeGatewayHandler().type()).isEqualTo(NodeType.MERGE);
    assertThat(new ParallelGatewayHandler().type()).isEqualTo(NodeType.PARALLEL);
    assertThat(new AiNodeHandler().type()).isEqualTo(NodeType.AI);
    assertThat(new ScriptNodeHandler().type()).isEqualTo(NodeType.SCRIPT);
  }

  @Test
  void aiHandlerFailsClosedWithoutAService() {
    NodeRuntime withoutAi =
        new NodeRuntime(definitions, tasks, users, null, null, null, null, null, null, port);
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n1", NodeType.AI, "AI", "{}", 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n1", "AI");
    NodeExecutionContext context =
        new NodeExecutionContext(instance, node, execution, null, executions, reader, withoutAi);

    assertThatThrownBy(() -> new AiNodeHandler().execute(context))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.GENERIC_INTERNAL_ERROR);
              assertThat(ex.status()).isEqualTo(HttpStatus.NOT_IMPLEMENTED);
            });
  }

  @Test
  void aiHandlerRejectsUnsupportedActions() {
    NodeExecutionContext context = context(NodeType.AI, "{\"action\":\"NOPE\"}");

    assertThatThrownBy(() -> new AiNodeHandler().execute(context))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_INVALID_DEFINITION));
  }

  @Test
  void scriptHandlerCompletesWithTheSandboxOutput() {
    NodeExecutionContext context =
        context(NodeType.SCRIPT, "{\"script\":\"return 1\",\"context\":{\"a\":1}}");
    when(scripts.execute(
            eq(tenantId), eq(context.instance().getId()), eq("n1"), eq("return 1"), anyString()))
        .thenReturn(new ScriptNodeService.ScriptResult("out", "string"));

    NodeExecutionResult result = new ScriptNodeHandler().execute(context);

    assertThat(result.advanceTo()).contains("n1");
    assertThat(context.execution().getStatus().name()).isEqualTo("COMPLETED");
    assertThat(context.execution().getOutputJson()).isEqualTo("out");
    verify(port).log(any(), eq("n1"), eq("SCRIPT"), eq("NODE_COMPLETED"), eq("out"));
  }

  @Test
  void scriptHandlerRequiresAScript() {
    NodeExecutionContext context = context(NodeType.SCRIPT, "{}");

    assertThatThrownBy(() -> new ScriptNodeHandler().execute(context))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_INVALID_DEFINITION));
  }

  @Test
  void scriptHandlerFailsClosedWithoutAService() {
    NodeRuntime withoutScripts =
        new NodeRuntime(definitions, tasks, users, null, null, null, ai, null, null, port);
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n1", NodeType.SCRIPT, "S", "{}", 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n1", "SCRIPT");
    NodeExecutionContext context =
        new NodeExecutionContext(
            instance, node, execution, null, executions, reader, withoutScripts);

    assertThatThrownBy(() -> new ScriptNodeHandler().execute(context))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_IMPLEMENTED));
  }

  @Test
  void approvalHandlerSkipsNonRoleApprovers() {
    NodeExecutionContext context =
        context(
            NodeType.APPROVAL,
            "{\"approvers\":[\"user:one\",\"role:TENANT_ADMIN\"],\"approvalSlaMinutes\":5}");
    User admin = new User(tenantId, "a@b.c", "x", "Ada", Role.TENANT_ADMIN);
    when(users.findFirstByTenantIdAndRole(tenantId, Role.TENANT_ADMIN))
        .thenReturn(Optional.of(admin));

    new ApprovalNodeHandler().execute(context);

    ArgumentCaptor<ApprovalTaskRequest> captor = ArgumentCaptor.forClass(ApprovalTaskRequest.class);
    verify(tasks).createApprovalForNode(eq(tenantId), captor.capture());
    assertThat(captor.getValue().assigneeId()).isEqualTo(admin.getId());
    assertThat(captor.getValue().approvers()).containsExactly("user:one", "role:TENANT_ADMIN");
  }

  @Test
  void webhookTransportFailureWithoutAnErrorMessageUsesTheTransportReason() {
    WebhookInvoker invoker = mock(WebhookInvoker.class);
    when(invoker.invoke(any(), any(), any()))
        .thenReturn(new WebhookAttemptResult(0, "", Optional.empty(), Optional.empty()));
    when(invoker.targetUrl(any())).thenReturn("https://hooks.example.com");
    when(invoker.payload(any())).thenReturn("{}");
    NodeRuntime runtime =
        new NodeRuntime(definitions, tasks, users, invoker, null, null, null, null, null, port);
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(
            tenantId,
            UUID.randomUUID(),
            "n1",
            NodeType.WEBHOOK,
            "Hook",
            "{\"url\":\"https://hooks.example.com\",\"maxAttempts\":1}",
            0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n1", "WEBHOOK");
    NodeExecutionContext context =
        new NodeExecutionContext(instance, node, execution, null, executions, reader, runtime);

    new WebhookNodeHandler().execute(context);

    assertThat(context.execution().getError()).isEqualTo("Webhook transport failure.");
    verify(port).transition(instance, WorkflowState.FAILED, "NODE_FAILED");
  }

  @Test
  void webhookHandlerFailsClosedWithoutAnInvoker() {
    NodeExecutionContext context =
        context(NodeType.WEBHOOK, "{\"url\":\"https://hooks.example.com\"}");

    assertThatThrownBy(() -> new WebhookNodeHandler().execute(context))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
  }

  @Test
  void approvalHandlerReturnsNoAdvanceTarget() {
    NodeExecutionContext context = context(NodeType.APPROVAL, "{\"approvers\":[]}");

    NodeExecutionResult result = new ApprovalNodeHandler().execute(context);

    assertThat(result.advanceTo()).isEmpty();
    assertThat(context.instance().getState()).isEqualTo(WorkflowState.WAITING);
    verify(tasks).createApprovalForNode(eq(tenantId), any(ApprovalTaskRequest.class));
    verify(port).log(any(), eq("n1"), eq("APPROVAL"), eq("NODE_WAITING"), eq(null));
  }

  @Test
  void taskHandlerCreatesATaskWithoutARoleAssignee() {
    NodeExecutionContext context = context(NodeType.TASK, "{\"approvers\":[\"plain\"]}");

    new TaskNodeHandler().execute(context);

    verify(tasks).create(eq(tenantId), any(com.awap.task.interfaces.dto.TaskRequest.class));
    assertThat(context.instance().getState()).isEqualTo(WorkflowState.WAITING);
  }

  @Test
  void subProcessHandlerValidatesTheDefinitionBeforeWaiting() {
    NodeExecutionContext context = context(NodeType.SUB_PROCESS, "{}");

    assertThatThrownBy(() -> new SubProcessNodeHandler().execute(context))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_INVALID_DEFINITION));
  }

  @Test
  void formAndDelayHandlersWait() {
    NodeExecutionContext form = context(NodeType.FORM, "{}");
    NodeExecutionResult formResult = new FormNodeHandler().execute(form);
    assertThat(formResult.advanceTo()).isEmpty();
    assertThat(form.instance().getState()).isEqualTo(WorkflowState.WAITING);

    NodeExecutionContext delay = context(NodeType.DELAY, "{\"delaySeconds\":10}");
    NodeExecutionResult delayResult = new DelayNodeHandler().execute(delay);
    assertThat(delayResult.advanceTo()).isEmpty();
    assertThat(delay.execution().getResumeAt()).isNotNull();
    assertThat(delay.instance().getState()).isEqualTo(WorkflowState.WAITING);
  }

  @Test
  void startEndAndGatewayHandlersReturnTheExpectedAdvance() {
    NodeExecutionContext start = context(NodeType.START, "{}");
    assertThat(new StartNodeHandler().execute(start).advanceTo()).contains("n1");

    NodeExecutionContext end = context(NodeType.END, "{}");
    assertThat(new EndNodeHandler().execute(end).advanceTo()).isEmpty();
    verify(port).transition(end.instance(), WorkflowState.COMPLETED, "WORKFLOW_COMPLETED");

    NodeExecutionContext decision = context(NodeType.DECISION, "{}");
    assertThat(new DecisionNodeHandler().execute(decision).advanceTo()).contains("n1");

    NodeExecutionContext merge = context(NodeType.MERGE, "{}");
    assertThat(new MergeGatewayHandler().execute(merge).advanceTo()).contains("n1");

    NodeExecutionContext parallel = context(NodeType.PARALLEL, "{}");
    assertThat(new ParallelGatewayHandler().execute(parallel).advanceTo()).contains("n1");
    assertThat(parallel.execution().getBranchTokenCount()).isEqualTo(1);
    verify(port)
        .log(eq(parallel.instance()), eq("n1"), eq("PARALLEL"), eq("NODE_FORKED"), anyString());
  }

  @Test
  void approvalWithUnknownRoleHasNoAssignee() {
    NodeExecutionContext context =
        context(NodeType.APPROVAL, "{\"approvers\":[\"role:NOT_A_ROLE\"]}");

    new ApprovalNodeHandler().execute(context);

    ArgumentCaptor<ApprovalTaskRequest> captor = ArgumentCaptor.forClass(ApprovalTaskRequest.class);
    verify(tasks).createApprovalForNode(eq(tenantId), captor.capture());
    assertThat(captor.getValue().assigneeId()).isNull();
  }

  @Test
  void parallelHandlerCountsOutgoingTransitions() {
    NodeExecutionContext context = context(NodeType.PARALLEL, "{\"joinNodeId\":\"m\"}");
    when(definitions.transitionsOf(any(), anyInt()))
        .thenReturn(
            List.of(
                new com.awap.workflow.domain.TransitionDefinition(
                    tenantId, UUID.randomUUID(), "n1", "a", null),
                new com.awap.workflow.domain.TransitionDefinition(
                    tenantId, UUID.randomUUID(), "n1", "b", null)));

    new ParallelGatewayHandler().execute(context);

    assertThat(context.execution().getBranchTokenCount()).isEqualTo(2);
    assertThat(context.execution().getJoinNodeId()).isEqualTo("m");
  }
}
