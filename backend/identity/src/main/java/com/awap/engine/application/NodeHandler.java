package com.awap.engine.application;

import com.awap.workflow.domain.NodeType;
import java.util.EnumSet;
import java.util.Set;

/**
 * Strategy for executing exactly one workflow node type (issue #410).
 *
 * <p>Every supported {@link NodeType} is routed to exactly one handler by {@link
 * NodeHandlerRegistry}. Handlers receive a narrow {@link NodeExecutionContext}; they never depend
 * on the engine service, so adding a node type does not touch the engine constructor.
 */
public interface NodeHandler {

  /** Primary node type handled by this strategy. */
  NodeType type();

  /**
   * All node types routed to this handler. Type aliases (for example {@code PARALLEL} and {@code
   * PARALLEL_GATEWAY}) share one handler through this default method.
   */
  default Set<NodeType> supportedTypes() {
    return EnumSet.of(type());
  }

  /**
   * Executes the node and reports whether the engine should advance from it.
   *
   * <p>A handler must persist exactly one terminal {@code node_executions} state change and exactly
   * one audit log row for the node; failures are raised as exceptions and turned into a single
   * failure row by the runner.
   */
  NodeExecutionResult execute(NodeExecutionContext context);
}
