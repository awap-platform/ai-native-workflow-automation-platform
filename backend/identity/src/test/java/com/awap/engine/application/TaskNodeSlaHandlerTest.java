package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.task.application.TaskService;
import com.awap.task.interfaces.dto.TaskRequest;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** TASK node handler forwards the configured taskSlaMinutes into task creation (issue 625). */
class TaskNodeSlaHandlerTest {

  private final NodeExecutionRepository executions = mock(NodeExecutionRepository.class);
  private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
  private final TaskService tasks = mock(TaskService.class);
  private final UserRepository users = mock(UserRepository.class);
  private final WorkflowEnginePort port = mock(WorkflowEnginePort.class);
  private final UUID tenantId = UUID.randomUUID();

  private NodeExecutionContext context(String config) {
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(tenantId, UUID.randomUUID(), "n1", NodeType.TASK, "Task one", config, 0);
    NodeExecution execution = new NodeExecution(tenantId, instance.getId(), "n1", "TASK");
    NodeRuntime runtime =
        new NodeRuntime(definitions, tasks, users, null, null, null, null, null, null, port);
    return new NodeExecutionContext(
        instance,
        node,
        execution,
        null,
        executions,
        new NodeConfigReader(new ObjectMapper()),
        runtime);
  }

  private TaskRequest createdRequest(NodeExecutionContext context) {
    clearInvocations(tasks);
    new TaskNodeHandler().execute(context);
    ArgumentCaptor<TaskRequest> captor = ArgumentCaptor.forClass(TaskRequest.class);
    verify(tasks).create(eq(tenantId), captor.capture());
    assertThat(context.instance().getState()).isEqualTo(WorkflowState.WAITING);
    return captor.getValue();
  }

  @Test
  void forwardsTheConfiguredTaskSlaMinutes() {
    NodeExecutionContext context = context("{\"taskSlaMinutes\":30}");

    TaskRequest request = createdRequest(context);

    assertThat(request.taskSlaMinutes()).isEqualTo(30);
    assertThat(request.title()).isEqualTo("Task one");
    assertThat(request.workflowInstanceId()).isEqualTo(context.instance().getId());
  }

  @Test
  void leavesTheTaskSlaNullWhenNotConfiguredOrInvalidOnATamperedRow() {
    assertThat(createdRequest(context("{}")).taskSlaMinutes()).isNull();
    assertThat(createdRequest(context("{\"taskSlaMinutes\":0}")).taskSlaMinutes()).isNull();
    assertThat(createdRequest(context("{\"taskSlaMinutes\":\"30\"}")).taskSlaMinutes()).isNull();
  }
}
