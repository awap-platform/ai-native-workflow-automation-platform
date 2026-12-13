"use client";

import { useMutation } from "@tanstack/react-query";

import { copilotTaskDecision, type CopilotResponseDto } from "../api";
import { approvalProposalOf } from "../copilot";
import { queryKeys } from "../queryKeys";

/**
 * Submits one task decision through the Copilot (approve / reject / complete).
 *
 * The action is high-risk, so it is never sent with the confirmation flag alone (issue 536): the
 * first call previews the exact payload, the server issues a proposal bound to it, and only the
 * second call — carrying that proposal id and hash — can execute. Nothing is submitted when the
 * preview returns no proposal; the caller sees the preview so a human can confirm it.
 */
export function useCopilotTaskDecision() {
  return useMutation<
    CopilotResponseDto,
    Error,
    { taskId: string; decision: "approve" | "reject" | "complete"; comment?: string }
  >({
    mutationKey: queryKeys.copilot.decision(),
    mutationFn: async ({ taskId, decision, comment }) => {
      const preview = await copilotTaskDecision(taskId, decision, { comment });
      const proposal = approvalProposalOf(preview);
      if (!proposal) {
        return preview;
      }
      return copilotTaskDecision(taskId, decision, {
        comment,
        confirm: true,
        proposalId: proposal.proposalId,
        proposalHash: proposal.proposalHash,
      });
    },
  });
}
