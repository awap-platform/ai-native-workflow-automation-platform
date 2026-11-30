package com.awap.engine.application;

import com.awap.workflow.domain.NodeType;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.stereotype.Component;

/** PARALLEL / PARALLEL_GATEWAY: opens one branch token per outgoing transition. */
@Component
class ParallelGatewayHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.PARALLEL;
  }

  @Override
  public Set<NodeType> supportedTypes() {
    return EnumSet.of(NodeType.PARALLEL, NodeType.PARALLEL_GATEWAY);
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    int branches =
        (int)
            NodeHandlerSupport.transitionsOf(context).stream()
                .filter(transition -> transition.getFromNodeId().equals(context.node().getNodeId()))
                .count();
    context.execution().openBranches(Math.max(branches, 1));
    context.execution().setJoinNodeId(context.configReader().readJoinNodeId(context.node()));
    context.execution().complete("{}");
    context.executionRepository().save(context.execution());
    context
        .runtime()
        .port()
        .log(
            context.instance(),
            context.node().getNodeId(),
            context.node().getNodeType().name(),
            "NODE_FORKED",
            "branches=" + branches);
    return NodeExecutionResult.advance(context.node().getNodeId());
  }
}
