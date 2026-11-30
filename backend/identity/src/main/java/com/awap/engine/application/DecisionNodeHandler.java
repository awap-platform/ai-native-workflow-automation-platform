package com.awap.engine.application;

import com.awap.workflow.domain.NodeType;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.stereotype.Component;

/** DECISION / CONDITION: completes and lets the transition resolver pick the branch(es). */
@Component
class DecisionNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.DECISION;
  }

  @Override
  public Set<NodeType> supportedTypes() {
    return EnumSet.of(NodeType.DECISION, NodeType.CONDITION);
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
            context.node().getNodeType().name(),
            "NODE_COMPLETED",
            null);
    return NodeExecutionResult.advance(context.node().getNodeId());
  }
}
