package com.awap.engine.application;

import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.ExecutionLogRepository;
import com.awap.engine.infrastructure.NodeExecutionRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapper;
import com.awap.engine.interfaces.dto.EngineMapperImpl;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.task.application.TaskService;
import com.awap.usage.application.UsageMeteringService;
import com.awap.workflow.application.SpelExpressionService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Builds the real engine object graph for unit tests, mirroring the Spring wiring without starting
 * a context. Optional adapters are left unset because none of the facade tests drive WEBHOOK, AI or
 * SCRIPT nodes.
 */
final class EngineTestGraph {

  final WorkflowEngineService facade;

  private EngineTestGraph(WorkflowEngineService facade) {
    this.facade = facade;
  }

  static EngineTestGraph build(
      WorkflowInstanceRepository instanceRepository,
      ExecutionLogRepository executionLogRepository,
      WorkflowDefinitionService workflowDefinitionService,
      NodeExecutionRepository nodeExecutionRepository,
      ExecutionContextRepository executionContextRepository,
      TaskService taskService,
      SpelExpressionService spelExpressionService,
      UserRepository userRepository,
      OutboxEventPublisher outboxEventPublisher,
      UsageMeteringService usageMeteringService,
      SagaService sagaService,
      ObjectMapper objectMapper) {
    NodeConfigReader configReader = new NodeConfigReader(objectMapper);
    WorkflowEngineCallbacks callbacks =
        new WorkflowEngineCallbacks(
            executionLogRepository,
            outboxEventPublisher,
            sagaService,
            workflowDefinitionService,
            nodeExecutionRepository,
            executionContextRepository,
            spelExpressionService,
            objectMapper);
    NodeRuntime runtime =
        new NodeRuntime(
            workflowDefinitionService,
            taskService,
            userRepository,
            null,
            null,
            null,
            null,
            null,
            outboxEventPublisher,
            callbacks);
    NodeExecutor nodeExecutor =
        new NodeExecutor(
            nodeExecutionRepository, configReader, runtime, NodeHandlerRegistry.standard());
    callbacks.setNodeExecutor(nodeExecutor);
    EngineMapper mapper = new EngineMapperImpl();
    WorkflowStartIdempotency idempotency =
        new WorkflowStartIdempotency(
            new WorkflowStartInserter(instanceRepository),
            instanceRepository,
            mapper,
            new IdempotencyRaceMetrics(new SimpleMeterRegistry()));
    WorkflowStartService startService =
        new WorkflowStartService(
            instanceRepository,
            executionContextRepository,
            workflowDefinitionService,
            usageMeteringService,
            mapper,
            configReader,
            objectMapper,
            idempotency);
    callbacks.setStartService(startService);
    WorkflowTransitionService transitionService =
        new WorkflowTransitionService(
            instanceRepository,
            nodeExecutionRepository,
            executionContextRepository,
            workflowDefinitionService,
            mapper,
            configReader,
            objectMapper,
            null);
    WorkflowRecoveryService recoveryService =
        new WorkflowRecoveryService(instanceRepository, mapper, null);
    return new EngineTestGraph(
        new WorkflowEngineService(
            instanceRepository,
            executionLogRepository,
            mapper,
            startService,
            transitionService,
            recoveryService,
            callbacks,
            nodeExecutor));
  }
}
