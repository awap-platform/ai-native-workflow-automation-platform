// Public DTO types re-exported by the API layer.
//
// Every response type is derived from the generated OpenAPI document
// (`lib/generated/api.d.ts`). The thin `RequireDeep` wrapper preserves the
// fields the backend always emits (Java records serialise every component,
// including nulls) without duplicating the property names here: a rename or a
// type change in the spec flows straight into these aliases and the frontend
// typecheck fails at the call site.
import type { components, operations } from "../generated/api";

type Schemas = components["schemas"];

type Ok<
  K extends keyof operations,
  S extends keyof operations[K]["responses"],
> = operations[K]["responses"][S] extends {
  content: { "application/json": infer R };
}
  ? R
  : never;

type Body<K extends keyof operations> = operations[K] extends {
  requestBody?: { content: { "application/json": infer R } };
}
  ? R
  : never;

type DeepRequired<T> = T extends null | undefined
  ? T
  : T extends readonly (infer U)[]
    ? DeepRequired<U>[]
    : T extends object
      ? { [K in keyof T]-?: DeepRequired<T[K]> }
      : T;

type RequireDeep<T, K extends keyof T = keyof T> = Omit<T, K> & {
  [P in K]-?: DeepRequired<T[P]>;
};

type Optionalized<T> = { [K in keyof T]?: T[K] | undefined };

export type TaskDto = RequireDeep<
  Schemas["TaskResponse"],
  | "id"
  | "tenantId"
  | "workflowInstanceId"
  | "title"
  | "description"
  | "assigneeId"
  | "status"
  | "version"
  | "decisionComment"
>;

export type WorkflowDefinitionDto = RequireDeep<
  Schemas["WorkflowDefinitionResponse"],
  "id" | "tenantId" | "name" | "description" | "status" | "currentVersion"
>;

export type WorkflowInstanceDto = RequireDeep<
  Schemas["WorkflowInstanceResponse"],
  | "id"
  | "tenantId"
  | "workflowDefinitionId"
  | "workflowVersion"
  | "state"
  | "contextJson"
  | "idempotencyKey"
  | "createdAt"
>;

export type ExecutionLogDto = DeepRequired<Schemas["ExecutionLogResponse"]>;
export type SagaStepDto = DeepRequired<Schemas["SagaStepResponse"]>;
export type SagaDto = DeepRequired<Schemas["SagaResponse"]>;
export type ReplayReportDto = DeepRequired<Schemas["ReplayReport"]>;

export type FormDefinitionDto = DeepRequired<Schemas["FormDefinitionResponse"]>;
export type FormDefinitionDetailDto = DeepRequired<Schemas["FormDefinitionResponse"]>;

export type HealthDto = DeepRequired<Ok<"healthCheck", 200>>;

export type CreateWorkflowPayload = RequireDeep<
  Body<"createWorkflowDefinition">,
  "name" | "definitionJson"
>;
export type UpdateWorkflowPayload = RequireDeep<
  Body<"updateWorkflowDefinitionDraft">,
  "name" | "definitionJson" | "expectedUpdatedAt"
>;

export type CompanyDto = RequireDeep<Schemas["CompanyResponse"], "id" | "name">;

export type TenantMembershipDto = DeepRequired<Schemas["TenantMembershipResponse"]>;
export type TenantDto = DeepRequired<Schemas["TenantResponse"]>;

/** `POST /api/v1/tenants` answers 202 with a pending signup (issue #424). */
export type TenantSignupDto = DeepRequired<Schemas["TenantSignupResponse"]>;
export type RegisterTenantPayload = DeepRequired<Body<"createTenant">>;
export type TokenDto = DeepRequired<Schemas["TokenResponse"]>;
export type CurrentUserDto = DeepRequired<Schemas["UserResponse"]>;
export type InvitationTenantDto = DeepRequired<Ok<"acceptTenantInvitation", 200>>;
export type AcceptInvitationPayload = Body<"acceptTenantInvitation">;
export type InvitationDto = DeepRequired<Schemas["InvitationResponse"]>;

export type WorkflowVersionDto = RequireDeep<
  Schemas["WorkflowVersionResponse"],
  "version" | "definitionJson" | "status" | "archived" | "current" | "createdAt"
