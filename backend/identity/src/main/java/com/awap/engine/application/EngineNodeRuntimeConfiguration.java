package com.awap.engine.application;

import com.awap.ai.application.AiNodeService;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.script.application.ScriptNodeService;
import com.awap.task.application.TaskService;
import com.awap.webhook.application.WebhookDeliveryService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the runtime collaborators and the node timeout guard for the extracted engine (issue #410).
 *
 * <p>The guard depends on the {@link WorkflowEnginePort}; the port is implemented by {@link
 * WorkflowEngineCallbacks}, which resolves the executor lazily through a setter, so this graph has
 * no constructor cycle.
 */
@Configuration
class EngineNodeRuntimeConfiguration {

  @Bean
  NodeRuntime nodeRuntime(
      WorkflowDefinitionService workflowDefinitionService,
      TaskService taskService,
      UserRepository userRepository,
      ObjectProvider<WebhookInvoker> webhookInvoker,
      ObjectProvider<NodeTimeoutGuard> timeoutGuard,
      ObjectProvider<WebhookDeliveryService> webhookDeliveryService,
      ObjectProvider<AiNodeService> aiNodeService,
      ObjectProvider<ScriptNodeService> scriptNodeService,
      OutboxEventPublisher outboxEventPublisher,
      ObjectProvider<WorkflowEnginePort> port) {
    return new NodeRuntime(
        workflowDefinitionService,
        taskService,
        userRepository,
        webhookInvoker.getIfAvailable(),
        timeoutGuard.getIfAvailable(),
        webhookDeliveryService.getIfAvailable(),
        aiNodeService.getIfAvailable(),
        scriptNodeService.getIfAvailable(),
        outboxEventPublisher,
        new DeferredWorkflowEnginePort(port));
  }

  @Bean
  NodeTimeoutGuard nodeTimeoutGuard(
      NodeTimeoutSettings settings,
      NodeExecutionWatchdog watchdog,
      NodeTimeoutMetrics metrics,
      com.awap.engine.infrastructure.NodeExecutionRepository nodeExecutionRepository,
      NodeConfigReader configReader,
      ObjectProvider<WorkflowEnginePort> port,
      ObjectMapper objectMapper) {
    return new NodeTimeoutGuard(
        settings,
        watchdog,
        metrics,
        nodeExecutionRepository,
        configReader,
        new DeferredWorkflowEnginePort(port),
        objectMapper);
  }
}
