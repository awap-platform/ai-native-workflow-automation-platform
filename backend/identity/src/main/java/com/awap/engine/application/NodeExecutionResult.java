package com.awap.engine.application;

import java.util.Optional;

/**
 * Outcome of a single node execution.
 *
 * @param advanceTo node id the engine should advance from, or empty when the node waits or ends
 */
public record NodeExecutionResult(Optional<String> advanceTo) {

  /** The node completed and the engine should follow its outgoing transitions. */
  public static NodeExecutionResult advance(String nodeId) {
    return new NodeExecutionResult(Optional.of(nodeId));
  }

  /** The node parked the instance in WAITING or completed it; no transition to follow. */
  public static NodeExecutionResult waiting() {
    return new NodeExecutionResult(Optional.empty());
  }
}