>;
export type BpmnImportResultDto = DeepRequired<Schemas["BpmnImportResponse"]>;
export type BpmnExportResultDto = DeepRequired<Schemas["BpmnExportResponse"]>;
export type ExpressionFieldErrorDto = DeepRequired<Schemas["ExpressionFieldError"]>;
export type ExpressionValidationDto = DeepRequired<Schemas["ExpressionValidationResponse"]>;

export type TaskCommentDto = DeepRequired<Schemas["TaskComment"]>;
export type TaskAttachmentDto = DeepRequired<Schemas["TaskAttachment"]>;
export type TaskActivityDto = DeepRequired<Schemas["TaskActivityEntry"]>;

export type InstanceAction = "retry" | "pause" | "resume" | "cancel" | "fail" | "recover";

export type TaskActionKind = "approve" | "reject" | "complete" | "claim" | "assign" | "escalate";

export interface TaskActionInput {
  id: string;
  action: TaskActionKind;
  comment?: string;
  assigneeId?: string;
}

type OrgTree = DeepRequired<Ok<"organizationTree", 200>[number]>;
export type CompanyTreeDto = OrgTree;
export type DepartmentTreeDto = OrgTree["departments"][number];
export type TeamTreeDto = DepartmentTreeDto["teams"][number];
export type OrgUserDto = TeamTreeDto["users"][number];

export type FormSchemaVersionDto = DeepRequired<Schemas["FormSchemaVersionResponse"]>;
export type SubmitFormPayload = Body<"submitForm">;
export type FormSubmissionFileDto = DeepRequired<Schemas["FormSubmissionFileResponse"]>;
export type FormSubmissionDto = RequireDeep<
  Schemas["FormSubmissionResponse"],
  "id" | "formId" | "workflowInstanceId" | "dataJson" | "submittedBy" | "createdAt" | "files"
>;

export type AnalyticsAggregateDto = DeepRequired<Schemas["AnalyticsAggregateResponse"]>;
export type AnalyticsPercentileSetDto = DeepRequired<Schemas["AnalyticsPercentileSet"]>;
export type AnalyticsBottleneckDto = DeepRequired<Schemas["AnalyticsBottleneck"]>;
export type AnalyticsGroupSummaryDto = DeepRequired<Schemas["AnalyticsGroupSummary"]>;
export type AnalyticsDashboardDto = DeepRequired<Ok<"getAnalyticsDashboard", 200>>;
export type AnalyticsTimeBucketDto = AnalyticsDashboardDto["timeBuckets"][number];
export type AnalyticsDashboardParams = Optionalized<
  NonNullable<operations["getAnalyticsDashboard"]["parameters"]["query"]>
>;

export type DocumentVersionDto = DeepRequired<Schemas["DocumentVersionResponse"]>;
export type CreateDocumentResponseDto = DeepRequired<Schemas["CreateDocumentResponse"]>;
export type MultipartPartUrlDto = DeepRequired<Schemas["MultipartPartUrl"]>;
export type MultipartInitiatedDto = RequireDeep<
  Schemas["MultipartUpload"],
  "uploadId" | "fileId" | "partSize" | "partCount" | "expiresAt" | "parts"
>;
export type MultipartUploadStatusDto = RequireDeep<
  Schemas["MultipartUpload"],
  "uploadId" | "status" | "partSize" | "partCount" | "acknowledgedParts" | "size" | "expiresAt"
>;
export type MultipartCompletedDto = DeepRequired<Schemas["MultipartCompleted"]>;
export type ScanRetryResponseDto = DeepRequired<Schemas["ScanRetryResponse"]>;

export type NotificationTemplateDto = DeepRequired<Schemas["NotificationTemplateResponse"]>;
export type CreateNotificationTemplatePayload = DeepRequired<Body<"createNotificationTemplate">>;
export type UpdateNotificationTemplatePayload = DeepRequired<Body<"updateNotificationTemplate">>;
export type NotificationTemplatePreviewDto = DeepRequired<
  Schemas["NotificationTemplatePreviewResponse"]
>;
export type NotificationDeliveryDto = RequireDeep<
  Schemas["NotificationDeliveryResponse"],
  | "id"
  | "channel"
  | "recipient"
  | "templateKey"
  | "status"
  | "attempts"
  | "lastError"
  | "createdAt"
  | "read"
  | "readAt"
>;
export type UnreadNotificationCountDto = DeepRequired<Schemas["UnreadNotificationCountResponse"]>;
export type NotificationSuppressionDto = DeepRequired<Schemas["NotificationSuppressionResponse"]>;

