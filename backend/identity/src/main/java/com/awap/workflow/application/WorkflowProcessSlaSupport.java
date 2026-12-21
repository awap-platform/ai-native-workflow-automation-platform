package com.awap.workflow.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.workflow.domain.ProcessSlaPolicy;
import com.awap.workflow.domain.WorkflowDefinition;
import com.awap.workflow.domain.WorkflowVersion;
import com.awap.workflow.infrastructure.WorkflowVersionRepository;
import com.awap.workflow.interfaces.dto.ProcessSlaDto;
import com.awap.workflow.interfaces.dto.WorkflowDefinitionResponse;
import com.awap.workflow.interfaces.dto.WorkflowMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * Process SLA plumbing shared by the definition lifecycle (issue 624): validating the optional
 * definition field, reading the snapshot from versions and folding it into the API response. Kept
 * out of {@link WorkflowDefinitionService} so that class stays inside its size budget.
 */
final class WorkflowProcessSlaSupport {

  private WorkflowProcessSlaSupport() {}

  /**
   * Returns the validated policy of a definition JSON, or {@code null} when the optional field is
   * absent. An invalid policy is rejected with the documented 400 validation error.
   */
  static ProcessSlaPolicy requireValid(JsonNode root) {
    JsonNode node = root.get(ProcessSlaPolicy.FIELD);
    if (node == null || node.isNull()) {
      return null;
    }
    String error = ProcessSlaPolicy.validate(node);
    if (error != null) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "The definition has an invalid processSla: " + error + ".");
    }
    return ProcessSlaPolicy.parse(node);
  }

  /** Policy snapshotted on one version row; {@code null} when the row has none. */
  static ProcessSlaPolicy of(WorkflowVersion version) {
    return ProcessSlaPolicy.of(
        version.getProcessSlaTargetSeconds(), version.getProcessSlaWarningOffsets());
  }

  /** Policy of the definition's latest version; {@code null} when none is set. */
  static ProcessSlaPolicy latestOf(
      WorkflowVersionRepository versionRepository, WorkflowDefinition definition) {
    return versionRepository
        .findTopByWorkflowIdOrderByVersionDesc(definition.getId())
        .map(WorkflowProcessSlaSupport::of)
        .orElse(null);
  }

  /** Policy of a specific version; empty when the version cannot be resolved. */
  static Optional<ProcessSlaPolicy> lookup(
      WorkflowVersionRepository repository, UUID tenantId, UUID definitionId, int version) {
    return repository
        .findByWorkflowIdAndVersionAndTenantId(definitionId, version, tenantId)
        .map(WorkflowProcessSlaSupport::of);
  }

  /**
   * Adds the process SLA to the mapped response. A mocked mapper in unit tests may return {@code
   * null}; the null propagates unchanged.
   */
  static WorkflowDefinitionResponse toResponse(
      WorkflowMapper mapper, WorkflowDefinition definition, ProcessSlaPolicy policy) {
    WorkflowDefinitionResponse base = mapper.toResponse(definition);
    if (base == null) {
      return null;
    }
    return new WorkflowDefinitionResponse(
        base.id(),
        base.tenantId(),
        base.name(),
        base.description(),
        base.status(),
        base.currentVersion(),
        base.createdAt(),
        base.updatedAt(),
        base.createdBy(),
        ProcessSlaDto.from(policy));
  }
}
