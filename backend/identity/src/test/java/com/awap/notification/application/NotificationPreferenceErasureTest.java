package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.awap.notification.application.NotificationPreferenceService.PreferenceEntry;
import com.awap.notification.infrastructure.NotificationPreferenceRepository;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Cache eviction used by the subject erasure side effects (issue 651). */
class NotificationPreferenceErasureTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

  private final NotificationPreferenceService service =
      new NotificationPreferenceService(
          mock(NotificationPreferenceRepository.class),
          mock(OrganizationAuditEventRepository.class),
          new SimpleMeterRegistry(),
          Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void evictTenantReportsWhetherTheTenantWasCached() {
    assertThat(service.evictTenant(TENANT)).isFalse();

    service.update(TENANT, ACTOR, List.of(new PreferenceEntry("TASK", "SMS", true)));
    assertThat(service.overrides(TENANT)).isEmpty();
    assertThat(service.evictTenant(TENANT)).isTrue();
    assertThat(service.evictTenant(TENANT)).isFalse();
    assertThat(service.evictTenant(UUID.randomUUID())).isFalse();
  }
}
