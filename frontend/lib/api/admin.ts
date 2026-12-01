import { authFetch, authPost, authPut, authDelete } from "./client";
import type {
  AdminUserDto,
  AdminIdentityDto,
  AdminOperateDto,
  AdminAuditPageDto,
  AdminDlqDeliveryDto,
  AdminDlqRetryDto,
  AdminInvitationCreatedDto,
  BreakGlassLogDto,
  TenantUsageDto,
} from "./types";
function tenantQuery(tenantId?: string): string {
  return tenantId ? `?tenantId=${encodeURIComponent(tenantId)}` : "";
}

export function fetchAdminIdentity(tenantId?: string): Promise<AdminIdentityDto> {
  return authFetch<AdminIdentityDto>(`/api/v1/admin/identity${tenantQuery(tenantId)}`);
}

export function fetchAdminOperate(tenantId?: string): Promise<AdminOperateDto> {
  return authFetch<AdminOperateDto>(`/api/v1/admin/operate${tenantQuery(tenantId)}`);
}

export function fetchAdminAudit(
  tenantId?: string,
  cursor?: string,
  limit = 25,
): Promise<AdminAuditPageDto> {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  if (cursor) {
    params.set("cursor", cursor);
  }
  params.set("limit", String(limit));
  return authFetch<AdminAuditPageDto>(`/api/v1/admin/audit?${params.toString()}`);
}

export function updateAdminUserRole(
  tenantId: string | undefined,
  userId: string,
  role: string,
): Promise<AdminUserDto> {
  return authPut<AdminUserDto>(
    `/api/v1/admin/users/${encodeURIComponent(userId)}/role${tenantQuery(tenantId)}`,
    { role },
  );
}

export function deleteAdminUser(tenantId: string | undefined, userId: string): Promise<void> {
  return authDelete<void>(
    `/api/v1/admin/users/${encodeURIComponent(userId)}${tenantQuery(tenantId)}`,
  );
}

export function createAdminInvitation(
  tenantId: string | undefined,
  email: string,
  role: string,
): Promise<AdminInvitationCreatedDto> {
  return authPost<AdminInvitationCreatedDto>(`/api/v1/admin/invitations${tenantQuery(tenantId)}`, {
    email,
    role,
  });
}

export function fetchAdminDlq(tenantId?: string): Promise<AdminDlqDeliveryDto[]> {
  return authFetch<AdminDlqDeliveryDto[]>(`/api/v1/admin/dlq${tenantQuery(tenantId)}`);
}

export function retryAdminDlq(
  tenantId: string | undefined,
  deliveryId: string,
): Promise<AdminDlqRetryDto> {
  return authPost<AdminDlqRetryDto>(
    `/api/v1/admin/dlq/${encodeURIComponent(deliveryId)}/retry${tenantQuery(tenantId)}`,
    {},
  );
}

export function fetchBreakGlassLog(): Promise<BreakGlassLogDto> {
  return authFetch<BreakGlassLogDto>("/api/v1/admin/break-glass");
}

export function fetchTenantUsage(
  tenantId: string,
  from?: string,
  to?: string,
): Promise<TenantUsageDto> {
  const params = new URLSearchParams();
  if (from) {
    params.set("from", from);
  }
  if (to) {
    params.set("to", to);
  }
  const query = params.toString();
  return authFetch<TenantUsageDto>(
    `/api/v1/tenants/${encodeURIComponent(tenantId)}/usage${query ? `?${query}` : ""}`,
  );
}

/* -------------------------------------------------- phase 8 analytics */
