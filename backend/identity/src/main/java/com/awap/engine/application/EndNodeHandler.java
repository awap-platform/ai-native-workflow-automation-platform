package com.awap.engine.application;

import com.awap.engine.domain.WorkflowState;
import com.awap.workflow.domain.NodeType;
import org.springframework.stereotype.Component;

/** END: completes the node and the workflow instance. */
@Component
class EndNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.END;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    context.execution().complete("{}");
    context.executionRepository().save(context.execution());
    context
        .runtime()
        .port()
        .log(
            context.instance(),
            context.node().getNodeId(),
            NodeType.END.name(),
            "NODE_COMPLETED",
            null);
    context
        .runtime()
        .port()
        .transition(context.instance(), WorkflowState.COMPLETED, "WORKFLOW_COMPLETED");
    return NodeExecutionResult.waiting();
  }
}
