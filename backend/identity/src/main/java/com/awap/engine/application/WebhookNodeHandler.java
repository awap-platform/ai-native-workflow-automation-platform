package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.webhook.application.WebhookAttemptResult;
import com.awap.webhook.application.WebhookDeliveryService;
import com.awap.webhook.domain.WebhookDelivery;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * WEBHOOK: the first attempt is synchronous and runs inside the enforced timeout (only the outbound
 * HTTP call is interrupt-safe). Retryable failures are handed over to the durable delivery queue
 * (the node waits; the scheduler drives the remaining attempts). Permanent failures and exhausted
 * budgets fail the node and instance.
 */
@Component
class WebhookNodeHandler implements NodeHandler {

  @Override
  public NodeType type() {
    return NodeType.WEBHOOK;
  }

  @Override
  public NodeExecutionResult execute(NodeExecutionContext context) {
    WebhookInvoker webhookInvoker = context.runtime().webhookInvoker();
    if (webhookInvoker == null) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.SERVICE_UNAVAILABLE,
          "WEBHOOK executor is not configured.");
    }
    NodeTimeoutGuard timeoutGuard = context.runtime().timeoutGuard();
    WebhookAttemptResult attempt =
        timeoutGuard == null
            ? webhookInvoker.invoke(context.instance(), context.node(), context.execution())
            : timeoutGuard.measureExternalCall(
                context.node(),
                context.resolution(),
                () ->
                    webhookInvoker.invoke(context.instance(), context.node(), context.execution()));
    if (attempt.success()) {
      String output = attempt.responseBodyOrEmptyObject();
      context.execution().complete(output);
      context.executionRepository().save(context.execution());
      context
          .runtime()
          .port()
          .log(
              context.instance(),
              context.node().getNodeId(),
              context.node().getNodeType().name(),
              "NODE_COMPLETED",
              output);
      return NodeExecutionResult.advance(context.node().getNodeId());
    }

    String error = errorOf(attempt);
    int maxAttempts = context.configReader().readMaxAttempts(context.node());
    String targetUrl = webhookInvoker.targetUrl(context.node());
    WebhookDeliveryService deliveryService = context.runtime().webhookDeliveryService();
    if (deliveryService == null
        || targetUrl == null
        || deliveryService.policy().isPermanent(attempt.statusCode())) {
      if (deliveryService != null && targetUrl != null) {
        deliveryService.recordPermanentFailure(
            pendingDelivery(context, webhookInvoker, targetUrl, maxAttempts, attempt, error),
            Instant.now());
      }
      failWebhookNode(context, error);
      return NodeExecutionResult.waiting();
    }

    WebhookDelivery delivery =
        deliveryService.scheduleRetryAfterFailure(
            pendingDelivery(context, webhookInvoker, targetUrl, maxAttempts, attempt, error),
            Instant.now());
    handOverToScheduler(context, delivery, maxAttempts);
    return NodeExecutionResult.waiting();
  }

  private void handOverToScheduler(
      NodeExecutionContext context, WebhookDelivery delivery, int maxAttempts) {
    context.execution().waitForExternal();
    context.executionRepository().save(context.execution());
    context.instance().transitionTo(WorkflowState.WAITING);
    context
        .runtime()
        .port()
        .log(
            context.instance(),
            context.node().getNodeId(),
            context.node().getNodeType().name(),
            "NODE_RETRY_SCHEDULED",
            "attempt=1 maxAttempts="
                + maxAttempts
                + " deliveryId="
                + delivery.getId()
                + " nextAttemptAt="
                + delivery.getNextAttemptAt());
  }

  private WebhookDeliveryService.PendingDelivery pendingDelivery(
      NodeExecutionContext context,
      WebhookInvoker webhookInvoker,
      String targetUrl,
      int maxAttempts,
      WebhookAttemptResult attempt,
      String error) {
    WorkflowInstance instance = context.instance();
    NodeDefinition node = context.node();
    NodeExecution execution = context.execution();
    return new WebhookDeliveryService.PendingDelivery(
        instance.getTenantId(),
        instance.getId(),
        execution.getId(),
        node.getNodeId(),
        targetUrl,
        webhookInvoker.payload(node),
        WebhookDelivery.idempotencyKey(instance.getId(), node.getNodeId(), execution.getId()),
        1,
        maxAttempts,
        attempt.statusCode(),
        error);
  }

  private void failWebhookNode(NodeExecutionContext context, String error) {
    context.execution().fail(error);
    context.executionRepository().save(context.execution());
    context
        .runtime()
        .port()
        .log(
            context.instance(),
            context.node().getNodeId(),
            context.node().getNodeType().name(),
            "NODE_FAILED",
            error);
    context.runtime().port().transition(context.instance(), WorkflowState.FAILED, "NODE_FAILED");
  }

  private String errorOf(WebhookAttemptResult attempt) {
    if (attempt.error().isPresent()) {
      return attempt.error().get();
    }
    return attempt.transportFailure()
        ? "Webhook transport failure."
        : "Webhook target returned status " + attempt.statusCode() + ".";
  }
}
