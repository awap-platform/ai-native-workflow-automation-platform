package com.awap.dr.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.dr.application.ErasureWindowService;
import com.awap.dr.infrastructure.ErasureWindowRepository;
import com.awap.dr.infrastructure.RestoreOverrideRepository;
import com.awap.dr.interfaces.api.ErasureWindowController.ErasureWindowResponse;
import com.awap.identity.infrastructure.security.TenantContext;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Platform endpoint exposing the minimum restore point with role enforcement (issue 655). */
class ErasureWindowControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final Instant ERASED_AT = Instant.parse("2026-12-20T10:00:00Z");

  private final ErasureWindowRepository repository = mock(ErasureWindowRepository.class);
  private final ErasureWindowController controller =
      new ErasureWindowController(
          new ErasureWindowService(repository, mock(RestoreOverrideRepository.class)));

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void systemAdminReceivesTheMinimumRestorePoint() {
    TenantContext.set(UUID.randomUUID(), ADMIN, "SYSTEM_ADMIN");
    when(repository.latestErasureAt(TENANT)).thenReturn(Optional.of(ERASED_AT));

    ErasureWindowResponse response = controller.get(TENANT);

    assertThat(response.tenantId()).isEqualTo(TENANT);
    assertThat(response.minimumRestorePoint()).isEqualTo(ERASED_AT);
  }

  @Test
  void nonSystemAdminIsForbiddenAndMissingAuthenticationIsUnauthorized() {
    TenantContext.set(TENANT, ADMIN, "TENANT_ADMIN");
    assertThatThrownBy(() -> controller.get(TENANT))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));

    TenantContext.clear();
    assertThatThrownBy(() -> controller.get(TENANT))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED));
  }
}
