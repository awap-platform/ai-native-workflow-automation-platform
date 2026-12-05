package com.awap.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Token family bookkeeping on the entity (issue #423). */
class RefreshTokenTest {

  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

  @Test
  void issuedTokensStartUnrevokedInsideTheirFamily() {
    UUID family = UUID.randomUUID();
    RefreshToken token =
        RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "hash", NOW, family);

    assertThat(token.getFamilyId()).isEqualTo(family);
    assertThat(token.isRevoked()).isFalse();
    assertThat(token.isReuseDetected()).isFalse();
    assertThat(token.getReplacedBy()).isNull();
    assertThat(token.getReplacedAt()).isNull();
    assertThat(token.getId()).isNotNull();
  }

  @Test
  void aTokenWithoutAFamilyGetsItsOwn() {
    RefreshToken first = RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "h1", NOW, null);
    RefreshToken second =
        RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "h2", NOW, null);

    assertThat(first.getFamilyId()).isNotNull();
    assertThat(first.getFamilyId()).isNotEqualTo(second.getFamilyId());
  }

  @Test
  void theLegacyConstructorStillStartsItsOwnFamily() {
    RefreshToken token = new RefreshToken(UUID.randomUUID(), UUID.randomUUID(), "hash", NOW);

    assertThat(token.getFamilyId()).isNotNull();
    assertThat(token.isRevoked()).isFalse();
  }

  @Test
  void rotateIntoRevokesAndLinksTheReplacement() {
    RefreshToken token =
        RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "hash", NOW, null);
    UUID replacement = UUID.randomUUID();

    token.rotateInto(replacement, NOW);

    assertThat(token.isRevoked()).isTrue();
    assertThat(token.getReplacedBy()).isEqualTo(replacement);
    assertThat(token.getReplacedAt()).isEqualTo(NOW);
  }

  @Test
  void revokeWithoutRotationLeavesNoReplacement() {
    RefreshToken token =
        RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "hash", NOW, null);

    token.revoke();

    assertThat(token.isRevoked()).isTrue();
    assertThat(token.getReplacedBy()).isNull();
  }

  @Test
  void marksTheFamilyReuseFlag() {
    RefreshToken token =
        RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "hash", NOW, null);

    token.markReuseDetected();

    assertThat(token.isReuseDetected()).isTrue();
  }

  @Test
  void expiryIsInclusive() {
    RefreshToken token =
        RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "hash", NOW, null);

    assertThat(token.isExpired(NOW)).isTrue();
    assertThat(token.isExpired(NOW.minusSeconds(1))).isFalse();
    assertThat(token.getExpiresAt()).isEqualTo(NOW);
    assertThat(token.getTokenHash()).isEqualTo("hash");
    assertThat(token.getUserId()).isNotNull();
    assertThat(token.getTenantId()).isNotNull();
  }

  @Test
  void rejectsAnIncompleteToken() {
    assertThatThrownBy(
            () -> RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), " ", NOW, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tokenHash");
    assertThatThrownBy(
            () -> RefreshToken.issued(UUID.randomUUID(), UUID.randomUUID(), "hash", null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("expiresAt");
  }
}
