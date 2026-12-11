package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.identity.domain.RefreshToken;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.RefreshIdempotencyCache;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.AuthAccountRateLimiter;
import com.awap.identity.infrastructure.security.JwtService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.crypto.password.PasswordEncoder;

/** Concurrent refresh idempotency inside the grace window (issue 532), and its fallback. */
@ExtendWith(MockitoExtension.class)
class RefreshIdempotencyReplayTest {

  private static final UUID FAMILY = UUID.randomUUID();
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID USER_ID = UUID.randomUUID();

  @Mock private TenantRepository tenantRepository;
  @Mock private UserRepository userRepository;
  @Mock private RefreshTokenRepository refreshTokenRepository;
  @Mock private JwtService jwtService;
  @Mock private PasswordEncoder passwordEncoder;
  @Mock private AccessTokenRevocation accessTokens;

  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private RefreshIdempotencyCache cache;
  private AuthService authService;

  @BeforeEach
  void setUp() {
    // No Redis in a unit test: the in-process window is what answers, which is the documented
    // single-instance degradation.
    cache = new RefreshIdempotencyCache(mock(ObjectProvider.class), 10);
    authService =
        new AuthService(
            tenantRepository,
            userRepository,
            refreshTokenRepository,
            jwtService,
            passwordEncoder,
            AuthAccountRateLimiter.disabled(),
            new RefreshTokenRotationService(
                refreshTokenRepository,
                accessTokens,
                meterRegistry,
                Duration.ofSeconds(10),
                java.time.Clock.systemUTC()),
            cache,
            meterRegistry);
  }

  private RefreshToken rotatedToken() {
    RefreshToken token =
        RefreshToken.issued(
            TENANT,
            USER_ID,
            "hash",
            Instant.now().plus(Duration.ofHours(1)),
            FAMILY,
            UUID.randomUUID(),
            Instant.now().plus(Duration.ofMinutes(15)));
    token.revoke();
    token.rotateInto(UUID.randomUUID(), Instant.now().minusSeconds(2));
    return token;
  }

  private void respondWithFreshAccessToken() {
    User user = new User(TENANT, "admin@acme.test", "hash", "Admin", Role.TENANT_ADMIN);
    when(userRepository.findById(any())).thenReturn(Optional.of(user));
    RefreshToken stored = rotatedToken();
    when(refreshTokenRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(stored));
    when(jwtService.issueAccessToken(any(), any(), anyString(), any()))
        .thenReturn(
            new JwtService.IssuedAccessToken(
                "new-access-token", UUID.randomUUID(), Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
  }

  @Test
  void aConcurrentRefreshInsideTheWindowReturnsTheTokenAlreadyIssued() {
    respondWithFreshAccessToken();
    cache.remember(FAMILY, "refresh-token-from-the-first-call");

    TokenPair pair = authService.refresh("raw-token");

    assertThat(pair.refreshToken()).isEqualTo("refresh-token-from-the-first-call");
    assertThat(pair.accessToken()).isEqualTo("new-access-token");
    assertThat(
            meterRegistry
                .get(AuthService.IDEMPOTENT_METRIC)
                .tag("tenant", TENANT.toString())
                .counter()
                .count())
        .isEqualTo(1.0d);
    // No second rotation: the cached answer is returned instead of minting another row.
    verify(refreshTokenRepository, org.mockito.Mockito.never()).save(any());
  }

  @Test
  void withoutACachedTokenTheGraceWindowStillRotatesAsBefore() {
    respondWithFreshAccessToken();

    TokenPair pair = authService.refresh("raw-token");

    assertThat(pair.refreshToken()).isNotBlank().isNotEqualTo("refresh-token-from-the-first-call");
    verify(refreshTokenRepository).save(any());
  }

  @Test
  void anExpiredWindowFallsBackToARotationInsteadOfFailing() {
    respondWithFreshAccessToken();
    RefreshIdempotencyCache expired = RefreshIdempotencyCache.disabled();
    AuthService serviceWithNoWindow =
        new AuthService(
            tenantRepository,
            userRepository,
            refreshTokenRepository,
            jwtService,
            passwordEncoder,
            AuthAccountRateLimiter.disabled(),
            new RefreshTokenRotationService(
                refreshTokenRepository,
                accessTokens,
                meterRegistry,
                Duration.ofSeconds(10),
                java.time.Clock.systemUTC()),
            expired,
            meterRegistry);

    TokenPair pair = serviceWithNoWindow.refresh("raw-token");

    assertThat(pair.refreshToken()).isNotBlank();
    verify(refreshTokenRepository).save(any());
  }

  @Test
  void aRefreshOutsideTheWindowStillRevokesTheFamily() {
    RefreshToken stored = rotatedToken();
    stored.rotateInto(UUID.randomUUID(), Instant.now().minusSeconds(120));
    when(refreshTokenRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(stored));
    when(refreshTokenRepository.revokeFamily(FAMILY, true)).thenReturn(2);

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> authService.refresh("raw-token"))
        .isInstanceOf(com.awap.common.api.AwapException.class);
    verify(refreshTokenRepository).revokeFamily(FAMILY, true);
    verifyNoInteractions(jwtService);
  }
}
