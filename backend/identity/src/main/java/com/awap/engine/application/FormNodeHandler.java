package com.awap.engine.application;

import com.awap.workflow.domain.NodeType;
import org.springframework.stereotype.Component;

/** FORM: waits for an external submission. */
@Component
class FormNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.FORM;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    NodeHandlerSupport.waitForExternal(context, "NODE_WAITING");
    return NodeExecutionResult.waiting();
  }
}
