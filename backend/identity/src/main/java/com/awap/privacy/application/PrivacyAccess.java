package com.awap.privacy.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * Access rules shared by the data subject request use cases (issue 651).
 *
 * <p>A caller needs an administrative role and may only act on its own tenant unless it is a system
 * administrator; both checks run in the service, not only in the controller, so a crafted request
 * cannot bypass them.
 */
public final class PrivacyAccess {

  private static final Set<String> ADMIN_ROLES = Set.of("TENANT_ADMIN", "SYSTEM_ADMIN");

  private PrivacyAccess() {}

  public static void requireTenantAdmin(String role) {
    if (role == null || !ADMIN_ROLES.contains(role)) {
      throw new AwapException(
          ErrorCode.FORBIDDEN,
          HttpStatus.FORBIDDEN,
          "Only tenant admins can manage data subject requests.");
    }
  }

  public static void requireTenantScope(UUID targetTenantId, UUID callerTenantId, String role) {
    if (!"SYSTEM_ADMIN".equals(role) && !Objects.equals(targetTenantId, callerTenantId)) {
      throw new AwapException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Access denied.");
    }
  }
}
