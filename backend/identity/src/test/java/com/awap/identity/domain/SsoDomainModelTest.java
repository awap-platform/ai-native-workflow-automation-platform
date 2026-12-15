package com.awap.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SsoDomainModelTest {

  @Test
  void replayGuardStoresTheAssertionIdAndExpiry() {
    Instant expiry = Instant.parse("2026-12-01T10:05:00Z");
    SsoAssertionReplay replay = new SsoAssertionReplay("_assertion-1", expiry);

    assertThat(replay.getAssertionId()).isEqualTo("_assertion-1");
    assertThat(replay.getExpiresAt()).isEqualTo(expiry);
    assertThat(new SsoAssertionReplay()).isNotNull();
  }

  @Test
  void authRequestExposesItsPersistedState() {
    UUID tenant = UUID.randomUUID();
    UUID provider = UUID.randomUUID();
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    SsoAuthRequest request =
        new SsoAuthRequest("hash", tenant, provider, SsoProtocol.OIDC, "n", "v", "r", now, now);

    assertThat(request.getStateHash()).isEqualTo("hash");
    assertThat(request.getTenantId()).isEqualTo(tenant);
    assertThat(request.getProviderId()).isEqualTo(provider);
    assertThat(request.getProtocol()).isEqualTo(SsoProtocol.OIDC);
    assertThat(request.getNonce()).isEqualTo("n");
    assertThat(request.getCodeVerifier()).isEqualTo("v");
    assertThat(request.getRequestId()).isEqualTo("r");
    assertThat(request.getExpiresAt()).isEqualTo(now);
    assertThat(request.isConsumed()).isFalse();
    assertThat(request.getCreatedAt()).isEqualTo(now);
    assertThat(new SsoAuthRequest()).isNotNull();
  }

  @Test
  void identityExposesItsLinkAndAllowsTheJpaConstructor() {
    UUID tenant = UUID.randomUUID();
    UUID provider = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    SsoIdentity identity = new SsoIdentity(tenant, provider, user, "subject-1", now);

    assertThat(identity.getId()).isNotNull();
    assertThat(identity.getTenantId()).isEqualTo(tenant);
    assertThat(identity.getProviderId()).isEqualTo(provider);
    assertThat(identity.getUserId()).isEqualTo(user);
    assertThat(identity.getExternalSubject()).isEqualTo("subject-1");
    assertThat(identity.getCreatedAt()).isEqualTo(now);
    assertThat(new SsoIdentity()).isNotNull();
  }

  @Test
  void providerSupportsTheJpaConstructorAndConfigRejectsMissingIdentity() {
    assertThat(new SsoProvider()).isNotNull();
    assertThatThrownBy(
            () ->
                new SsoProviderConfig(
                    null,
                    "IdP",
                    true,
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "{}",
                    Role.EMPLOYEE,
                    "",
                    "",
                    ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("protocol");
    assertThatThrownBy(
            () ->
                new SsoProviderConfig(
                    SsoProtocol.OIDC,
                    null,
                    true,
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "{}",
                    Role.EMPLOYEE,
                    "",
                    "",
                    ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("display name");
    assertThatThrownBy(
            () ->
                new SsoProviderConfig(
                    SsoProtocol.OIDC,
                    "IdP",
                    true,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("default role");
  }
}
