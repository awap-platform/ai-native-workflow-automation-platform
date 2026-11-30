package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.script.application.ScriptNodeService;
import com.awap.workflow.domain.NodeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** SCRIPT: executes the sandboxed script and completes with its output. */
@Component
class ScriptNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.SCRIPT;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    ScriptNodeService scriptNodeService = context.runtime().scriptNodeService();
    if (scriptNodeService == null) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.NOT_IMPLEMENTED,
          "SCRIPT node execution is not enabled in this deployment.");
    }
    String script =
        context
            .configReader()
            .readScript(context.node())
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.WORKFLOW_INVALID_DEFINITION,
                        HttpStatus.BAD_REQUEST,
                        "SCRIPT node '" + context.node().getNodeId() + "' requires a script."));
    ScriptNodeService.ScriptResult result =
        scriptNodeService.execute(
            context.instance().getTenantId(),
            context.instance().getId(),
            context.node().getNodeId(),
            script,
            context.configReader().readContextJson(context.node()));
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
