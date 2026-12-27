package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.TenantDeletionState;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.JwtService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

/** Issue 652: a tenant pending deletion (or already deleted) cannot sign in. */
class TenantDeletionLoginTest {

  private final TenantRepository tenantRepository = mock(TenantRepository.class);
  private final UserRepository userRepository = mock(UserRepository.class);
  private final RefreshTokenRepository refreshTokenRepository = mock(RefreshTokenRepository.class);
  private final JwtService jwtService = mock(JwtService.class);
  private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
  private AuthService authService;

  @BeforeEach
  void setUp() {
    authService =
        new AuthService(
            tenantRepository,
            userRepository,
            refreshTokenRepository,
            jwtService,
            passwordEncoder,
            (jti, expiresAt) -> {});
  }

  @Test
  void loginRefusesATenantThatIsPendingDeletion() {
    Tenant tenant = tenant(TenantDeletionState.PENDING_DELETION, false);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "admin@acme.com"))
        .thenReturn(Optional.of(user));
    when(passwordEncoder.matches("secret123", "hash")).thenReturn(true);

    assertThatThrownBy(() -> authService.login("acme", "admin@acme.com", "secret123"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> {
              AwapException failure = (AwapException) error;
              assertThat(failure.errorCode()).isEqualTo(ErrorCode.TENANT_DELETION_PENDING);
              assertThat(failure.status().value()).isEqualTo(403);
            });

    verify(refreshTokenRepository, never()).save(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void loginRefusesADeletedTenant() {
    Tenant tenant = tenant(TenantDeletionState.DELETED, true);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "admin@acme.com"))
        .thenReturn(Optional.of(user));
    when(passwordEncoder.matches("secret123", "hash")).thenReturn(true);

    assertThatThrownBy(() -> authService.login("acme", "admin@acme.com", "secret123"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode())
                    .isEqualTo(ErrorCode.TENANT_DELETION_PENDING));
  }

  @Test
  void isPendingDeletionOnlyForThePendingState() {
    assertThat(tenant(TenantDeletionState.ACTIVE, false).isPendingDeletion()).isFalse();
    assertThat(tenant(TenantDeletionState.PENDING_DELETION, false).isPendingDeletion()).isTrue();
    assertThat(tenant(TenantDeletionState.DELETED, true).isPendingDeletion()).isFalse();
  }

  private static Tenant tenant(TenantDeletionState state, boolean deleted) {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    ReflectionTestUtils.setField(tenant, "deletionState", state);
    ReflectionTestUtils.setField(tenant, "deleted", deleted);
    return tenant;
  }
}
