package com.awap.engine.application;

import com.awap.workflow.domain.NodeType;
import org.springframework.stereotype.Component;

/** START: completes immediately and follows its single outgoing transition. */
@Component
class StartNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.START;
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
            NodeType.START.name(),
            "NODE_COMPLETED",
            null);
    return NodeExecutionResult.advance(context.node().getNodeId());
  }
}
