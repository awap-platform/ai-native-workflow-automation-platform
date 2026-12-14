package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * The one place that decides who may read the audit trail (issue #534).
 *
 * <p>The console's role rule is shared by the tenant page, the platform page and the CSV export, so
 * a change to it cannot land in one path and miss the others. It is deliberately separate from the
 * {@code awap_admin} database role: the role gates the rows, this gate decides whether the caller
 * may ask for them at all.
 */
final class AuditConsoleAccess {

  private static final Set<Role> ADMIN_ROLES = Set.of(Role.TENANT_ADMIN, Role.SYSTEM_ADMIN);

  private AuditConsoleAccess() {}

  /** Whether the role may read the audit trail. */
  static boolean isAdmin(Role role) {
    return role != null && ADMIN_ROLES.contains(role);
  }

  /** Rejects a caller whose role is not a tenant or system administrator. */
  static void requireAdmin(String callerRole) {
    if (!isAdmin(parse(callerRole))) {
      throw new AwapException(
          ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Only tenant admins can use the console.");
    }
  }

  /** Resolves the caller role or rejects a blank/unknown value (shared with the admin console). */
  static Role parse(String callerRole) {
    if (callerRole == null || callerRole.isBlank()) {
      throw new AwapException(
          ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "A tenant admin role is required.");
    }
    try {
      return Role.valueOf(callerRole.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw new AwapException(
          ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "A tenant admin role is required.");
    }
  }

  /** A tenant-scoped caller may only act on its own tenant unless it is a system admin. */
  static void requireTenantAccess(UUID tenantId, UUID callerTenantId, String callerRole) {
    if (!tenantId.equals(callerTenantId) && !"SYSTEM_ADMIN".equals(callerRole)) {
      throw new AwapException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Access denied.");
    }
  }
}
