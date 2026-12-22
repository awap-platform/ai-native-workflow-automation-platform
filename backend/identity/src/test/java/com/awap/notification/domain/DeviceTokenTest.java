package com.awap.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DeviceTokenTest {

  @Test
  void noArgConstructorSupportsJpaHydrationAndRevokeIsIdempotent() {
    DeviceToken hydrated = new DeviceToken();
    assertThat(hydrated.isActive()).isTrue();
    DeviceToken token =
        new DeviceToken(
            UUID.randomUUID(),
            UUID.randomUUID(),
            DevicePlatform.IOS,
            "b".repeat(64),
            "cipher",
            Instant.parse("2026-06-01T09:00:00Z"));
    token.revoke(Instant.parse("2026-06-01T10:00:00Z"));
    token.revoke(Instant.parse("2026-06-01T11:00:00Z"));
    assertThat(token.getRevokedAt()).isEqualTo(Instant.parse("2026-06-01T10:00:00Z"));
  }
}
