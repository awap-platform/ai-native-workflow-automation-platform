"use client";

import { useMutation } from "@tanstack/react-query";

import { copilotTaskDecision, type CopilotResponseDto } from "../api";
import { approvalProposalOf } from "../copilot";
import { queryKeys } from "../queryKeys";
import { useI18n } from "../locale";

/**
 * Submits one task decision through the Copilot (approve / reject / complete).
 *
 * The action is high-risk, so it is never sent with the confirmation flag alone (issue 536): the
 * first call previews the exact payload, the server issues a proposal bound to it, and only the
 * second call — carrying that proposal id and hash — can execute. Nothing is submitted when the
 * preview returns no proposal; the caller sees the preview so a human can confirm it.
 */
export function useCopilotTaskDecision() {
  // The decision is answered in the user's language; the preview and the confirmation must agree
  // on the payload, so both calls carry the same locale (issue 543).
  const { locale } = useI18n();
  return useMutation<
    CopilotResponseDto,
    Error,
    { taskId: string; decision: "approve" | "reject" | "complete"; comment?: string }
  >({
    mutationKey: queryKeys.copilot.decision(),
    mutationFn: async ({ taskId, decision, comment }) => {
      const preview = await copilotTaskDecision(taskId, decision, { comment, locale });
      const proposal = approvalProposalOf(preview);
      if (!proposal) {
        return preview;
      }
      return copilotTaskDecision(taskId, decision, {
        comment,
        locale,
        confirm: true,
        proposalId: proposal.proposalId,
        proposalHash: proposal.proposalHash,
      });
    },
  });
}
