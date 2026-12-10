package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.identity.domain.RefreshToken;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.JwtService;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

  private static final java.util.UUID ACCESS_JTI = java.util.UUID.randomUUID();

  @Mock private TenantRepository tenantRepository;
  @Mock private UserRepository userRepository;
  @Mock private RefreshTokenRepository refreshTokenRepository;
  @Mock private JwtService jwtService;
  @Mock private PasswordEncoder passwordEncoder;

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
  void loginReturnsTokenPairForValidCredentials() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "admin@acme.com"))
        .thenReturn(Optional.of(user));
    when(passwordEncoder.matches("secret123", "hash")).thenReturn(true);
    when(jwtService.issueAccessToken(user.getId(), tenant.getId(), user.getEmail(), user.getRole()))
        .thenReturn(
            new com.awap.identity.infrastructure.security.JwtService.IssuedAccessToken(
                "access-token", ACCESS_JTI, Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
    when(jwtService.refreshTokenTtl()).thenReturn(Duration.ofDays(7));

    TokenPair pair = authService.login("acme", "admin@acme.com", "secret123");

    assertThat(pair.accessToken()).isEqualTo("access-token");
    assertThat(pair.refreshToken()).isNotBlank();
    assertThat(pair.expiresIn()).isEqualTo(900L);
    ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
    verify(refreshTokenRepository).save(saved.capture());
    // Issue 523: the family can only denylist the access token if the row remembers its jti.
    assertThat(saved.getValue().getAccessJti()).isEqualTo(ACCESS_JTI);
    assertThat(saved.getValue().getAccessExpiresAt()).isNotNull();
  }

  @Test
  void loginUpgradesALegacyHashOnceAfterASuccessfulMatch() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user =
        new User(tenant.getId(), "admin@acme.com", "legacy-hash", "Admin", Role.TENANT_ADMIN);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "admin@acme.com"))
        .thenReturn(Optional.of(user));
    when(passwordEncoder.matches("secret123", "legacy-hash")).thenReturn(true);
    when(passwordEncoder.upgradeEncoding("legacy-hash")).thenReturn(true);
    when(passwordEncoder.encode("secret123")).thenReturn("{argon2}upgraded");
    when(jwtService.issueAccessToken(user.getId(), tenant.getId(), user.getEmail(), user.getRole()))
        .thenReturn(
            new com.awap.identity.infrastructure.security.JwtService.IssuedAccessToken(
                "access-token", ACCESS_JTI, Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
    when(jwtService.refreshTokenTtl()).thenReturn(Duration.ofDays(7));

    authService.login("acme", "admin@acme.com", "secret123");

    verify(userRepository).updatePasswordHash(user.getId(), "{argon2}upgraded");
    verify(passwordEncoder).upgradeEncoding("legacy-hash");
  }

  @Test
  void loginDoesNotTouchAnAlreadyCurrentHash() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user =
        new User(tenant.getId(), "admin@acme.com", "{argon2}current", "Admin", Role.TENANT_ADMIN);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "admin@acme.com"))
        .thenReturn(Optional.of(user));
    when(passwordEncoder.matches("secret123", "{argon2}current")).thenReturn(true);
    when(passwordEncoder.upgradeEncoding("{argon2}current")).thenReturn(false);
    when(jwtService.issueAccessToken(user.getId(), tenant.getId(), user.getEmail(), user.getRole()))
        .thenReturn(
            new com.awap.identity.infrastructure.security.JwtService.IssuedAccessToken(
                "access-token", ACCESS_JTI, Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
    when(jwtService.refreshTokenTtl()).thenReturn(Duration.ofDays(7));

    authService.login("acme", "admin@acme.com", "secret123");

    verify(userRepository, never()).updatePasswordHash(any(), anyString());
    verify(passwordEncoder, never()).encode(anyString());
  }

  @Test
  void loginRejectsWrongPassword() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "admin@acme.com"))
        .thenReturn(Optional.of(user));
    when(passwordEncoder.matches("wrong", "hash")).thenReturn(false);

    assertThatThrownBy(() -> authService.login("acme", "admin@acme.com", "wrong"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void refreshRotatesValidTokenAndKeepsTheFamily() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    UUID familyId = UUID.randomUUID();
    RefreshToken stored =
        RefreshToken.issued(
            tenant.getId(), user.getId(), "hash", Instant.now().plusSeconds(60), familyId);
    when(refreshTokenRepository.findByTokenHashRls(any(String.class)))
        .thenReturn(Optional.of(stored));
    when(refreshTokenRepository.claimRotation(any(), any(), any())).thenReturn(true);
    when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
    when(jwtService.issueAccessToken(user.getId(), tenant.getId(), user.getEmail(), user.getRole()))
        .thenReturn(
            new com.awap.identity.infrastructure.security.JwtService.IssuedAccessToken(
                "new-access", ACCESS_JTI, Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
    when(jwtService.refreshTokenTtl()).thenReturn(Duration.ofDays(7));

    TokenPair pair = authService.refresh("raw-refresh-token");

    assertThat(pair.accessToken()).isEqualTo("new-access");
    ArgumentCaptor<RefreshToken> storedTokens = ArgumentCaptor.forClass(RefreshToken.class);
    verify(refreshTokenRepository).save(storedTokens.capture());
    assertThat(storedTokens.getValue().getFamilyId()).isEqualTo(familyId);
    assertThat(storedTokens.getValue().isRevoked()).isFalse();
    verify(refreshTokenRepository, never()).revokeFamily(any(), anyBoolean());
  }

  @Test
  void refreshOfARotatedTokenOutsideTheGraceWindowRevokesTheFamily() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    RefreshToken stored =
        RefreshToken.issued(
            tenant.getId(), user.getId(), "hash", Instant.now().plusSeconds(60), UUID.randomUUID());
    stored.rotateInto(UUID.randomUUID(), Instant.now().minusSeconds(600));
    when(refreshTokenRepository.findByTokenHashRls(any(String.class)))
        .thenReturn(Optional.of(stored));

    assertThatThrownBy(() -> authService.refresh("stolen-token"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("invalid or expired");

    verify(refreshTokenRepository).revokeFamily(stored.getFamilyId(), true);
    verify(refreshTokenRepository, never()).save(any(RefreshToken.class));
  }

  @Test
  void refreshOfARotatedTokenInsideTheGraceWindowReissuesWithoutPunishment() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    RefreshToken stored =
        RefreshToken.issued(
            tenant.getId(), user.getId(), "hash", Instant.now().plusSeconds(60), UUID.randomUUID());
    stored.rotateInto(UUID.randomUUID(), Instant.now().minusSeconds(1));
    when(refreshTokenRepository.findByTokenHashRls(any(String.class)))
        .thenReturn(Optional.of(stored));
    when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
    when(jwtService.issueAccessToken(user.getId(), tenant.getId(), user.getEmail(), user.getRole()))
        .thenReturn(
            new com.awap.identity.infrastructure.security.JwtService.IssuedAccessToken(
                "tabs-access", ACCESS_JTI, Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
    when(jwtService.refreshTokenTtl()).thenReturn(Duration.ofDays(7));

    TokenPair pair = authService.refresh("second-tab-token");

    assertThat(pair.accessToken()).isEqualTo("tabs-access");
    verify(refreshTokenRepository, never()).revokeFamily(any(), anyBoolean());
    ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
    verify(refreshTokenRepository).save(saved.capture());
    assertThat(saved.getValue().getFamilyId()).isEqualTo(stored.getFamilyId());
  }

  @Test
  void refreshThatLosesTheClaimRaceIsTreatedAsReuse() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    RefreshToken stored =
        RefreshToken.issued(
            tenant.getId(), user.getId(), "hash", Instant.now().plusSeconds(60), UUID.randomUUID());
    RefreshToken reloaded =
        RefreshToken.issued(
            tenant.getId(), user.getId(), "hash", Instant.now().plusSeconds(60), UUID.randomUUID());
    reloaded.rotateInto(UUID.randomUUID(), Instant.now().minusSeconds(600));
    when(refreshTokenRepository.findByTokenHashRls(any(String.class)))
        .thenReturn(Optional.of(stored), Optional.of(reloaded));
    when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
    when(refreshTokenRepository.claimRotation(any(), any(), any())).thenReturn(false);
    when(jwtService.issueAccessToken(any(), any(), any(), any()))
        .thenReturn(
            new com.awap.identity.infrastructure.security.JwtService.IssuedAccessToken(
                "access", ACCESS_JTI, Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
    when(jwtService.refreshTokenTtl()).thenReturn(Duration.ofDays(7));

    assertThatThrownBy(() -> authService.refresh("raced-token")).isInstanceOf(AwapException.class);

    verify(refreshTokenRepository).revokeFamily(reloaded.getFamilyId(), true);
  }

  @Test
  void refreshOfAnExpiredTokenIsRejectedWithoutTouchingTheFamily() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    RefreshToken stored =
        RefreshToken.issued(
            tenant.getId(),
            UUID.randomUUID(),
            "hash",
            Instant.now().minusSeconds(5),
            UUID.randomUUID());
    when(refreshTokenRepository.findByTokenHashRls(any(String.class)))
        .thenReturn(Optional.of(stored));

    assertThatThrownBy(() -> authService.refresh("expired")).isInstanceOf(AwapException.class);

    verify(refreshTokenRepository, never()).revokeFamily(any(), anyBoolean());
    verify(refreshTokenRepository, never()).claimRotation(any(), any(), any());
  }

  @Test
  void loginIsRefusedForAPendingSignupAfterThePasswordMatches() {
    Tenant tenant =
        Tenant.pendingSignup("acme", "Acme", com.awap.identity.domain.PlanQuotas.forPlan("FREE"));
    User user = new User(tenant.getId(), "admin@acme.com", "hash", "Admin", Role.TENANT_ADMIN);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "admin@acme.com"))
        .thenReturn(Optional.of(user));
    when(passwordEncoder.matches("Str0ng-Passw0rd!", "hash")).thenReturn(true);

    assertThatThrownBy(() -> authService.login("acme", "admin@acme.com", "Str0ng-Passw0rd!"))
        .isInstanceOf(AwapException.class)
        .satisfies(e -> assertThat(((AwapException) e).status().value()).isEqualTo(403));
    verify(refreshTokenRepository, never()).save(any(RefreshToken.class));
  }

  @Test
  void logoutRevokesTheWholeFamilyOfThePresentedToken() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    RefreshToken stored =
        RefreshToken.issued(
            tenant.getId(),
            UUID.randomUUID(),
            "hash",
            Instant.now().plusSeconds(60),
            UUID.randomUUID());
    when(refreshTokenRepository.findByTokenHashRls(any(String.class)))
        .thenReturn(Optional.of(stored));

    authService.logout("raw-token");

    verify(refreshTokenRepository).revokeFamily(stored.getFamilyId(), false);
  }
}
