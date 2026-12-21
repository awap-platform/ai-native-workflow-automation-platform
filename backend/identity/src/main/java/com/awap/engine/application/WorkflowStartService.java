package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.ExecutionContext;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapper;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.usage.application.UsageMeteringService;
import com.awap.usage.domain.UsageEventKeys;
import com.awap.usage.domain.UsageMetric;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.ProcessSlaPolicy;
import com.awap.workflow.domain.WorkflowDefinition;
import com.awap.workflow.domain.WorkflowVersion;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Starts workflow instances and sub-process children (issue #410).
 *
 * <p>{@link WorkflowStartIdempotency} inserts the CREATED row in the caller's transaction and
 * resolves the concurrent-start race there; the quota reservation, execution-context save,
 * transition to STARTED and start-node execution all commit or roll back with that row.
 */
@Service
public class WorkflowStartService {

  private final WorkflowInstanceRepository instanceRepository;
  private final ExecutionContextRepository executionContextRepository;
  private final WorkflowDefinitionService workflowDefinitionService;
  private final UsageMeteringService usageMeteringService;
  private final EngineMapper engineMapper;
  private final NodeConfigReader configReader;
  private final ObjectMapper objectMapper;
  private final WorkflowStartIdempotency idempotency;

  @Autowired
  public WorkflowStartService(
      WorkflowInstanceRepository instanceRepository,
      ExecutionContextRepository executionContextRepository,
      WorkflowDefinitionService workflowDefinitionService,
      UsageMeteringService usageMeteringService,
      EngineMapper engineMapper,
      NodeConfigReader configReader,
      ObjectMapper objectMapper,
      WorkflowStartIdempotency idempotency) {
    this.instanceRepository = instanceRepository;
    this.executionContextRepository = executionContextRepository;
    this.workflowDefinitionService = workflowDefinitionService;
    this.usageMeteringService = usageMeteringService;
    this.engineMapper = engineMapper;
    this.configReader = configReader;
    this.objectMapper = objectMapper;
    this.idempotency = idempotency;
  }

  @Transactional
  public WorkflowStartResult start(
      WorkflowEnginePort port,
      NodeExecutor nodeExecutor,
      UUID tenantId,
      StartWorkflowRequest request) {
    if (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()) {
      var existing =
          instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, request.idempotencyKey());
      if (existing.isPresent()) {
        return idempotency.replayExisting(existing.get(), request);
      }
    }

    WorkflowDefinition definition =
        workflowDefinitionService.getPublished(tenantId, request.workflowDefinitionId());

    WorkflowStartIdempotency.StartAttempt attempt =
        idempotency.insertOrReplay(tenantId, request, definition);
    if (attempt.replayed()) {
      return WorkflowStartResult.replayed(engineMapper.toResponse(attempt.instance()));
    }

    // The managed row was inserted and re-fetched in this transaction, so a later failure rolls it
    // back with the rest of the start instead of leaving an orphan CREATED row.
    WorkflowInstance instance = attempt.instance();
    // Issue 624: snapshot the process SLA deadline at start; the managed row is flushed on commit.
    workflowDefinitionService
        .processSlaOfVersion(tenantId, definition.getId(), definition.getCurrentVersion())
        .ifPresent(policy -> instance.applyProcessSla(policy, Instant.now()));
    usageMeteringService.reserve(
        tenantId,
        UsageMetric.WORKFLOW_EXECUTION,
        1L,
        UsageEventKeys.workflowStarted(instance.getId()));
    executionContextRepository.save(
        new ExecutionContext(tenantId, instance.getId(), request.contextJson()));

    instance.transitionTo(WorkflowState.STARTED);
    port.log(instance, null, null, "INSTANCE_STARTED", "Workflow instance started.");
    port.publishAnalytics(instance, "WORKFLOW_STARTED", null, 0L);
    port.publishLifecycle(instance, "WORKFLOW_STARTED");

    nodeExecutor.executeStartNode(instance);
    return WorkflowStartResult.created(engineMapper.toResponse(instance));
  }

  @Transactional
  public void startSubProcess(
      WorkflowEnginePort port,
      NodeExecutor nodeExecutor,
      WorkflowInstance parent,
      NodeDefinition node,
      NodeExecution execution) {
    String definitionId = configReader.readSubProcessDefinitionId(node);
    if (definitionId == null) {
      throw new AwapException(
          ErrorCode.WORKFLOW_INVALID_DEFINITION,
          HttpStatus.BAD_REQUEST,
          "SUB_PROCESS node '" + node.getNodeId() + "' requires workflowDefinitionId.");
    }
    UUID definitionUuid;
    try {
      definitionUuid = UUID.fromString(definitionId);
    } catch (IllegalArgumentException ex) {
      throw new AwapException(
          ErrorCode.WORKFLOW_INVALID_DEFINITION,
          HttpStatus.BAD_REQUEST,
          "SUB_PROCESS workflowDefinitionId is not a UUID: " + definitionId);
    }
    Optional<Integer> configuredVersion = configReader.readSubProcessVersion(node);
    WorkflowVersion pinned =
        configuredVersion.isPresent()
            ? workflowDefinitionService.getPublishedVersion(
                parent.getTenantId(), definitionUuid, configuredVersion.get())
            : workflowDefinitionService.getCurrentPublishedVersion(
                parent.getTenantId(), definitionUuid);
    String childContextJson = recordChildDefinitionVersion(parent, pinned.getVersion());
    WorkflowInstance child =
        new WorkflowInstance(
            parent.getTenantId(),
            pinned.getWorkflowId(),
            pinned.getVersion(),
            WorkflowState.CREATED,
            null,
            childContextJson,
            parent.getId(),
            node.getNodeId());
    child.applyProcessSla(
        ProcessSlaPolicy.of(
            pinned.getProcessSlaTargetSeconds(), pinned.getProcessSlaWarningOffsets()),
        Instant.now());
    instanceRepository.save(child);
    executionContextRepository.save(
        new ExecutionContext(parent.getTenantId(), child.getId(), childContextJson));
    child.transitionTo(WorkflowState.STARTED);
    port.log(child, null, null, "INSTANCE_STARTED", "Sub-process instance started.");
    port.publishAnalytics(child, "WORKFLOW_STARTED", null, 0L);
    nodeExecutor.executeStartNode(child);
  }

  /**
   * Pins the selected child definition version into the parent execution context so the parent
   * instance (and its API representation) shows exactly which child snapshot was started.
   */
  private String recordChildDefinitionVersion(WorkflowInstance parent, int version) {
    Map<String, Object> variables = readVariables(parent.getId());
    if (variables.isEmpty()
        && parent.getContextJson() != null
        && !parent.getContextJson().isBlank()) {
      try {
        variables.putAll(
            objectMapper.readValue(
                parent.getContextJson(), new TypeReference<Map<String, Object>>() {}));
      } catch (JsonProcessingException ignored) {
        // An unparseable initial context is left untouched; the child version is still recorded.
      }
    }
    variables.put("childDefinitionVersion", version);
    String contextJson;
    try {
      contextJson = objectMapper.writeValueAsString(variables);
    } catch (JsonProcessingException ex) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.INTERNAL_SERVER_ERROR,
          "Could not record the SUB_PROCESS definition version.");
    }
    Optional<ExecutionContext> stored =
        executionContextRepository.findByWorkflowInstanceId(parent.getId());
    stored.ifPresent(
        context -> {
          context.setVariablesJson(contextJson);
          executionContextRepository.save(context);
        });
    parent.updateContextJson(contextJson);
    return contextJson;
  }

  private Map<String, Object> readVariables(UUID instanceId) {
    return new LinkedHashMap<>(
        executionContextRepository
            .findByWorkflowInstanceId(instanceId)
            .map(
                context -> {
                  try {
                    return objectMapper.readValue(
                        context.getVariablesJson(), new TypeReference<Map<String, Object>>() {});
                  } catch (JsonProcessingException ex) {
                    return Map.<String, Object>of();
                  }
                })
            .orElse(Map.of()));
  }
}
