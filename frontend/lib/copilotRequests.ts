import type { CopilotApprovalPayload, CopilotChatPayload } from "./api";

/**
 * Copilot request bodies, built in one place (issue 543).
 *
 * Two invariants live here rather than in each screen:
 *
 * - every request carries the active UI locale, so a job or an answer cannot come back in a
 *   different language than the one the user is reading; the *resolved* locale is sent (`en`/`tr`),
 *   never `auto`, because the server has no browser preference to resolve;
 * - optional draft fields are omitted instead of sent as `undefined`, which keeps the proposal
 *   payload hash stable across a preview and its confirmation (issue 536).
 */

export interface ChatRequestInput {
  message: string;
  idempotencyKey: string;
  locale?: string | undefined;
}

export function chatRequest(input: ChatRequestInput): CopilotChatPayload {
  return {
    message: input.message,
    idempotency_key: input.idempotencyKey,
    confirm_high_risk: false,
    ...(input.locale ? { locale: input.locale } : {}),
  };
}

export interface ApprovalRequestInput {
  workflowInstanceId: string;
  title: string;
  idempotencyKey: string;
  locale?: string | undefined;
  description?: string | undefined;
  assigneeId?: string | undefined;
}

export function approvalRequest(input: ApprovalRequestInput): CopilotApprovalPayload {
  const description = input.description?.trim();
  const assigneeId = input.assigneeId?.trim();
  return {
    workflow_instance_id: input.workflowInstanceId.trim(),
    title: input.title.trim(),
    confirm: false,
    idempotency_key: input.idempotencyKey,
    ...(description ? { description } : {}),
    ...(assigneeId ? { assignee_id: assigneeId } : {}),
    ...(input.locale ? { locale: input.locale } : {}),
  };
}
