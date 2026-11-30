package com.awap.engine.application;

import java.util.List;

/**
 * Canonical non-Spring handler list, kept in one place so tests and production cover every type.
 */
final class StandardNodeHandlers {

  private StandardNodeHandlers() {}

  static List<NodeHandler> all() {
    return List.of(
        new StartNodeHandler(),
        new EndNodeHandler(),
        new FormNodeHandler(),
        new DelayNodeHandler(),
        new ParallelGatewayHandler(),
        new MergeGatewayHandler(),
        new DecisionNodeHandler(),
        new WebhookNodeHandler(),
        new SubProcessNodeHandler(),
        new ApprovalNodeHandler(),
        new TaskNodeHandler(),
        new AiNodeHandler(),
        new ScriptNodeHandler());
  }
}
