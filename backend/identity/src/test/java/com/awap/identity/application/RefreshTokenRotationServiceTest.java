package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.identity.domain.RefreshToken;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Grace window, family revocation and the reuse metric (issue #423). */
@ExtendWith(MockitoExtension.class)
class RefreshTokenRotationServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final Duration GRACE = Duration.ofSeconds(10);
  private static final UUID TENANT = UUID.randomUUID();

  @Mock private RefreshTokenRepository repository;
  @Mock private AccessTokenRevocation accessTokens;

  private SimpleMeterRegistry meterRegistry;
  private RefreshTokenRotationService service;

  @BeforeEach
  void setUp() {
    meterRegistry = new SimpleMeterRegistry();
    service =
        new RefreshTokenRotationService(
            repository, accessTokens, meterRegistry, GRACE, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static RefreshToken rotated(Duration ago, boolean withReplacement) {
    RefreshToken token =
        RefreshToken.issued(
            TENANT, UUID.randomUUID(), "hash", NOW.plusSeconds(60), UUID.randomUUID());
    token.rotateInto(withReplacement ? UUID.randomUUID() : null, NOW.minus(ago));
    return token;
  }

  @Test
  void aRotationInsideTheWindowIsAGraceReissue() {
    assertThat(service.isGraceReissue(rotated(Duration.ofSeconds(1), true))).isTrue();
    assertThat(service.isGraceReissue(rotated(GRACE, true))).isTrue();
  }

  @Test
  void aRotationOutsideTheWindowIsReuse() {
    assertThat(service.isGraceReissue(rotated(Duration.ofSeconds(11), true))).isFalse();
  }

  @Test
  void aTokenWithoutRotationMetadataIsNotAGraceReissue() {
    RefreshToken revokedOnly =
        RefreshToken.issued(
            TENANT, UUID.randomUUID(), "hash", NOW.plusSeconds(60), UUID.randomUUID());
    revokedOnly.revoke();
    RefreshToken noReplacement =
        RefreshToken.issued(
            TENANT, UUID.randomUUID(), "h2", NOW.plusSeconds(60), UUID.randomUUID());
    noReplacement.rotateInto(null, NOW.minusSeconds(1));
    RefreshToken future =
        RefreshToken.issued(
            TENANT, UUID.randomUUID(), "h3", NOW.plusSeconds(60), UUID.randomUUID());
    future.rotateInto(UUID.randomUUID(), NOW.plusSeconds(5));

    assertThat(service.isGraceReissue(revokedOnly)).isFalse();
    assertThat(service.isGraceReissue(noReplacement)).isFalse();
    assertThat(service.isGraceReissue(future)).isFalse();
  }

  @Test
  void revokingAfterReuseMarksTheFamilyAndCountsTheSignal() {
    RefreshToken token = rotated(Duration.ofSeconds(600), true);
    when(repository.revokeFamily(token.getFamilyId(), true)).thenReturn(3);

    assertThat(service.revokeFamilyAfterReuse(token)).isEqualTo(3);

    verify(repository).revokeFamily(token.getFamilyId(), true);
    assertThat(
            meterRegistry
                .get(RefreshTokenRotationService.REUSE_METRIC)
                .tag("tenant", TENANT.toString())
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void aGraceReissueIsCountedSeparately() {
    service.recordGraceReissue(rotated(Duration.ofSeconds(1), true));

    assertThat(
            meterRegistry
                .get(RefreshTokenRotationService.GRACE_METRIC)
                .tag("tenant", TENANT.toString())
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void rotateWithinFamilyClaimsThePresentedTokenAndItsReplacement() {
    RefreshToken presented = rotated(Duration.ofSeconds(1), true);
    RefreshToken replacement =
        RefreshToken.issued(
            TENANT, UUID.randomUUID(), "new", NOW.plusSeconds(60), presented.getFamilyId());

    service.rotateWithinFamily(presented, replacement);

    verify(repository).claimRotation(presented.getId(), replacement.getId(), NOW);
    verify(repository).claimRotation(presented.getReplacedBy(), replacement.getId(), NOW);
    verify(repository).save(replacement);
  }

  @Test
  void rotateWithinFamilyWithoutAReplacementOnlyClaimsThePresentedToken() {
    RefreshToken presented = rotated(Duration.ofSeconds(1), false);
    RefreshToken replacement =
        RefreshToken.issued(
            TENANT, UUID.randomUUID(), "new", NOW.plusSeconds(60), presented.getFamilyId());

    service.rotateWithinFamily(presented, replacement);

    verify(repository).claimRotation(presented.getId(), replacement.getId(), NOW);
    verify(repository).save(any(RefreshToken.class));
  }

  @Test
  void logoutRevokesTheFamilyWithoutFlaggingReuse() {
    UUID family = UUID.randomUUID();
    when(repository.revokeFamily(family, false)).thenReturn(2);

    assertThat(service.revokeFamilyOnLogout(family)).isEqualTo(2);

    assertThat(service.revokeFamilyOnLogout(null)).isZero();
    assertThat(service.graceWindow()).isEqualTo(GRACE);
  }

  @Test
  void reuseDenylistsEveryStillValidAccessTokenOfTheFamily() {
    RefreshToken token = rotated(Duration.ofSeconds(600), true);
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    UUID expired = UUID.randomUUID();
    when(repository.revokeFamily(token.getFamilyId(), true)).thenReturn(2);
    when(repository.findFamilyAccessTokens(token.getFamilyId()))
        .thenReturn(
            List.of(
                withAccessToken(first, NOW.plusSeconds(900)),
                withAccessToken(second, NOW.plusSeconds(60)),
                withAccessToken(expired, NOW.minusSeconds(1))));

    service.revokeFamilyAfterReuse(token);

    verify(accessTokens).deny(first.toString(), NOW.plusSeconds(900));
    verify(accessTokens).deny(second.toString(), NOW.plusSeconds(60));
    // An expired access token needs no entry: nothing would ever check it.
    verify(accessTokens, never()).deny(expired.toString(), NOW.minusSeconds(1));
  }

  @Test
  void logoutDenylistsTheFamilysAccessTokensAndSkipsAMissingFamily() {
    UUID family = UUID.randomUUID();
    UUID jti = UUID.randomUUID();
    when(repository.revokeFamily(family, false)).thenReturn(1);
    when(repository.findFamilyAccessTokens(family))
        .thenReturn(List.of(withAccessToken(jti, NOW.plusSeconds(120))));

    service.revokeFamilyOnLogout(family);

    verify(accessTokens).deny(jti.toString(), NOW.plusSeconds(120));

    service.revokeFamilyOnLogout(null);
    verify(repository, never()).findFamilyAccessTokens(null);
  }

  @Test
  void aFamilyTokenWithoutAnAccessTokenIsSkipped() {
    UUID family = UUID.randomUUID();
    when(repository.revokeFamily(family, false)).thenReturn(1);
    when(repository.findFamilyAccessTokens(family))
        .thenReturn(
            List.of(
                RefreshToken.issued(
                    TENANT, UUID.randomUUID(), "legacy", NOW.plusSeconds(60), family)));

    service.revokeFamilyOnLogout(family);

    verify(accessTokens, never()).deny(any(), any());
  }

  private static RefreshToken withAccessToken(UUID jti, Instant accessExpiresAt) {
    return RefreshToken.issued(
        TENANT,
        UUID.randomUUID(),
        UUID.randomUUID().toString(),
        NOW.plusSeconds(60),
        UUID.randomUUID(),
        jti,
        accessExpiresAt);
  }
}
