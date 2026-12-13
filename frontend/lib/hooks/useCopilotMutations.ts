"use client";

import { useMutation } from "@tanstack/react-query";

import {
  copilotApprovalAssistance,
  copilotChat,
  copilotKnowledgeSearch,
  type CopilotApprovalPayload,
  type CopilotChatPayload,
  type CopilotResponseDto,
} from "../api";
import { queryKeys } from "../queryKeys";
import { useI18n } from "../locale";

/**
 * Thin mutation wrappers for the Copilot endpoints (issue 543).
 *
 * They exist so the active locale is attached in one place: a screen that builds a payload without
 * a locale still gets the user's language, and a screen cannot send "auto", which the server has no
 * browser preference to resolve.
 */

export function useCopilotChat() {
  const { locale } = useI18n();
  return useMutation<CopilotResponseDto, Error, CopilotChatPayload>({
    mutationKey: queryKeys.copilot.chat(),
    mutationFn: (payload) => copilotChat({ ...payload, locale: payload.locale ?? locale }),
  });
}

export function useCopilotApproval() {
  const { locale } = useI18n();
  return useMutation<CopilotResponseDto, Error, CopilotApprovalPayload>({
    mutationKey: queryKeys.copilot.approval(),
    mutationFn: (payload) =>
      copilotApprovalAssistance({ ...payload, locale: payload.locale ?? locale }),
  });
}

export function useCopilotKnowledgeSearch() {
  const { locale } = useI18n();
  return useMutation<CopilotResponseDto, Error, string>({
    mutationKey: queryKeys.copilot.knowledge(),
    mutationFn: (query) => copilotKnowledgeSearch(query, locale),
  });
}
