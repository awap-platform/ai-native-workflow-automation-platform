package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.workflow.domain.NodeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** SUB_PROCESS: starts a child instance and waits for its terminal event. */
@Component
class SubProcessNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.SUB_PROCESS;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    String definitionId = context.configReader().readSubProcessDefinitionId(context.node());
    if (definitionId == null) {
      throw new AwapException(
          ErrorCode.WORKFLOW_INVALID_DEFINITION,
          HttpStatus.BAD_REQUEST,
          "SUB_PROCESS node '" + context.node().getNodeId() + "' requires workflowDefinitionId.");
    }
    // Validate the optional pinned version before parking the parent in WAITING.
    context.configReader().readSubProcessVersion(context.node());
    NodeHandlerSupport.waitForExternal(context, "NODE_WAITING");
    context
        .runtime()
        .port()
        .startSubProcess(context.instance(), context.node(), context.execution());
    return NodeExecutionResult.waiting();
  }
}
