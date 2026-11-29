package com.awap.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AiActorTokenServiceTest {

  private final AiActorTokenService service = new AiActorTokenService("actor-secret");
  private final UUID tenantId = UUID.randomUUID();
  private final UUID userId = UUID.randomUUID();

  @Test
  void mintedTokensVerifyForTheSignedContext() {
    String token = service.mint(tenantId, userId, "TENANT_ADMIN");

    assertThat(token).startsWith("v1.");
    assertThatCode(() -> service.verify(token, tenantId, userId, "TENANT_ADMIN"))
        .doesNotThrowAnyException();
  }

  @Test
  void aTokenForAnotherContextIsRejected() {
    String token = service.mint(tenantId, userId, "TENANT_ADMIN");

    assertThatThrownBy(() -> service.verify(token, tenantId, userId, "EMPLOYEE"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status().value()).isEqualTo(403));
  }

  @Test
  void aTamperedSignatureIsRejected() {
    String token = service.mint(tenantId, userId, "TENANT_ADMIN");

    assertThatThrownBy(
            () ->
                service.verify(
                    token.substring(0, token.length() - 1) + "x", tenantId, userId, "TENANT_ADMIN"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status().value()).isEqualTo(403));
  }

  @Test
  void malformedShapesNeverEscapeAsA500() {
    long now = Instant.now().getEpochSecond();
    for (String token :
        new String[] {
          "v1",
          "v1.123",
          "v1.123.nonce",
          "v2.123.nonce.sig",
          "v1.x.nonce.sig",
          "v1." + now + "..sig"
        }) {
      assertThatThrownBy(() -> service.verify(token, tenantId, userId, "TENANT_ADMIN"))
          .isInstanceOf(AwapException.class);
    }
  }

  @Test
  void anUnavailableHmacAlgorithmFailsWithAStableInternalError() {
    AiActorTokenService broken = new AiActorTokenService("secret", "NO-SUCH-ALGORITHM");

    assertThatThrownBy(() -> broken.mint(tenantId, userId, "TENANT_ADMIN"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Unable to sign");
  }

  @Test
  void expiredAndFutureTokensAreRejectedBeforeSignatureVerification() {
    long past = Instant.now().getEpochSecond() - 60;
    long future = Instant.now().getEpochSecond() + 600;

    assertThatThrownBy(
            () -> service.verify("v1." + past + ".nonce.sig", tenantId, userId, "TENANT_ADMIN"))
        .hasMessageContaining("expired");
    assertThatThrownBy(
            () -> service.verify("v1." + future + ".nonce.sig", tenantId, userId, "TENANT_ADMIN"))
        .hasMessageContaining("future");
  }

  @Test
  void aReplayedTokenIsRejected() {
    String token = service.mint(tenantId, userId, "TENANT_ADMIN");
    service.verify(token, tenantId, userId, "TENANT_ADMIN");

    assertThatThrownBy(() -> service.verify(token, tenantId, userId, "TENANT_ADMIN"))
        .hasMessageContaining("already used");
  }

  @Test
  void anUnconfiguredServiceFailsClosed() {
    AiActorTokenService unconfigured = AiActorTokenService.disabled();

    assertThat(unconfigured.configured()).isFalse();
    assertThatThrownBy(() -> unconfigured.mint(tenantId, userId, "TENANT_ADMIN"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> unconfigured.verify("v1.1.nonce.sig", tenantId, userId, "TENANT_ADMIN"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status().value()).isEqualTo(401));
  }

  @Test
  void aMissingTokenIsA401() {
    assertThatThrownBy(() -> service.verify(null, tenantId, userId, "TENANT_ADMIN"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status().value()).isEqualTo(401));
  }
}
