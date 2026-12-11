package com.awap.organization.application;

import com.awap.organization.domain.AuditRetentionPolicy;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Bounds the platform half of the audit trail (issue #534).
 *
 * <p>Before this job existed, {@code organization_audit_events} had no owner for the rows written
 * before a tenant exists: they were nobody's tenant and therefore nobody's retention. The job
 * deletes {@code scope = 'PLATFORM'} rows older than the configured window and leaves every {@code
 * TENANT} row to that tenant's policy — one predicate, and a test that keeps a tenant row of the
 * same age.
 *
 * <p>The delete runs through {@code awap_purge_platform_audit}: the runtime role holds {@code
 * DELETE} on the table but no DELETE policy, so a direct delete would remove nothing and still look
 * like a successful run.
 */
@Service
public class AuditRetentionScheduler {

  public static final String PURGED_METRIC = "awap.audit.retention.purged";
  public static final String SCOPE_TAG = "scope";
  public static final String PLATFORM_TAG = "PLATFORM";

  private static final Logger log = LoggerFactory.getLogger(AuditRetentionScheduler.class);

  private final OrganizationAuditEventRepository repository;
  private final AuditRetentionPolicy retentionPolicy;
  private final Clock clock;
  private final MeterRegistry meterRegistry;

  @Autowired
  public AuditRetentionScheduler(
      OrganizationAuditEventRepository repository,
      @Value("${awap.audit.platform-retention-days:400}") long platformRetentionDays,
      MeterRegistry meterRegistry) {
    this(
        repository,
        new AuditRetentionPolicy(Duration.ofDays(platformRetentionDays)),
        Clock.systemUTC(),
        meterRegistry);
  }

  AuditRetentionScheduler(
      OrganizationAuditEventRepository repository,
      AuditRetentionPolicy retentionPolicy,
      Clock clock,
      MeterRegistry meterRegistry) {
    this.repository = repository;
    this.retentionPolicy = retentionPolicy;
    this.clock = clock;
    this.meterRegistry = meterRegistry;
  }

  /** Purges platform rows past the window; returns how many were removed. */
  @Scheduled(cron = "0 45 3 * * *")
  @Transactional
  public PurgeResult purgeExpired() {
    Instant now = clock.instant();
    int purged = repository.purgePlatformBefore(offset(retentionPolicy.platformCutoff(now)));
    if (purged > 0) {
      Counter.builder(PURGED_METRIC)
          .tag(SCOPE_TAG, PLATFORM_TAG)
          .register(meterRegistry)
          .increment(purged);
      log.info(
          "Audit retention purged {} platform events older than {} (window: {}).",
          purged,
          retentionPolicy.platformCutoff(now),
          retentionPolicy.platformRetention());
    }
    return new PurgeResult(purged);
  }

  private static OffsetDateTime offset(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  /** Outcome of one purge run. */
  public record PurgeResult(int platformPurged) {}
}
