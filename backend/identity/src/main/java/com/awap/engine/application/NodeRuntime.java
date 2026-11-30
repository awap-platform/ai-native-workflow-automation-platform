package com.awap.engine.application;

import com.awap.ai.application.AiNodeService;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.script.application.ScriptNodeService;
import com.awap.task.application.TaskService;
import com.awap.webhook.application.WebhookDeliveryService;
import com.awap.workflow.application.WorkflowDefinitionService;

/**
 * Long-lived adapters a node handler may need. Bundling them keeps {@link NodeHandler} and {@link
 * NodeExecutionContext} narrow and keeps the engine service free of per-type dependencies.
 *
 * <p>Optional adapters are {@code null} when a deployment has them switched off; the corresponding
 * handler fails closed with a typed error instead of performing a partial side effect.
 */
public record NodeRuntime(
    WorkflowDefinitionService workflowDefinitionService,
    TaskService taskService,
    UserRepository userRepository,
    WebhookInvoker webhookInvoker,
    NodeTimeoutGuard timeoutGuard,
    WebhookDeliveryService webhookDeliveryService,
    AiNodeService aiNodeService,
    ScriptNodeService scriptNodeService,
    OutboxEventPublisher outboxEventPublisher,
    WorkflowEnginePort port) {}
