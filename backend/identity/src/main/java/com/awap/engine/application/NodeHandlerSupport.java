package com.awap.engine.application;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowState;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.TransitionDefinition;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Shared helper operations used by several {@link NodeHandler} implementations. */
final class NodeHandlerSupport {

  private NodeHandlerSupport() {}

  /** Parks the instance in WAITING and records the reason on the execution's audit trail. */
  static void waitForExternal(NodeExecutionContext context, String action) {
    NodeExecution execution = context.execution();
    execution.waitForExternal();
    context.executionRepository().save(execution);
    context.instance().transitionTo(WorkflowState.WAITING);
    context
        .runtime()
        .port()
        .log(
            context.instance(),
            context.node().getNodeId(),
            context.node().getNodeType().name(),
            action,
            null);
  }

  /** Resolves the assignee from the first {@code role:} approver, or {@code null} when unknown. */
  static UUID resolveAssignee(NodeExecutionContext context) {
    for (String approver : context.configReader().readApprovers(context.node())) {
      if (!approver.startsWith("role:")) {
        continue;
      }
      String role = approver.substring("role:".length());
      try {
        return context
            .runtime()
            .userRepository()
            .findFirstByTenantIdAndRole(context.instance().getTenantId(), Role.valueOf(role))
            .map(User::getId)
            .orElse(null);
      } catch (IllegalArgumentException ex) {
        return null;
      }
    }
    return null;
  }

  /** SLA deadline derived from the configured approval SLA, in minutes. */
  static Instant approvalDeadline(NodeExecutionContext context) {
    return Instant.now()
        .plusSeconds(context.configReader().readApprovalSlaMinutes(context.node()) * 60);
  }

  static List<NodeDefinition> nodesOf(NodeExecutionContext context) {
    return context
        .runtime()
        .workflowDefinitionService()
        .nodesOf(
            context.instance().getWorkflowDefinitionId(), context.instance().getWorkflowVersion());
  }

  static List<TransitionDefinition> transitionsOf(NodeExecutionContext context) {
    return context
        .runtime()
        .workflowDefinitionService()
        .transitionsOf(
            context.instance().getWorkflowDefinitionId(), context.instance().getWorkflowVersion());
  }
}
