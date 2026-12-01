import { authFetch, authPost, authPatch } from "./client";
import type {
  InstanceAction,
  WorkflowDefinitionDto,
  WorkflowInstanceDto,
  ExecutionLogDto,
  SagaDto,
  ReplayReportDto,
  CreateWorkflowPayload,
  UpdateWorkflowPayload,
  WorkflowVersionDto,
  BpmnImportResultDto,
  BpmnExportResultDto,
  ExpressionValidationDto,
} from "./types";
export function listWorkflowDefinitions(): Promise<WorkflowDefinitionDto[]> {
  return authFetch<WorkflowDefinitionDto[]>("/api/v1/workflow-definitions");
}

export function listWorkflowInstances(): Promise<WorkflowInstanceDto[]> {
  return authFetch<WorkflowInstanceDto[]>("/api/v1/workflow-instances");
}

export function fetchWorkflowInstance(id: string): Promise<WorkflowInstanceDto> {
  return authFetch<WorkflowInstanceDto>(`/api/v1/workflow-instances/${id}`);
}

export function fetchInstanceLogs(id: string): Promise<ExecutionLogDto[]> {
  return authFetch<ExecutionLogDto[]>(`/api/v1/workflow-instances/${id}/logs`);
}

export function fetchInstanceSaga(id: string): Promise<SagaDto> {
  return authFetch<SagaDto>(`/api/v1/workflow-instances/${id}/saga`);
}

/** Operator action on one instance; the response is the authoritative new state. */
export function runInstanceAction(
  id: string,
  action: InstanceAction,
): Promise<WorkflowInstanceDto> {
  return authPost<WorkflowInstanceDto>(`/api/v1/workflow-instances/${id}/${action}`, undefined);
}

/** Deterministic replay projection; writes only the audit row. */
export function replayDryRun(id: string): Promise<ReplayReportDto> {
  return authPost<ReplayReportDto>(
    `/api/v1/workflow-instances/${id}/replay?dryRun=true`,
    undefined,
  );
}

/** Applies the reference replay after a matching projection. */
export function replayInstance(id: string): Promise<WorkflowInstanceDto> {
  return authPost<WorkflowInstanceDto>(`/api/v1/workflow-instances/${id}/replay`, undefined);
}

export function compensateSaga(id: string): Promise<SagaDto> {
  return authPost<SagaDto>(`/api/v1/workflow-instances/${id}/saga/compensate`, undefined);
}

export function retrySagaStep(id: string, stepId: string): Promise<SagaDto> {
  return authPost<SagaDto>(
    `/api/v1/workflow-instances/${id}/saga/steps/${stepId}/retry`,
    undefined,
  );
}

export function createWorkflowDefinition(
  payload: CreateWorkflowPayload,
): Promise<WorkflowDefinitionDto> {
  return authPost<WorkflowDefinitionDto>("/api/v1/workflow-definitions", payload);
}

/** Updates an existing draft in place; a stale expectedUpdatedAt returns 409. */
export function updateWorkflowDefinition(
  id: string,
  payload: UpdateWorkflowPayload,
): Promise<WorkflowDefinitionDto> {
  return authPatch<WorkflowDefinitionDto>(
    `/api/v1/workflow-definitions/${encodeURIComponent(id)}`,
    payload,
  );
}

export function fetchWorkflowDefinition(id: string): Promise<WorkflowDefinitionDto> {
  return authFetch<WorkflowDefinitionDto>(`/api/v1/workflow-definitions/${id}`);
}

export function fetchWorkflowVersions(id: string): Promise<WorkflowVersionDto[]> {
  return authFetch<WorkflowVersionDto[]>(`/api/v1/workflow-definitions/${id}/versions`);
}

/** Publishes the latest draft version; a 409 means another tab published first. */
export function publishWorkflowDefinition(id: string): Promise<WorkflowDefinitionDto> {
  return authPost<WorkflowDefinitionDto>(`/api/v1/workflow-definitions/${id}/publish`, undefined);
}

export function rollbackWorkflowDefinition(
  id: string,
  version: number,
): Promise<WorkflowDefinitionDto> {
  return authPost<WorkflowDefinitionDto>(
    `/api/v1/workflow-definitions/${id}/rollback/${version}`,
    undefined,
  );
}

export function archiveWorkflowVersion(id: string, version: number): Promise<void> {
  return authPost<void>(
    `/api/v1/workflow-definitions/${id}/versions/${version}/archive`,
    undefined,
  );
}

/** Converts BPMN XML to a definition; the backend rejects XXE, invalid XML and oversized input. */
export function importWorkflowBpmn(bpmnXml: string): Promise<BpmnImportResultDto> {
  return authPost<BpmnImportResultDto>("/api/v1/workflow-definitions/bpmn/import", { bpmnXml });
}

export function exportWorkflowBpmn(definitionJson: string): Promise<BpmnExportResultDto> {
  return authPost<BpmnExportResultDto>("/api/v1/workflow-definitions/bpmn/export", {
    definitionJson,
  });
}

/**
 * Dry-runs an edge or node condition. A blank expression is valid and means the transition is
 * unconditional; field-level errors are returned for inline rendering in the designer.
 */
export function validateWorkflowExpression(expression: string): Promise<ExpressionValidationDto> {
  return authPost<ExpressionValidationDto>("/api/v1/workflow-definitions/validate-expression", {
    expression,
  });
}

export function startWorkflowInstance(
  workflowDefinitionId: string,
  contextJson = "{}",
  idempotencyKey?: string,
): Promise<WorkflowInstanceDto> {
  return authPost<WorkflowInstanceDto>("/api/v1/workflow-instances", {
    workflowDefinitionId,
    contextJson,
    ...(idempotencyKey ? { idempotencyKey } : {}),
  });
}
