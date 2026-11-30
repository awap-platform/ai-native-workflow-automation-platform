package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.NodeExecutionStatus;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeRetryPolicy;
import com.awap.workflow.domain.NodeType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * Drives one node execution end to end: replay guard, timeout measurement, handler dispatch and
 * failure/retry/dead-letter persistence.
 *
 * <p>Timeout handling is delegated to {@link NodeTimeoutGuard}. The measured region contains only
 * the node's own work; advancing to the next node happens after the watchdog returns so a slow
 * downstream chain is never attributed to this node.
 */
final class NodeExecutionRunner {

  private static final Logger log = LoggerFactory.getLogger(NodeExecutionRunner.class);

  static final String RETRY_EXHAUSTED_METRIC = "awap.node.retry.exhausted";

  private final NodeExecutionRepository nodeExecutionRepository;
  private final NodeConfigReader configReader;
  private final NodeRuntime runtime;
  private final NodeHandlerRegistry handlerRegistry;

  NodeExecutionRunner(
      NodeExecutionRepository nodeExecutionRepository,
      NodeConfigReader configReader,
      NodeRuntime runtime,
      NodeHandlerRegistry handlerRegistry) {
    this.nodeExecutionRepository = nodeExecutionRepository;
    this.configReader = configReader;
    this.runtime = runtime;
    this.handlerRegistry = handlerRegistry;
  }

