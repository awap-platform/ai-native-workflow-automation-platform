package com.awap.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.organization.domain.AuditRetentionPolicy;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;

/** The platform half of the audit retention (issue #534). */
class AuditRetentionSchedulerTest {

  private static final Instant NOW = Instant.parse("2026-12-11T03:45:00Z");

  private final OrganizationAuditEventRepository repository =
      mock(OrganizationAuditEventRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final AuditRetentionScheduler scheduler =
      new AuditRetentionScheduler(
          repository,
          new AuditRetentionPolicy(Duration.ofDays(400)),
          Clock.fixed(NOW, ZoneOffset.UTC),
          registry);

  private double purgedCount() {
    var counter = registry.find(AuditRetentionScheduler.PURGED_METRIC).counter();
    return counter == null ? 0.0 : counter.count();
  }

  @Test
  void purgesWithTheCutoffDerivedFromThePolicy() {
    when(repository.purgePlatformBefore(any())).thenReturn(3);

    AuditRetentionScheduler.PurgeResult result = scheduler.purgeExpired();

    ArgumentCaptor<OffsetDateTime> cutoff = ArgumentCaptor.forClass(OffsetDateTime.class);
    verify(repository).purgePlatformBefore(cutoff.capture());
    assertThat(cutoff.getValue().toInstant()).isEqualTo(NOW.minus(Duration.ofDays(400)));
    assertThat(result.platformPurged()).isEqualTo(3);
    assertThat(purgedCount()).isEqualTo(3.0);
  }

  @Test
  void nothingExpiredKeepsTheCounterQuiet() {
    when(repository.purgePlatformBefore(any())).thenReturn(0);

    AuditRetentionScheduler.PurgeResult result = scheduler.purgeExpired();

    assertThat(result.platformPurged()).isZero();
    assertThat(purgedCount()).isZero();
    assertThat(registry.find(AuditRetentionScheduler.PURGED_METRIC).counter()).isNull();
  }

  @Test
  void theCounterIsTaggedWithThePlatformScope() {
    when(repository.purgePlatformBefore(any())).thenReturn(7);

    scheduler.purgeExpired();

    assertThat(
            registry
                .get(AuditRetentionScheduler.PURGED_METRIC)
                .tag(AuditRetentionScheduler.SCOPE_TAG, AuditRetentionScheduler.PLATFORM_TAG)
                .counter()
                .count())
        .isEqualTo(7.0);
  }

  @Test
  void theJobIsWiredToTheNightlyWindowInsideATransaction() throws Exception {
    Method purge = AuditRetentionScheduler.class.getMethod("purgeExpired");

    assertThat(purge.getAnnotation(Scheduled.class).cron()).isEqualTo("0 45 3 * * *");
    assertThat(purge.getAnnotation(Transactional.class)).isNotNull();
  }

  @Test
  void aZeroWindowIsRejectedRatherThanKeepingNothing() {
    assertThatThrownBy(
            () ->
                new AuditRetentionScheduler(
                    repository,
                    new AuditRetentionPolicy(Duration.ZERO),
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    registry))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("positive");
  }

  @Test
  void theDefaultConstructorTakesTheWindowFromConfiguration() {
    AuditRetentionScheduler configured =
        new AuditRetentionScheduler(repository, 400, (MeterRegistry) registry);
    when(repository.purgePlatformBefore(any())).thenReturn(1);

    assertThat(configured.purgeExpired().platformPurged()).isEqualTo(1);
  }
}
