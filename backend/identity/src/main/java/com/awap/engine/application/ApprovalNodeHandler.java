package com.awap.engine.application;

import com.awap.task.application.ApprovalTaskRequest;
import com.awap.task.application.TaskService;
import com.awap.workflow.domain.NodeType;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** APPROVAL: creates an approval task with approvers and an SLA, then waits. */
@Component
class ApprovalNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.APPROVAL;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    UUID assigneeId = NodeHandlerSupport.resolveAssignee(context);
    String description = "Auto-created by workflow node " + context.node().getNodeId();
    TaskService taskService = context.runtime().taskService();
    taskService.createApprovalForNode(
        context.instance().getTenantId(),
        new ApprovalTaskRequest(
            context.node().getName(),
            description,
            context.instance().getId(),
            context.execution().getId(),
            assigneeId,
            context.configReader().readApprovers(context.node()),
            NodeHandlerSupport.approvalDeadline(context),
            (int) context.configReader().readApprovalSlaMinutes(context.node()),
            context.configReader().readReminderOffsetsMinutes(context.node())));
    NodeHandlerSupport.waitForExternal(context, "NODE_WAITING");
    return NodeExecutionResult.waiting();
  }
}
