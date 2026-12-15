package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.awap.identity.domain.Role;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SsoRoleMapperTest {

  private final SsoRoleMapper mapper = new SsoRoleMapper();

  @Test
  void mapsTheFirstMatchingClaimValueToItsRole() {
    Role role =
        mapper.resolve(
            "roles",
            Map.of("roles", List.of("viewer", "Ops-Team")),
            Map.of("ops-team", Role.OPERATIONS),
            Role.EMPLOYEE);
    assertThat(role).isEqualTo(Role.OPERATIONS);
  }

  @Test
  void claimLookupIsCaseInsensitive() {
    Role role =
        mapper.resolve(
            "Groups",
            Map.of("groups", List.of("MANAGERS")),
            Map.of("managers", Role.MANAGER),
            Role.EMPLOYEE);
    assertThat(role).isEqualTo(Role.MANAGER);
  }

  @Test
  void fallsBackToTheDefaultRoleWhenNothingMatches() {
    assertThat(
            mapper.resolve(
                "roles",
                Map.of("roles", List.of("unknown")),
                Map.of("admins", Role.MANAGER),
                Role.EMPLOYEE))
        .isEqualTo(Role.EMPLOYEE);
    assertThat(
            mapper.resolve(
                "roles", Map.of("other", List.of("x")), Map.of("x", Role.MANAGER), Role.EMPLOYEE))
        .isEqualTo(Role.EMPLOYEE);
  }

  @Test
  void blankClaimOrEmptyInputsReturnTheDefault() {
    assertThat(mapper.resolve(null, Map.of(), Map.of(), Role.EMPLOYEE)).isEqualTo(Role.EMPLOYEE);
    assertThat(
            mapper.resolve(
                " ",
                Map.of("roles", List.of("admin")),
                Map.of("admin", Role.SYSTEM_ADMIN),
                Role.EMPLOYEE))
        .isEqualTo(Role.EMPLOYEE);
    assertThat(mapper.resolve("roles", Map.of(), Map.of("admin", Role.SYSTEM_ADMIN), Role.EMPLOYEE))
        .isEqualTo(Role.EMPLOYEE);
    assertThat(mapper.resolve("roles", Map.of("roles", List.of("admin")), Map.of(), Role.EMPLOYEE))
        .isEqualTo(Role.EMPLOYEE);
  }
}
