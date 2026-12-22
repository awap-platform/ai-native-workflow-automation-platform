package com.awap.analytics.application;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.YearMonth;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Generates one monthly SLA report per active tenant for the previous UTC calendar month (issue
 * 629). A failure for one tenant is counted and logged, then the loop continues with the remaining
 * tenants. Existing reports are returned unchanged by the service, so reruns are idempotent.
 */
@Service
public class SlaMonthlyReportScheduler {

  private static final Logger log = LoggerFactory.getLogger(SlaMonthlyReportScheduler.class);

  private final SlaMonthlyReportService service;
  private final MeterRegistry meterRegistry;
  private final Clock clock;

  @Autowired
  public SlaMonthlyReportScheduler(SlaMonthlyReportService service, MeterRegistry meterRegistry) {
    this(service, meterRegistry, Clock.systemUTC());
  }

  SlaMonthlyReportScheduler(
      SlaMonthlyReportService service, MeterRegistry meterRegistry, Clock clock) {
    this.service = service;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
  }

  @Scheduled(cron = "${awap.sla.monthly-report-cron:0 15 1 1 * *}")
  public void generateMonthlyReports() {
    YearMonth previous = YearMonth.now(clock).minusMonths(1);
    generateFor(previous);
    service.cleanupOldReports();
  }

  /** Generates the report for every active tenant, isolating per-tenant failures. */
  public void generateFor(YearMonth month) {
    for (UUID tenantId : service.activeTenantIds()) {
      try {
        service.generateForTenant(tenantId, month);
      } catch (RuntimeException ex) {
        meterRegistry
            .counter(SlaMonthlyReportService.REPORTS_METRIC, "result", "failure")
            .increment();
        log.warn(
            "Monthly SLA report generation failed for tenant {} month {}: {}",
            tenantId,
            month,
            ex.getMessage());
      }
    }
  }
}
