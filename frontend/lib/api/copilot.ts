import {
  csrfHeaders,
  buildApiError,
  authFetch,
  authPost,
  authDelete,
  authPostWithHeaders,
} from "./client";
import type {
  CopilotResponseDto,
  CopilotChatPayload,
  CopilotApprovalPayload,
  CopilotSessionDto,
  CopilotTurnDto,
  CopilotHitlDto,
  CopilotSessionThreadDto,
  CopilotSessionPageDto,
} from "./types";
export function copilotChat(
  payload: CopilotChatPayload,
  signal?: AbortSignal,
): Promise<CopilotResponseDto> {
  return authPostWithHeaders<CopilotResponseDto>(
    "/api/v1/copilot/chat",
    payload,
    idempotencyHeader(payload.idempotency_key),
    signal,
  );
}

function idempotencyHeader(key?: string): Record<string, string> | undefined {
  return key ? { "Idempotency-Key": key } : undefined;
}

export function copilotTasks(): Promise<CopilotResponseDto> {
  return authFetch<CopilotResponseDto>("/api/v1/copilot/tasks");
}

/**
 * Propose (confirm=false) or confirm (confirm=true) an approval task.
 *
 * The first call creates nothing and returns a proposal id/hash; the caller must echo both on the
 * confirmed second call. The UI never sends `confirm: true` without a proposal.
 */
export function copilotApprovalAssistance(
  payload: CopilotApprovalPayload,
  signal?: AbortSignal,
): Promise<CopilotResponseDto> {
  return authPostWithHeaders<CopilotResponseDto>(
    "/api/v1/copilot/approvals",
    payload,
    idempotencyHeader(payload.idempotency_key),
    signal,
  );
}

export function copilotTaskDecision(
  taskId: string,
  decision: "approve" | "reject" | "complete",
  options: {
    comment?: string | undefined;
    confirm?: boolean;
    proposalId?: string | undefined;
    proposalHash?: string | undefined;
    idempotencyKey?: string | undefined;
    locale?: string | undefined;
  } = {},
): Promise<CopilotResponseDto> {
  return authPostWithHeaders<CopilotResponseDto>(
    `/api/v1/copilot/tasks/${encodeURIComponent(taskId)}/complete`,
    {
      decision,
      comment: options.comment,
      confirm_high_risk: options.confirm ?? false,
      proposal_id: options.proposalId,
      proposal_hash: options.proposalHash,
      ...(options.locale ? { locale: options.locale } : {}),
    },
    idempotencyHeader(options.idempotencyKey),
  );
}

export function copilotKnowledgeSearch(
  query: string,
  locale?: string,
): Promise<CopilotResponseDto> {
  return authPost<CopilotResponseDto>("/api/v1/copilot/knowledge/search", {
    query,
    limit: 10,
    ...(locale ? { locale } : {}),
  });
}

/* ------------------------------------------------------- phase 8 admin */

/** Lists the persisted Copilot conversations, newest first (issue #373). */
export function listCopilotSessions(page = 0, size = 20): Promise<CopilotSessionPageDto> {
  return authFetch<CopilotSessionPageDto>(`/api/v1/copilot/sessions?page=${page}&size=${size}`);
}

export function fetchCopilotSession(id: string): Promise<CopilotSessionThreadDto> {
  return authFetch<CopilotSessionThreadDto>(`/api/v1/copilot/sessions/${encodeURIComponent(id)}`);
}

export function createCopilotSession(title: string): Promise<CopilotSessionDto> {
  return authPost<CopilotSessionDto>("/api/v1/copilot/sessions", { title });
}

export function appendCopilotTurn(
  sessionId: string,
  payload: {
    role: "user" | "assistant";
    content: string;
    toolCallsJson?: string | undefined;
    citationsJson?: string | undefined;
    budgetJson?: string | undefined;
    approvalJson?: string | undefined;
  },
  idempotencyKey?: string,
): Promise<CopilotTurnDto> {
  return authPostWithHeaders<CopilotTurnDto>(
    `/api/v1/copilot/sessions/${encodeURIComponent(sessionId)}/turns`,
    payload,
    idempotencyKey ? { "Idempotency-Key": idempotencyKey } : undefined,
  );
}

export function openCopilotHitl(
  sessionId: string,
  payload: { turnId?: string; summary: string; proposalJson?: string },
): Promise<CopilotHitlDto> {
  return authPost<CopilotHitlDto>(
    `/api/v1/copilot/sessions/${encodeURIComponent(sessionId)}/hitl`,
    payload,
  );
}

export function decideCopilotHitl(
  sessionId: string,
  hitlId: string,
  decision: "APPROVED" | "REJECTED",
): Promise<CopilotHitlDto> {
  return authPost<CopilotHitlDto>(
    `/api/v1/copilot/sessions/${encodeURIComponent(sessionId)}/hitl/${encodeURIComponent(hitlId)}/decision`,
    { decision },
  );
}

export function exportCopilotSession(sessionId: string): Promise<unknown> {
  return authFetch<unknown>(`/api/v1/copilot/sessions/${encodeURIComponent(sessionId)}/export`);
}

export function archiveCopilotSession(sessionId: string): Promise<void> {
  return authDelete<void>(`/api/v1/copilot/sessions/${encodeURIComponent(sessionId)}`);
}

/**
 * Opens the streamed Copilot answer (issue #374). The body is a versioned SSE stream; the caller
 * reads it with {@link readCopilotStream} and falls back to {@link copilotChat} when this throws.
 */
export async function openCopilotStream(
  payload: CopilotChatPayload,
  signal?: AbortSignal,
): Promise<ReadableStream<Uint8Array>> {
  const response = await fetch("/api/v1/copilot/chat/stream", {
    method: "POST",
    credentials: "include",
    headers: {
      "Content-Type": "application/json",
      Accept: "text/event-stream",
      ...(await csrfHeaders()),
    },
    body: JSON.stringify(payload),
    signal: signal ?? null,
  });
  if (!response.ok || !response.body) {
    throw await buildApiError(response, "The Copilot stream could not be started.");
  }
  return response.body;
}
