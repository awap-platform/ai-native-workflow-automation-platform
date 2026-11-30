package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.workflow.domain.NodeType;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Node handler registry contract (issue #410). */
class NodeHandlerRegistryTest {

  private static NodeHandler handler(NodeType type) {
    return new NodeHandler() {
      @Override
      public NodeType type() {
        return type;
      }

      @Override
      public NodeExecutionResult execute(NodeExecutionContext context) {
        return NodeExecutionResult.waiting();
      }
    };
  }

  @Test
  void everyNodeTypeResolvesToExactlyOneHandler() {
    NodeHandlerRegistry registry = NodeHandlerRegistry.standard();

    for (NodeType type : NodeType.values()) {
      assertThat(registry.handlerFor(type)).as("handler for %s", type).isNotNull();
    }
    assertThat(registry.size()).isEqualTo(NodeType.values().length);
  }

  @Test
  void anUnknownNodeTypeFailsClosedWithoutWrites() {
    NodeHandlerRegistry empty = new NodeHandlerRegistry(List.of());

    assertThatThrownBy(() -> empty.handlerFor(NodeType.START))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_INVALID_DEFINITION);
              assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            });
  }

  @Test
  void twoHandlersForTheSameTypeFailStartup() {
    assertThatThrownBy(
            () ->
                new NodeHandlerRegistry(List.of(handler(NodeType.START), handler(NodeType.START))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Duplicate NodeHandler for START");
  }

  @Test
  void aliasTypesShareTheCanonicalHandler() {
    NodeHandlerRegistry registry = NodeHandlerRegistry.standard();

    assertThat(registry.handlerFor(NodeType.PARALLEL_GATEWAY))
        .isSameAs(registry.handlerFor(NodeType.PARALLEL));
    assertThat(registry.handlerFor(NodeType.MERGE_GATEWAY))
        .isSameAs(registry.handlerFor(NodeType.MERGE));
    assertThat(registry.handlerFor(NodeType.CONDITION))
        .isSameAs(registry.handlerFor(NodeType.DECISION));
    assertThat(registry.handlerFor(NodeType.AI_TASK)).isSameAs(registry.handlerFor(NodeType.AI));
  }
}
