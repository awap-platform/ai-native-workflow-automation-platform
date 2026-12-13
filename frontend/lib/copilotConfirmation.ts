import type { CopilotApprovalPayload, CopilotChatPayload } from "./api";
import type { ApprovalProposal } from "./copilot";

/**
 * Confirmation payloads for the two-step HITL contract (issue 536).
 *
 * A high-risk action executes only when the confirmation carries the server-issued proposal whose
 * hash still matches the payload. These helpers are the single place that builds such a payload, so
 * no screen can accidentally confirm with the flag alone or forget the idempotency key.
 */

export const EXPIRED_PROPOSAL_MESSAGE =
  "This confirmation has expired. Send the request again so the Copilot can prepare a fresh proposal; nothing was executed.";

/** The confirmed chat request, or `null` when there is no proposal to bind it to. */
export function chatConfirmationRequest(
  request: CopilotChatPayload | undefined,
  proposal: ApprovalProposal | null | undefined,
  idempotencyKey: string,
): CopilotChatPayload | null {
  if (!request || !proposal) {
    return null;
  }
  return {
    ...request,
    confirm_high_risk: true,
    proposal_id: proposal.proposalId,
    proposal_hash: proposal.proposalHash,
    idempotency_key: idempotencyKey,
  };
}

/** The confirmed approval request, or `null` when there is no proposal to bind it to. */
export function approvalConfirmationRequest(
  request: CopilotApprovalPayload | undefined,
  proposal: ApprovalProposal | null | undefined,
  idempotencyKey: string,
): CopilotApprovalPayload | null {
  if (!request || !proposal) {
    return null;
  }
  return {
    ...request,
    confirm: true,
    proposal_id: proposal.proposalId,
    proposal_hash: proposal.proposalHash,
    idempotency_key: idempotencyKey,
  };
}
