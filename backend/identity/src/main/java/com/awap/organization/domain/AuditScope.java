package com.awap.organization.domain;

/**
 * Whether an audit row belongs to one tenant or to the platform itself (issue #534).
 *
 * <p>{@link #PLATFORM} rows are those written before a tenant exists — a rejected public signup,
 * for example. They keep the platform key as their {@code tenant_id} so the column stays {@code NOT
 * NULL}, and they are readable only through the {@code awap_admin} database role. {@link #TENANT}
 * rows are the ordinary per-tenant trail.
 *
 * <p>The database enforces the pairing with {@code organization_audit_scope_check} and {@code
 * organization_audit_scope_tenant_check}, so a row can never claim one scope and carry the other's
 * tenant.
 */
public enum AuditScope {
  TENANT,
  PLATFORM
}
