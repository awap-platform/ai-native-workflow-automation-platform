package com.awap.engine.application;

import com.awap.workflow.domain.NodeType;
import java.time.Instant;
import org.springframework.stereotype.Component;

/** DELAY: schedules a resume instant and waits. */
@Component
class DelayNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.DELAY;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    long delaySeconds = context.configReader().readDelaySeconds(context.node());
    context.execution().scheduleResume(Instant.now().plusSeconds(delaySeconds));
    NodeHandlerSupport.waitForExternal(context, "NODE_DELAYED");
    return NodeExecutionResult.waiting();
  }
}
