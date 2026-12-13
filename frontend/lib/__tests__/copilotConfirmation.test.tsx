import { renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { ReactNode } from "react";

import * as api from "../api";
import type { CopilotResponseDto } from "../api";
import type { ApprovalProposal } from "../copilot";
import {
  EXPIRED_PROPOSAL_MESSAGE,
  approvalConfirmationRequest,
  chatConfirmationRequest,
} from "../copilotConfirmation";
import { useCopilotTaskDecision } from "../hooks/useCopilotTaskDecision";

jest.mock("../api", () => ({
  copilotTaskDecision: jest.fn(),
}));

const decide = api.copilotTaskDecision as jest.MockedFunction<typeof api.copilotTaskDecision>;

const proposal: ApprovalProposal = {
  proposalId: "proposal-9",
  proposalHash: "d".repeat(64),
  workflowInstanceId: null,
  proposedAction: "complete_task",
  expiresAt: 1_900_000_000,
};

function previewResponse(withProposal = true): CopilotResponseDto {
  return {
    answer: "Confirm the decision.",
    action: "complete_task",
    confidence: 0.8,
    requires_human_approval: true,
    tool_calls: [],
    data: withProposal
      ? {
          taskId: "task-1",
          decision: "approve",
          proposedAction: "complete_task",
          proposalId: proposal.proposalId,
          proposalHash: proposal.proposalHash,
          expiresAt: proposal.expiresAt,
        }
      : { taskId: "task-1", decision: "approve" },
    prompt_key: "task_assistant",
    prompt_version: "v1",
    prompt_hash: "a".repeat(64),
    correlation_id: "corr-9",
  } as unknown as CopilotResponseDto;
}

describe("chatConfirmationRequest", () => {
  it("echoes the proposal and keeps the preview idempotency key", () => {
    const request = { message: "start it", idempotency_key: "preview-key" };

    const payload = chatConfirmationRequest(request, proposal, "preview-key");

    expect(payload).toEqual({
      message: "start it",
      idempotency_key: "preview-key",
      confirm_high_risk: true,
      proposal_id: "proposal-9",
      proposal_hash: "d".repeat(64),
    });
  });

  it("returns null without a proposal so no flag-only request can be built", () => {
    expect(chatConfirmationRequest({ message: "start it" }, null, "key")).toBeNull();
    expect(chatConfirmationRequest(undefined, proposal, "key")).toBeNull();
  });
});

describe("approvalConfirmationRequest", () => {
  it("sets confirm and the proposal binding", () => {
    const payload = approvalConfirmationRequest(
      { workflow_instance_id: "inst-1", title: "Approve leave", confirm: false },
      proposal,
      "approval-key",
    );

    expect(payload).toEqual({
      workflow_instance_id: "inst-1",
      title: "Approve leave",
      confirm: true,
      proposal_id: "proposal-9",
      proposal_hash: "d".repeat(64),
      idempotency_key: "approval-key",
    });
  });

  it("returns null without a proposal", () => {
    expect(
      approvalConfirmationRequest({ workflow_instance_id: "inst-1", title: "x" }, null, "key"),
    ).toBeNull();
  });
});

describe("useCopilotTaskDecision", () => {
  function wrapper({ children }: { children: ReactNode }) {
    const client = new QueryClient({ defaultOptions: { mutations: { retry: false } } });
    return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  }

  beforeEach(() => {
    decide.mockReset();
  });

  it("previews, then confirms with the server-issued proposal", async () => {
    decide
      .mockResolvedValueOnce(previewResponse())
      .mockResolvedValueOnce(previewResponse() as CopilotResponseDto);

    const { result } = renderHook(() => useCopilotTaskDecision(), { wrapper });

    await result.current.mutateAsync({ taskId: "task-1", decision: "approve", comment: "ok" });

    await waitFor(() => expect(decide).toHaveBeenCalledTimes(2));
    // The decision carries the active locale so the preview and the confirmation agree (issue 543).
    expect(decide.mock.calls[0]![2]).toEqual({ comment: "ok", locale: "en" });
    expect(decide.mock.calls[1]![2]).toEqual({
      comment: "ok",
      locale: "en",
      confirm: true,
      proposalId: "proposal-9",
      proposalHash: "d".repeat(64),
    });
  });

  it("never sends a confirmation when the preview issues no proposal", async () => {
    decide.mockResolvedValueOnce(previewResponse(false));

    const { result } = renderHook(() => useCopilotTaskDecision(), { wrapper });

    const response = await result.current.mutateAsync({ taskId: "task-1", decision: "approve" });

    expect(decide).toHaveBeenCalledTimes(1);
    expect(response.requires_human_approval).toBe(true);
    expect(decide.mock.calls[0]![2]).toEqual({ comment: undefined, locale: "en" });
  });

  it("documents the expired-proposal copy the UI shows", () => {
    expect(EXPIRED_PROPOSAL_MESSAGE).toContain("expired");
    expect(EXPIRED_PROPOSAL_MESSAGE).toContain("nothing was executed");
  });
});
