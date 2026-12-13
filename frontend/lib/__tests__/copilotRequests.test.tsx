import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, renderHook } from "@testing-library/react";
import type { ReactNode } from "react";

import * as api from "../api";
import { approvalRequest, chatRequest } from "../copilotRequests";
import { useCopilotApproval, useCopilotChat, useCopilotKnowledgeSearch } from "../hooks/useCopilotMutations";
import { LocaleProvider } from "../locale";

jest.mock("../api", () => ({
  copilotChat: jest.fn(),
  copilotApprovalAssistance: jest.fn(),
  copilotKnowledgeSearch: jest.fn(),
}));

const chat = api.copilotChat as jest.MockedFunction<typeof api.copilotChat>;
const approval = api.copilotApprovalAssistance as jest.MockedFunction<
  typeof api.copilotApprovalAssistance
>;
const knowledge = api.copilotKnowledgeSearch as jest.MockedFunction<
  typeof api.copilotKnowledgeSearch
>;

function turkish({ children }: { children: ReactNode }) {
  const client = new QueryClient({ defaultOptions: { mutations: { retry: false } } });
  return (
    <QueryClientProvider client={client}>
      <LocaleProvider initialLocale="tr">{children}</LocaleProvider>
    </QueryClientProvider>
  );
}

beforeEach(() => {
  chat.mockReset().mockResolvedValue({} as never);
  approval.mockReset().mockResolvedValue({} as never);
  knowledge.mockReset().mockResolvedValue({} as never);
});

describe("copilot request builders", () => {
  it("attaches the active locale to the chat payload", () => {
    expect(chatRequest({ message: "hello", idempotencyKey: "idem-1", locale: "tr" })).toEqual({
      message: "hello",
      idempotency_key: "idem-1",
      confirm_high_risk: false,
      locale: "tr",
    });
  });

  it("omits the locale instead of sending an empty value", () => {
    const payload = chatRequest({ message: "hello", idempotencyKey: "idem-1" });

    expect(payload).toEqual({
      message: "hello",
      idempotency_key: "idem-1",
      confirm_high_risk: false,
    });
    expect("locale" in payload).toBe(false);
  });

  it("trims the approval draft and keeps the optional fields out when blank", () => {
    const payload = approvalRequest({
      workflowInstanceId: " 11111111-1111-1111-1111-111111111111 ",
      title: "  Approve leave ",
      idempotencyKey: "idem-2",
      description: "   ",
      assigneeId: "",
      locale: "tr",
    });

    expect(payload).toEqual({
      workflow_instance_id: "11111111-1111-1111-1111-111111111111",
      title: "Approve leave",
      confirm: false,
      idempotency_key: "idem-2",
      locale: "tr",
    });
  });

  it("never sets confirm on the first call", () => {
    const payload = approvalRequest({
      workflowInstanceId: "wf-1",
      title: "Approve",
      idempotencyKey: "idem-3",
      description: "Reasonable",
      assigneeId: "user-1",
      locale: "en",
    });

    expect(payload.confirm).toBe(false);
    expect(payload.description).toBe("Reasonable");
    expect(payload.assignee_id).toBe("user-1");
  });
});

describe("copilot mutation hooks", () => {
  it("sends the provider locale with every chat request", async () => {
    const { result } = renderHook(() => useCopilotChat(), { wrapper: turkish });

    await act(async () => {
      await result.current.mutateAsync({ message: "selam", idempotency_key: "idem-4" });
    });

    expect(chat).toHaveBeenCalledWith({ message: "selam", idempotency_key: "idem-4", locale: "tr" });
  });

  it("does not overwrite a locale the caller set explicitly", async () => {
    const { result } = renderHook(() => useCopilotChat(), { wrapper: turkish });

    await act(async () => {
      await result.current.mutateAsync({
        message: "hello",
        idempotency_key: "idem-5",
        locale: "en",
      });
    });

    expect(chat).toHaveBeenCalledWith({ message: "hello", idempotency_key: "idem-5", locale: "en" });
  });

  it("sends the provider locale with approvals and knowledge searches", async () => {
    const approvals = renderHook(() => useCopilotApproval(), { wrapper: turkish });
    const search = renderHook(() => useCopilotKnowledgeSearch(), { wrapper: turkish });

    await act(async () => {
      await approvals.result.current.mutateAsync({
        workflow_instance_id: "wf-1",
        title: "Approve",
        confirm: false,
      });
      await search.result.current.mutateAsync("leave policy");
    });

    expect(approval).toHaveBeenCalledWith({
      workflow_instance_id: "wf-1",
      title: "Approve",
      confirm: false,
      locale: "tr",
    });
    expect(knowledge).toHaveBeenCalledWith("leave policy", "tr");
  });
});
