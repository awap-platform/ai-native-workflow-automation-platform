package com.awap.engine.application;

import com.awap.ai.application.AiNodeService;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.task.application.ApprovalTaskRequest;
import com.awap.task.application.TaskService;
import com.awap.workflow.domain.NodeType;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** AI / AI_TASK: evaluates the model action; low confidence hands over to a human approval. */
@Component
class AiNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.AI;
  }

  @Override
  public Set<NodeType> supportedTypes() {
    return EnumSet.of(NodeType.AI, NodeType.AI_TASK);
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    AiNodeService aiNodeService = context.runtime().aiNodeService();
    if (aiNodeService == null) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.NOT_IMPLEMENTED,
          "AI node execution is not enabled in this deployment.");
    }
    AiNodeService.AiAction action;
    try {
      action = AiNodeService.AiAction.valueOf(context.configReader().readAiAction(context.node()));
    } catch (IllegalArgumentException ex) {
      throw new AwapException(
          ErrorCode.WORKFLOW_INVALID_DEFINITION,
          HttpStatus.BAD_REQUEST,
          "AI node '" + context.node().getNodeId() + "' has an unsupported action.");
    }
    String prompt = context.configReader().readAiPrompt(context.node()).orElse("");
    String schema = context.configReader().readAiSchema(context.node()).orElse(null);
    AiNodeService.AiNodeResult result =
        aiNodeService.evaluate(
            context.instance().getTenantId(),
            context.instance().getId(),
            context.node().getNodeId(),
            action,
            prompt,
            schema);
    if (result.requiresHumanApproval()) {
      UUID assigneeId = NodeHandlerSupport.resolveAssignee(context);
      TaskService taskService = context.runtime().taskService();
      taskService.createApprovalForNode(
          context.instance().getTenantId(),
          new ApprovalTaskRequest(
              "AI approval required: " + context.node().getName(),
              "Human approval is required for AI node '"
                  + context.node().getNodeId()
                  + "' because confidence "
                  + result.confidence()
                  + " is below the configured threshold.",
              context.instance().getId(),
              context.execution().getId(),
              assigneeId,
              context.configReader().readApprovers(context.node()),
              NodeHandlerSupport.approvalDeadline(context),
              (int) context.configReader().readApprovalSlaMinutes(context.node()),
              context.configReader().readReminderOffsetsMinutes(context.node())));
      NodeHandlerSupport.waitForExternal(context, "AI_HITL_REQUIRED");
      return NodeExecutionResult.waiting();
    }
    context.execution().complete(result.output());
    context.executionRepository().save(context.execution());
    context
        .runtime()
        .port()
        .log(
            context.instance(),
            context.node().getNodeId(),
            context.node().getNodeType().name(),
            "NODE_COMPLETED",
            result.output());
    return NodeExecutionResult.advance(context.node().getNodeId());
  }
}
