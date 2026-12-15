package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.identity.domain.SsoAuthRequest;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.infrastructure.SsoAuthRequestRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SsoStateServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID PROVIDER = UUID.randomUUID();

  private final SsoAuthRequestRepository repository = mock(SsoAuthRequestRepository.class);
  private final SsoStateService service =
      new SsoStateService(repository, Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void createStoresOnlyTheHashOfTheStateAndAnExpiry() {
    String state = service.create(TENANT, PROVIDER, SsoProtocol.OIDC, "nonce", "verifier", "");

    assertThat(state).isNotBlank();
    ArgumentCaptor<SsoAuthRequest> saved = ArgumentCaptor.forClass(SsoAuthRequest.class);
    verify(repository).save(saved.capture());
    SsoAuthRequest request = saved.getValue();
    assertThat(request.getStateHash()).isEqualTo(SsoStateService.sha256(state));
    assertThat(request.getTenantId()).isEqualTo(TENANT);
    assertThat(request.getProviderId()).isEqualTo(PROVIDER);
    assertThat(request.getProtocol()).isEqualTo(SsoProtocol.OIDC);
    assertThat(request.getNonce()).isEqualTo("nonce");
    assertThat(request.getCodeVerifier()).isEqualTo("verifier");
    assertThat(request.getExpiresAt()).isEqualTo(NOW.plus(SsoStateService.STATE_TTL));
    assertThat(request.isConsumed()).isFalse();
    assertThat(request.getCreatedAt()).isEqualTo(NOW);
  }

  @Test
  void consumeReturnsTheRequestWhenTheConditionalUpdateWins() {
    String state = "raw-state";
    String hash = SsoStateService.sha256(state);
    SsoAuthRequest request =
        new SsoAuthRequest(
            hash, TENANT, PROVIDER, SsoProtocol.SAML, null, null, "_req", NOW.plusSeconds(60), NOW);
    when(repository.consume(eq(hash), eq(NOW))).thenReturn(1);
    when(repository.findById(hash)).thenReturn(Optional.of(request));

    assertThat(service.consume(state)).isSameAs(request);
  }

  @Test
  void consumeRejectsMissingBlankReplayedOrExpiredState() {
    assertThatThrownBy(() -> service.consume(null)).isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> service.consume(" ")).isInstanceOf(AwapException.class);

    when(repository.consume(any(), any())).thenReturn(0);
    assertThatThrownBy(() -> service.consume("stale")).isInstanceOf(AwapException.class);

    when(repository.consume(any(), any())).thenReturn(1);
    when(repository.findById(any())).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.consume("missing"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("invalid or expired");
  }

  @Test
  void purgeDeletesOnlyExpiredRows() {
    when(repository.deleteByExpiresAtBefore(any())).thenReturn(3L);

    assertThat(service.purgeExpired()).isEqualTo(3);
    verify(repository).deleteByExpiresAtBefore(NOW.minus(SsoStateService.STATE_TTL));
  }

  @Test
  void tokensAreUniqueUrlSafeAndHashedAsHex() {
    String first = SsoStateService.randomToken(16);
    String second = SsoStateService.randomToken(16);
    assertThat(first).isNotEqualTo(second);
    assertThat(first).matches("[A-Za-z0-9_-]+");
    assertThat(SsoStateService.sha256("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }
}