  /** Locates the START node and executes it, kicking off the workflow. */
  void executeStartNode(WorkflowInstance instance) {
    NodeDefinition startNode =
        nodesOf(instance).stream()
            .filter(node -> node.getNodeType() == NodeType.START)
            .findFirst()
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.WORKFLOW_INVALID_DEFINITION,
                        HttpStatus.BAD_REQUEST,
                        "Workflow has no START node."));
    executeNode(instance, startNode);
  }

  void executeNode(WorkflowInstance instance, NodeDefinition node) {
    executeNode(instance, node, false);
  }

  void executeNode(WorkflowInstance instance, NodeDefinition node, boolean replayMode) {
    if (instance.getState() == WorkflowState.PAUSED) {
      return;
    }
    if (instance.getState() == WorkflowState.COMPLETED
        || instance.getState() == WorkflowState.CANCELLED
        || instance.getState() == WorkflowState.FAILED) {
      return;
    }
    instance.transitionTo(WorkflowState.RUNNING);
    NodeExecution execution =
        nodeExecutionRepository
            .findByWorkflowInstanceIdAndNodeId(instance.getId(), node.getNodeId())
            .orElseGet(
                () ->
                    nodeExecutionRepository.save(
                        new NodeExecution(
                            instance.getTenantId(),
                            instance.getId(),
                            node.getNodeId(),
                            node.getNodeType().name())));

    // Replay guarantee: an external call that already produced an output is reused instead of being
    // sent again. A failed external call is not retried during replay either.
    if (replayMode && node.getNodeType().isExternalCall()) {
      if (execution.getOutputJson() != null) {
        port()
            .log(
                instance,
                node.getNodeId(),
                node.getNodeType().name(),
                "NODE_REPLAYED",
                "output replayed");
        port().advanceFrom(instance, node.getNodeId());
      } else {
        execution.fail("External call was not repeated during replay.");
        nodeExecutionRepository.save(execution);
        port()
            .log(
                instance,
                node.getNodeId(),
                node.getNodeType().name(),
                "NODE_REPLAY_SKIPPED",
                "external call was not repeated during replay");
        if (instance.getState() != WorkflowState.FAILED) {
          port().transition(instance, WorkflowState.FAILED, "REPLAY_EXTERNAL_CALL_SUPPRESSED");
        }
      }
      return;
    }

    if (execution.getStatus() == NodeExecutionStatus.COMPLETED
        || execution.getStatus() == NodeExecutionStatus.WAITING) {
      return;
    }

    execution.start();
    NodeTimeoutResolution resolution =
        runtime.timeoutGuard() == null ? null : runtime.timeoutGuard().resolve(node);
    try {
      Optional<String> advanceTo = dispatch(instance, node, execution, resolution);
      if (advanceTo.isPresent()) {
        port().recordSagaStep(instance, node, execution);
        port().advanceFrom(instance, advanceTo.get());
      }
    } catch (NodeTimeoutException ex) {
      handleTimeout(
          instance, node, execution, resolution, ex.elapsed(), ex.getMessage(), replayMode);
    } catch (NodeTimeoutRejectedException ex) {
      handleTimeout(
          instance, node, execution, resolution, Duration.ZERO, ex.getMessage(), replayMode);
    } catch (NodeInterruptedExecutionException ex) {
      handleTimeout(
          instance, node, execution, resolution, Duration.ZERO, ex.getMessage(), replayMode);
      throw ex;
    } catch (RuntimeException ex) {
      if (runtime.timeoutGuard() != null && runtime.timeoutGuard().isTimeoutFailure(ex)) {
        runtime.timeoutGuard().recordDatabaseTimeout(node, resolution);
        handleTimeout(
            instance,
            node,
            execution,
            resolution,
            Duration.ZERO,
            "Database operation timed out: " + ex.getMessage(),
            replayMode);
      } else {
        handleFailure(instance, node, execution, ex, replayMode);
      }
    }
  }

  private Optional<String> dispatch(
      WorkflowInstance instance,
      NodeDefinition node,
      NodeExecution execution,
      NodeTimeoutResolution resolution) {
    NodeTimeoutGuard guard = runtime.timeoutGuard();
    if (guard == null) {
      return dispatchNode(instance, node, execution, resolution);
    }
    return guard.measureNodeExecution(
        node, resolution, () -> dispatchNode(instance, node, execution, resolution));
  }

  /** Node-type dispatch. Returns the node id to advance from, or empty when the node waits/ends. */
  private Optional<String> dispatchNode(
      WorkflowInstance instance,
      NodeDefinition node,
      NodeExecution execution,
      NodeTimeoutResolution resolution) {
    NodeExecutionContext context =
        new NodeExecutionContext(
            instance, node, execution, resolution, nodeExecutionRepository, configReader, runtime);
    return handlerRegistry.handlerFor(node.getNodeType()).execute(context).advanceTo();
  }

  private void handleTimeout(
      WorkflowInstance instance,
      NodeDefinition node,
      NodeExecution execution,
      NodeTimeoutResolution resolution,
      Duration elapsed,
      String reason,
      boolean replayMode) {
    if (runtime.timeoutGuard() == null) {
      handleFailure(
          instance,
          node,
          execution,
          new NodeTimeoutException(
              node.getNodeType().name(), node.getNodeId(), Duration.ZERO, elapsed),
          replayMode);
      return;
    }
    runtime
        .timeoutGuard()
        .onTimeout(instance, node, execution, resolution, elapsed, reason, replayMode);
  }

  private void handleFailure(
      WorkflowInstance instance,
      NodeDefinition node,
      NodeExecution execution,
      RuntimeException ex,
      boolean replayMode) {
    execution.fail(ex.getMessage());
    NodeRetryPolicy policy = retryPolicyOf(node);
    boolean retryable = policy.isRetryable(ex);
    if (!replayMode && retryable && policy.allowsAnotherAttempt(execution.getAttempt())) {
      Instant nextAttemptAt = policy.nextAttemptAt(Instant.now(), execution.getAttempt());
      execution.scheduleResume(nextAttemptAt);
      nodeExecutionRepository.save(execution);
      port()
          .log(
              instance,
              node.getNodeId(),
              node.getNodeType().name(),
              "NODE_RETRY_SCHEDULED",
              "attempt="
                  + execution.getAttempt()
                  + " "
                  + policy.describe()
                  + " nextAttemptAt="
                  + nextAttemptAt
                  + " idempotencyKey="
                  + execution.idempotencyKey());
      return;
    }
    String reason = !retryable ? "PERMANENT" : replayMode ? "REPLAY_SUPPRESSED" : "EXHAUSTED";
    deadLetter(instance, node, execution, ex.getMessage(), reason, policy);
    nodeExecutionRepository.save(execution);
    port()
        .log(instance, node.getNodeId(), node.getNodeType().name(), "NODE_FAILED", ex.getMessage());
    port().transition(instance, WorkflowState.FAILED, "NODE_FAILED");
  }

  private NodeRetryPolicy retryPolicyOf(NodeDefinition node) {
    try {
      return configReader.readRetryPolicy(node);
    } catch (AwapException ex) {
      // The definition save path rejects malformed policies, so this is a tampered/legacy row:
      // fail closed with the safe default instead of escaping the failure handler.
      log.warn("Node {} has an unreadable retryPolicy; using defaults.", node.getNodeId(), ex);
      return NodeRetryPolicy.defaults();
    }
  }

  /** Publishes the node DLQ fact and counts the terminal retry outcome (issue #210). */
  private void deadLetter(
      WorkflowInstance instance,
      NodeDefinition node,
      NodeExecution execution,
      String error,
      String reason,
      NodeRetryPolicy policy) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tenantId", instance.getTenantId().toString());
    payload.put("workflowInstanceId", instance.getId().toString());
    payload.put("nodeId", node.getNodeId());
    payload.put("nodeType", node.getNodeType().name());
    payload.put("attempts", execution.getAttempt());
    payload.put("maxAttempts", policy.maxAttempts());
    payload.put("reason", reason);
    payload.put("error", error);
    payload.put("idempotencyKey", execution.idempotencyKey());
    if (runtime.outboxEventPublisher() != null) {
      runtime
          .outboxEventPublisher()
          .publish(instance.getTenantId(), "WORKFLOW", instance.getId(), "NODE_DLQ", payload);
    }
    Counter.builder(RETRY_EXHAUSTED_METRIC)
        .tag("nodeType", node.getNodeType().name())
        .tag("reason", reason)
        .register(Metrics.globalRegistry)
        .increment();
    log.warn(
        "Node {} ({}) moved to the node DLQ after {} attempt(s): {}",
        node.getNodeId(),
        node.getNodeType(),
        execution.getAttempt(),
        error);
  }

  void resumeFailedNodes(WorkflowInstance instance) {
    resumeFailedNodes(instance, false);
  }

  void resumeFailedNodes(WorkflowInstance instance, boolean replayMode) {
    failedOrTimedOutExecutions(instance)
        .forEach(
            execution ->
                nodesOf(instance).stream()
                    .filter(node -> node.getNodeId().equals(execution.getNodeId()))
                    .findFirst()
                    .ifPresent(node -> executeNode(instance, node, replayMode)));
  }

  /** FAILED and TIMED_OUT executions are both re-drivable; the query stays the same for both. */
  private Stream<NodeExecution> failedOrTimedOutExecutions(WorkflowInstance instance) {
    return Stream.concat(
        nodeExecutionRepository
            .findByWorkflowInstanceIdAndStatus(instance.getId(), NodeExecutionStatus.FAILED)
            .stream(),
        nodeExecutionRepository
            .findByWorkflowInstanceIdAndStatus(instance.getId(), NodeExecutionStatus.TIMED_OUT)
            .stream());
  }

  /**
   * Deterministic replay/recovery: re-drives unfinished nodes from the recorded execution state.
   * External calls are never repeated; recorded outputs are replayed instead.
   */
  void replayFromRecordedState(WorkflowInstance instance) {
    List<NodeExecution> unfinished =
        nodeExecutionRepository
            .findByWorkflowInstanceIdOrderByCreatedAtAsc(instance.getId())
            .stream()
            .filter(
                execution ->
                    execution.getStatus().isFailed()
                        || execution.getStatus() == NodeExecutionStatus.RUNNING
                        || execution.getStatus() == NodeExecutionStatus.PENDING)
            .toList();
    for (NodeExecution execution : unfinished) {
      if (execution.getStatus() == NodeExecutionStatus.RUNNING) {
        execution.resetForRetry();
        nodeExecutionRepository.save(execution);
      }
      nodesOf(instance).stream()
          .filter(node -> node.getNodeId().equals(execution.getNodeId()))
          .findFirst()
          .ifPresent(node -> executeNode(instance, node, true));
    }
    if (unfinished.isEmpty()) {
      log.debug("Replay for instance {} found no unfinished nodes", instance.getId());
    }
  }

  private WorkflowEnginePort port() {
    return runtime.port();
  }

  private List<NodeDefinition> nodesOf(WorkflowInstance instance) {
    return runtime
        .workflowDefinitionService()
        .nodesOf(instance.getWorkflowDefinitionId(), instance.getWorkflowVersion());
  }
}
