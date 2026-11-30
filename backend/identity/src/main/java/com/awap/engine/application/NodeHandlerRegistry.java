package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.workflow.domain.NodeType;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Routes every {@link NodeType} to exactly one {@link NodeHandler}.
 *
 * <p>Duplicate mappings fail application startup so a newly added handler cannot silently shadow an
 * existing one. An unknown type fails closed with {@code WORKFLOW_INVALID_DEFINITION} instead of
 * being accepted as a no-op.
 */
@Component
final class NodeHandlerRegistry {

  private final Map<NodeType, NodeHandler> handlers;

  NodeHandlerRegistry(List<NodeHandler> discovered) {
    Map<NodeType, NodeHandler> mapped = new EnumMap<>(NodeType.class);
    for (NodeHandler handler : discovered) {
      for (NodeType type : handler.supportedTypes()) {
        NodeHandler previous = mapped.putIfAbsent(type, handler);
        if (previous != null) {
          throw new IllegalStateException(
              "Duplicate NodeHandler for "
                  + type
                  + ": "
                  + previous.getClass().getName()
                  + " and "
                  + handler.getClass().getName());
        }
      }
    }
    this.handlers = Collections.unmodifiableMap(mapped);
  }

  NodeHandler handlerFor(NodeType type) {
    NodeHandler handler = handlers.get(type);
    if (handler == null) {
      throw new AwapException(
          ErrorCode.WORKFLOW_INVALID_DEFINITION,
          HttpStatus.BAD_REQUEST,
          "Unsupported workflow node type: " + type + ".");
    }
    return handler;
  }

  int size() {
    return handlers.size();
  }

  /** Registry with every built-in handler; used by unit tests and non-Spring callers. */
  static NodeHandlerRegistry standard() {
    return new NodeHandlerRegistry(StandardNodeHandlers.all());
  }
}
