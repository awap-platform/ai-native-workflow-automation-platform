import { apiBase, activeTenantId, authDelete, authFetch, authPost, authPut, authPatch } from "./client";
import type {
  NotificationTemplateDto,
  CreateNotificationTemplatePayload,
  UpdateNotificationTemplatePayload,
  NotificationTemplatePreviewDto,
  NotificationDeliveryDto,
  UnreadNotificationCountDto,
  NotificationSuppressionDto,
} from "./types";
export function listNotificationTemplates(
  templateKey?: string,
): Promise<NotificationTemplateDto[]> {
  const query = templateKey ? `?templateKey=${encodeURIComponent(templateKey)}` : "";
  return authFetch<NotificationTemplateDto[]>(`/api/v1/notification-templates${query}`);
}

export function createNotificationTemplate(
  payload: CreateNotificationTemplatePayload,
): Promise<NotificationTemplateDto> {
  return authPost<NotificationTemplateDto>("/api/v1/notification-templates", payload);
}

export function updateNotificationTemplate(
  id: string,
  payload: UpdateNotificationTemplatePayload,
): Promise<NotificationTemplateDto> {
  return authPut<NotificationTemplateDto>(
    `/api/v1/notification-templates/${encodeURIComponent(id)}`,
    payload,
  );
}

export function archiveNotificationTemplate(id: string): Promise<NotificationTemplateDto> {
  return authPost<NotificationTemplateDto>(
    `/api/v1/notification-templates/${encodeURIComponent(id)}/archive`,
    {},
  );
}

export function activateNotificationTemplate(id: string): Promise<NotificationTemplateDto> {
  return authPost<NotificationTemplateDto>(
    `/api/v1/notification-templates/${encodeURIComponent(id)}/activate`,
    {},
  );
}

export function previewNotificationTemplate(payload: {
  templateKey?: string;
  locale?: string;
  subject?: string;
  body?: string;
  variablesJson?: string;
}): Promise<NotificationTemplatePreviewDto> {
  return authPost<NotificationTemplatePreviewDto>(
    "/api/v1/notification-templates/preview",
    payload,
  );
}

export function listNotifications(unreadOnly = false): Promise<NotificationDeliveryDto[]> {
  const query = unreadOnly ? "?unreadOnly=true" : "";
  return authFetch<NotificationDeliveryDto[]>(`/api/v1/notifications${query}`);
}

export function fetchUnreadNotificationCount(): Promise<UnreadNotificationCountDto> {
  return authFetch<UnreadNotificationCountDto>("/api/v1/notifications/unread-count");
}

/**
 * Chrome-only unread badge.
 *
 * A background badge must never refresh an expired token or redirect the user to
 * the login page. Unlike `fetchUnreadNotificationCount`, this helper returns
 * `null` for any failure and performs no auth side effects.
 */
export async function fetchUnreadNotificationCountSilent(): Promise<UnreadNotificationCountDto | null> {
  const headers: Record<string, string> = {};
  const tenant = activeTenantId();
  if (tenant) {
    headers["X-Tenant-Id"] = tenant;
  }
  try {
    const response = await fetch(`${apiBase()}/api/v1/notifications/unread-count`, {
      headers,
      credentials: "include",
    });
    if (!response.ok) {
      return null;
    }
    return (await response.json()) as UnreadNotificationCountDto;
  } catch {
    return null;
  }
}

/** Recipients permanently blocked on one channel after a bounce or complaint. */
export function listNotificationSuppressions(): Promise<NotificationSuppressionDto[]> {
  return authFetch<NotificationSuppressionDto[]>("/api/v1/notifications/suppressions");
}

export function markNotificationRead(id: string): Promise<NotificationDeliveryDto> {
  return authPatch<NotificationDeliveryDto>(`/api/v1/notifications/${encodeURIComponent(id)}/read`);
}

export function markNotificationUnread(id: string): Promise<NotificationDeliveryDto> {
  return authPatch<NotificationDeliveryDto>(
    `/api/v1/notifications/${encodeURIComponent(id)}/unread`,
  );
}

export interface NotificationPreferenceEntryDto {
  category: string;
  channel: string;
  enabled: boolean;
}

export interface NotificationPreferencesDto {
  tenantId: string;
  defaults: NotificationPreferenceEntryDto[];
  preferences: NotificationPreferenceEntryDto[];
}

export function listNotificationPreferences(): Promise<NotificationPreferencesDto> {
  return authFetch<NotificationPreferencesDto>("/api/v1/admin/notification-preferences");
}

export function updateNotificationPreferences(payload: {
  preferences: NotificationPreferenceEntryDto[];
}): Promise<NotificationPreferencesDto> {
  return authPut<NotificationPreferencesDto>("/api/v1/admin/notification-preferences", payload);
}

export interface ChatDestinationDto {
  id: string;
  channel: string;
  name: string;
  webhookMasked: string;
  enabled: boolean;
  createdAt: string;
  updatedAt: string;
}

export interface ChatDestinationPayload {
  tenantId?: string | null;
  channel: string;
  name: string;
  webhookUrl: string;
  enabled?: boolean;
}

export interface ChatTestResultDto {
  ok: boolean;
  detail: string;
}

export function listChatDestinations(): Promise<ChatDestinationDto[]> {
  return authFetch<ChatDestinationDto[]>("/api/v1/admin/chat-destinations");
}

export function createChatDestination(
  payload: ChatDestinationPayload,
): Promise<ChatDestinationDto> {
  return authPost<ChatDestinationDto>("/api/v1/admin/chat-destinations", payload);
}

export function toggleChatDestination(id: string): Promise<ChatDestinationDto> {
  return authPatch<ChatDestinationDto>(
    `/api/v1/admin/chat-destinations/${encodeURIComponent(id)}/toggle`,
    {},
  );
}

export function deleteChatDestination(id: string): Promise<void> {
  return authDelete<void>(`/api/v1/admin/chat-destinations/${encodeURIComponent(id)}`);
}

export function testChatDestination(id: string): Promise<ChatTestResultDto> {
  return authPost<ChatTestResultDto>(
    `/api/v1/admin/chat-destinations/${encodeURIComponent(id)}/test`,
    {},
  );
}

export function testChatDestinationConnection(payload: {
  channel: string;
  webhookUrl: string;
}): Promise<ChatTestResultDto> {
  return authPost<ChatTestResultDto>("/api/v1/admin/chat-destinations/test", payload);
}