export type CopilotToolCallDto = DeepRequired<Schemas["CopilotResponse"]["tool_calls"][number]>;
export type CopilotCitationDto = DeepRequired<
  NonNullable<Schemas["CopilotResponse"]["citations"]>[number]
>;
export type CopilotBudgetDto = DeepRequired<NonNullable<Schemas["CopilotResponse"]["budget"]>>;
export type CopilotWarningDto = DeepRequired<
  NonNullable<Schemas["CopilotResponse"]["warnings"]>[number]
>;
export type CopilotGuardrailDto = DeepRequired<
  NonNullable<Schemas["CopilotResponse"]["guardrail"]>
>;
export type CopilotAuditDto = DeepRequired<NonNullable<Schemas["CopilotResponse"]["audit"]>>;
export type CopilotResponseDto = RequireDeep<
  Schemas["CopilotResponse"],
  | "answer"
  | "action"
  | "confidence"
  | "requires_human_approval"
  | "tool_calls"
  | "data"
  | "model"
  | "model_tier"
  | "prompt_version"
  | "correlation_id"
  | "idempotency_key"
>;
export type CopilotChatPayload = Body<"copilotChat">;
export type CopilotApprovalPayload = Body<"copilotApprovalAssistance">;

export type CopilotSessionDto = DeepRequired<Schemas["CopilotSession"]>;
export type CopilotTurnDto = DeepRequired<Schemas["CopilotTurn"]>;
export type CopilotHitlDto = DeepRequired<Schemas["CopilotHitl"]>;
export type CopilotSessionThreadDto = DeepRequired<Schemas["CopilotSessionThread"]>;
export type CopilotSessionPageDto = DeepRequired<Ok<"listCopilotSessions", 200>>;

type AdminIdentity = DeepRequired<Ok<"getAdminIdentity", 200>>;
export type AdminUserDto = AdminIdentity["users"][number];
export type AdminGroupDto = AdminIdentity["groups"][number];
export type AdminRoleDto = AdminIdentity["roles"][number];
export type AdminPermissionDto = AdminIdentity["permissions"][number];
export type AdminInvitationDto = AdminIdentity["invitations"][number];
export type AdminIdentityDto = AdminIdentity;
export type AdminOperateDto = DeepRequired<Ok<"getAdminOperate", 200>>;
export type AdminAuditPageDto = DeepRequired<Ok<"getAdminAudit", 200>>;
export type AdminAuditEntryDto = AdminAuditPageDto["items"][number];
export type AdminDlqDeliveryDto = DeepRequired<Ok<"getAdminDlq", 200>[number]>;
export type AdminDlqRetryDto = DeepRequired<Ok<"retryAdminDlq", 200>>;
export type SsoProviderDto = DeepRequired<Schemas["SsoProviderResponse"]>;
export type SsoProviderInput = Schemas["SsoProviderRequest"];
export type IncidentSummaryDto = DeepRequired<Schemas["IncidentSummary"]>;
export type IncidentDetailDto = DeepRequired<Schemas["IncidentDetail"]>;
export type IncidentEventDto = DeepRequired<Schemas["IncidentEvent"]>;
export type IncidentRequestPayload = Body<"createIncident">;
export type IncidentNotePayload = Body<"appendIncidentNote">;
export type AdminInvitationCreatedDto = DeepRequired<Ok<"createAdminInvitation", 201>>;
export type BreakGlassLogDto = DeepRequired<Ok<"getAdminBreakGlass", 200>>;
export type UsageMetricDto = DeepRequired<Schemas["UsageMetricUsage"]>;
export type TenantUsageDto = DeepRequired<Schemas["UsageResponse"]>;

export type AnalyticsEventTotalDto = DeepRequired<
  Ok<"getAnalyticsOverview", 200>
>["eventTotals"][number];
export type AnalyticsOverviewDto = DeepRequired<Ok<"getAnalyticsOverview", 200>>;
export type AnalyticsDrilldownDto = DeepRequired<Ok<"getAnalyticsDrilldown", 200>>;
export type AnalyticsDrilldownRowDto = AnalyticsDrilldownDto["rows"][number];
export type AnalyticsDrilldownParams = Optionalized<
  NonNullable<operations["getAnalyticsDrilldown"]["parameters"]["query"]>
>;
