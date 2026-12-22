package com.awap.analytics.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.analytics.domain.SlaMonthlyReport;
import com.awap.analytics.infrastructure.SlaMonthlyReportRepository;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.infrastructure.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Scheduler fan-out, failure isolation, rerun skip and UTC month selection (issue 629). */
class SlaMonthlyReportSchedulerTest {

  private static final Instant NOW = Instant.parse("2026-07-01T01:15:00Z");
  private static final YearMonth JUNE = YearMonth.of(2026, 6);
  private static final UUID FIRST = UUID.randomUUID();
  private static final UUID SECOND = UUID.randomUUID();

  private final SlaMonthlyReportService service = mock(SlaMonthlyReportService.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  @Test
  void generatesOneReportPerActiveTenantForThePreviousUtcMonth() {
    when(service.activeTenantIds()).thenReturn(List.of(FIRST, SECOND));
    SlaMonthlyReportScheduler scheduler = new SlaMonthlyReportScheduler(service, registry, clock);

    scheduler.generateMonthlyReports();

    verify(service).generateForTenant(FIRST, JUNE);
    verify(service).generateForTenant(SECOND, JUNE);
    verify(service).cleanupOldReports();
  }

  @Test
  void recordsAFailureMetricAndContinuesWithOtherTenants() {
    when(service.activeTenantIds()).thenReturn(List.of(FIRST, SECOND));
    doThrow(new IllegalStateException("aggregation failed"))
        .when(service)
        .generateForTenant(FIRST, JUNE);
    SlaMonthlyReportScheduler scheduler = new SlaMonthlyReportScheduler(service, registry, clock);

    scheduler.generateFor(JUNE);

    verify(service).generateForTenant(SECOND, JUNE);
    assertThat(
            registry
                .get(SlaMonthlyReportService.REPORTS_METRIC)
                .tag("result", "failure")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void doesNotRegenerateAnExistingReportAndKeepsItsContent() {
    UUID tenant = UUID.randomUUID();
    SlaMonthlyReport stored =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            tenant,
            "2026-06",
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            Instant.parse("2026-06-15T00:00:00Z"),
            new SlaMonthlyReport.Totals(10, 2, 1),
            0.1,
            List.of(),
            List.of());
    SlaMonthlyReportRepository repository = mock(SlaMonthlyReportRepository.class);
    when(repository.findActiveTenantIds()).thenReturn(List.of(tenant));
    when(repository.findByTenantAndMonth(tenant, JUNE)).thenReturn(Optional.of(stored));
    SlaMonthlyReportService realService =
        new SlaMonthlyReportService(
            repository,
            mock(UserRepository.class),
            mock(OutboxEventPublisher.class),
            registry,
            new ObjectMapper(),
            true,
            24,
            clock);
    SlaMonthlyReportScheduler scheduler =
        new SlaMonthlyReportScheduler(realService, registry, clock);

    scheduler.generateFor(JUNE);

    verify(repository, never()).insertIfAbsent(any());
    verify(repository, never()).countTaskDeadlinesBySource(any(), any(), any());
    assertThat(realService.require(tenant, JUNE)).isEqualTo(stored);
  }
}
