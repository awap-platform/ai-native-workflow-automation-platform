package com.awap.engine.application;

import com.awap.task.application.TaskService;
import com.awap.task.interfaces.dto.TaskRequest;
import com.awap.workflow.domain.NodeType;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** TASK: creates a human task and waits for it to be completed. */
@Component
class TaskNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.TASK;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    UUID assigneeId = NodeHandlerSupport.resolveAssignee(context);
    String description = "Auto-created by workflow node " + context.node().getNodeId();
    TaskService taskService = context.runtime().taskService();
    taskService.create(
        context.instance().getTenantId(),
        new TaskRequest(
            context.node().getName(),
            description,
            context.instance().getId(),
            context.execution().getId(),
            assigneeId,
            context.configReader().readTaskSlaMinutes(context.node()),
            context.configReader().readReminderOffsetsMinutes(context.node())));
    NodeHandlerSupport.waitForExternal(context, "NODE_WAITING");
    return NodeExecutionResult.waiting();
  }
}
