package com.awap.engine.application;

import com.awap.workflow.domain.NodeType;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.stereotype.Component;

/** MERGE / MERGE_GATEWAY: completes once the join has fired and advances. */
@Component
class MergeGatewayHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.MERGE;
  }

  @Override
  public Set<NodeType> supportedTypes() {
    return EnumSet.of(NodeType.MERGE, NodeType.MERGE_GATEWAY);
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
