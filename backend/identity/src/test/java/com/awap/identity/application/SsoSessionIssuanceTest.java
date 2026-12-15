package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.identity.domain.RefreshToken;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.JwtService;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;

class SsoSessionIssuanceTest {

  private final TenantRepository tenantRepository = mock(TenantRepository.class);
  private final UserRepository userRepository = mock(UserRepository.class);
  private final RefreshTokenRepository refreshTokenRepository = mock(RefreshTokenRepository.class);
  private final JwtService jwtService = mock(JwtService.class);
  private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
  private final AuthService authService =
      new AuthService(
          tenantRepository,
          userRepository,
          refreshTokenRepository,
          jwtService,
          passwordEncoder,
          (jti, expiresAt) -> {});

  @Test
  void issuesAnAccessAndRefreshPairExactlyLikeAPasswordLogin() {
    UUID tenantId = UUID.randomUUID();
    User user = new User(tenantId, "ada@example.test", "!sso-only", "Ada", Role.MANAGER);
    UUID jti = UUID.randomUUID();
    when(jwtService.issueAccessToken(user.getId(), tenantId, "ada@example.test", Role.MANAGER))
        .thenReturn(
            new JwtService.IssuedAccessToken(
                "access-token", jti, Instant.now().plus(Duration.ofMinutes(15))));
    when(jwtService.accessTokenTtl()).thenReturn(Duration.ofMinutes(15));
    when(jwtService.refreshTokenTtl()).thenReturn(Duration.ofDays(7));

    TokenPair pair = authService.issueSsoSession(user);

    assertThat(pair.accessToken()).isEqualTo("access-token");
    assertThat(pair.refreshToken()).isNotBlank();
    assertThat(pair.expiresIn()).isEqualTo(900L);
    ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
    verify(refreshTokenRepository).save(saved.capture());
    assertThat(saved.getValue().getUserId()).isEqualTo(user.getId());
    assertThat(saved.getValue().getAccessJti()).isEqualTo(jti);
  }
}
