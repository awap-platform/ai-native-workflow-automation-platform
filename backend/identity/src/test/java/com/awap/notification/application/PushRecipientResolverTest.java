package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PushRecipientResolverTest {

  private final DeviceTokenService tokens = mock(DeviceTokenService.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final PushRecipientResolver resolver = new PushRecipientResolver(tokens, registry);

  @Test
  void expandsAUserIdToActiveTokens() {
    UUID tenant = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    when(tokens.activeTokens(tenant, user)).thenReturn(List.of("fcm-token-aaaaaaaaaaaaaaaa111111"));
    assertThat(resolver.resolve(tenant, user.toString()))
        .containsExactly("fcm-token-aaaaaaaaaaaaaaaa111111");
    resolver.recordSent();
    assertThat(registry.get(PushRecipientResolver.SENT_METRIC).counter().count()).isEqualTo(1);
  }

  @Test
  void returnsALiteralTokenWhenTheRecipientIsNotAUserId() {
    UUID tenant = UUID.randomUUID();
    assertThat(resolver.resolve(tenant, "  fcm-token-abcdefghijklmnop123456  "))
        .containsExactly("fcm-token-abcdefghijklmnop123456");
  }

  @Test
  void skipsBlankRecipientsAndUsersWithNoActiveTokens() {
    UUID tenant = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    when(tokens.activeTokens(tenant, user)).thenReturn(List.of());
    assertThat(resolver.resolve(tenant, null)).isEmpty();
    assertThat(resolver.resolve(tenant, "   ")).isEmpty();
    assertThat(resolver.resolve(tenant, user.toString())).isEmpty();
    assertThat(
            registry
                .get(PushRecipientResolver.SKIPPED_METRIC)
                .tag("reason", "no_active_token")
                .counter()
                .count())
        .isEqualTo(3);
  }
}
