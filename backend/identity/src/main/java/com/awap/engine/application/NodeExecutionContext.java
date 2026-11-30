package com.awap.engine.application;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.workflow.domain.NodeDefinition;

/**
 * Everything a {@link NodeHandler} needs to execute one node without reaching back into the engine
 * service. The execution repository and config reader are request-scoped collaborators; the runtime
 * bundles the long-lived adapters (tasks, webhooks, AI, scripts, saga/outbox port).
 */
public record NodeExecutionContext(
    WorkflowInstance instance,
    NodeDefinition node,
    NodeExecution execution,
    NodeTimeoutResolution resolution,
    NodeExecutionRepository executionRepository,
    NodeConfigReader configReader,
    NodeRuntime runtime) {}
