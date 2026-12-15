package com.awap.identity.application;

import com.awap.identity.domain.Role;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Maps IdP role/group claims to platform RBAC roles (Phase 3 SSO).
 *
 * <p>The configured claim is inspected as a list; the first value that matches a configured mapping
 * (case-insensitive) wins. When nothing matches, the provider's default role is applied — never a
 * privileged role unless the administrator configured it as the default.
 */
@Component
public class SsoRoleMapper {

  public Role resolve(
      String roleClaim,
      Map<String, List<String>> claims,
      Map<String, Role> mappings,
      Role defaultRole) {
    if (roleClaim == null || roleClaim.isBlank() || claims.isEmpty() || mappings.isEmpty()) {
      return defaultRole;
    }
    List<String> values = claimValues(roleClaim, claims);
    for (String value : values) {
      String normalized = value.trim();
      for (Map.Entry<String, Role> entry : mappings.entrySet()) {
        if (entry.getKey().equalsIgnoreCase(normalized)) {
          return entry.getValue();
        }
      }
    }
    return defaultRole;
  }

  private static List<String> claimValues(String roleClaim, Map<String, List<String>> claims) {
    List<String> direct = claims.get(roleClaim);
    if (direct != null) {
      return direct;
    }
    String lower = roleClaim.toLowerCase(Locale.ROOT);
    for (Map.Entry<String, List<String>> entry : claims.entrySet()) {
      if (entry.getKey().toLowerCase(Locale.ROOT).equals(lower)) {
        return entry.getValue();
      }
    }
    return List.of();
  }
}
