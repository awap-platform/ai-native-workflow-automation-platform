package com.awap.analytics.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.analytics.application.AnalyticsEventSink;
import com.awap.analytics.application.AnalyticsService;
import com.awap.analytics.domain.AnalyticsEventType;
import com.awap.analytics.domain.SlaBreachRecord;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the V75 breach schema, the per-deadline unique key, UTC half-open report ranges, tenant
 * isolation, atomic breach+outbox persistence and sink-failure retention (issue 627).
 */
@Testcontainers(disabledWithoutDocker = true)
class SlaBreachIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant FROM = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant TO = Instant.parse("2026-06-02T00:00:00Z");

  private static DriverManagerDataSource dataSource;
  private static JdbcTemplate admin;
  private static SlaBreachRepository repository;
  private static TransactionTemplate transactions;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    admin = new JdbcTemplate(dataSource);
    repository = new SlaBreachRepository(admin);
    transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  private SlaBreachRecord breach(UUID tenantId, String key, Instant detectedAt) {
    UUID subject = UUID.randomUUID();
    return new SlaBreachRecord(
        UUID.randomUUID(),
        tenantId,
        key,
        "TASK",
        subject,
        subject,
        UUID.randomUUID(),
        "TASK",
        "MEDIUM",
        300L,
        detectedAt.minusSeconds(120),
        detectedAt,
        120_000L);
  }

  private void insertOutbox(UUID tenantId, UUID aggregateId, Instant createdAt) {
    admin.update(
        "INSERT INTO outbox_events (id, tenant_id, aggregate_type, aggregate_id, event_type,"
            + " payload_json, created_at, published)"
            + " VALUES (?, ?, 'TASK', ?, 'ANALYTICS_EVENT', '{}', ?, FALSE)",
        UUID.randomUUID(),
        tenantId,
        aggregateId,
        Timestamp.from(createdAt));
  }

  @Test
  void addsBreachColumnsUniqueKeyIndexAndForcedRls() {
    List<String> columns =
        admin.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_name = 'sla_breaches'",
            String.class);
    assertThat(columns)
        .contains(
            "tenant_id",
            "breach_key",
            "scope",
            "subject_id",
            "task_id",
            "workflow_instance_id",
            "source",
            "severity",
            "target_seconds",
            "deadline_at",
            "detected_at",
            "overdue_ms");

    Boolean uniqueKey =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'uq_sla_breaches_key')",
            Boolean.class);
    assertThat(uniqueKey).isTrue();
    Boolean index =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_indexes WHERE indexname = 'idx_sla_breaches_tenant_detected')",
            Boolean.class);
    assertThat(index).isTrue();
    Boolean rls =
        admin.queryForObject(
            "SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE relname = 'sla_breaches'",
            Boolean.class);
    assertThat(rls).isTrue();
  }

  @Test
  void recordsOneBreachPerDeadlineAndFiltersUtcHalfOpenRanges() {
    UUID tenant = UUID.randomUUID();
    UUID otherTenant = UUID.randomUUID();
    SlaBreachRecord atFrom =
        breach(tenant, "TASK:" + UUID.randomUUID() + ":" + FROM.toEpochMilli(), FROM);
    SlaBreachRecord inside =
        breach(tenant, "TASK:" + UUID.randomUUID() + ":1", Instant.parse("2026-06-01T12:00:00Z"));
    SlaBreachRecord atTo =
        breach(tenant, "TASK:" + UUID.randomUUID() + ":" + TO.toEpochMilli(), TO);
    SlaBreachRecord beforeFrom =
        breach(tenant, "TASK:" + UUID.randomUUID() + ":-1", FROM.minusSeconds(1));

    assertThat(repository.record(atFrom)).isTrue();
    assertThat(repository.record(atFrom)).isFalse();
    assertThat(repository.record(inside)).isTrue();
    assertThat(repository.record(atTo)).isTrue();
    assertThat(repository.record(beforeFrom)).isTrue();
    assertThat(repository.record(breach(otherTenant, "TASK:other:1", inside.detectedAt())))
        .isTrue();

    List<SlaBreachRecord> rows = repository.findReport(tenant, FROM, TO, 100);
    assertThat(rows).extracting(SlaBreachRecord::id).containsExactly(atFrom.id(), inside.id());
    assertThat(repository.countReport(tenant, FROM, TO)).isEqualTo(2L);
    assertThat(repository.countReport(otherTenant, FROM, TO)).isEqualTo(1L);
    assertThat(repository.findReport(tenant, FROM, TO, 1)).hasSize(1);

    List<SlaBreachRecord> streamed = new ArrayList<>();
    repository.streamReport(tenant, FROM, TO, 100, streamed::add);
    assertThat(streamed).extracting(SlaBreachRecord::id).containsExactly(atFrom.id(), inside.id());
    Integer duplicates =
        admin.queryForObject(
            "SELECT count(*) FROM sla_breaches WHERE id = ?", Integer.class, atFrom.id());
    assertThat(duplicates).isEqualTo(1);
  }

  @Test
  void persistsTheBreachRowAndOutboxEventAtomicallyAndRetriesWithoutDuplicates() {
    UUID tenant = UUID.randomUUID();
    SlaBreachRecord record =
        breach(tenant, "TASK:atomic:" + UUID.randomUUID(), FROM.plusSeconds(60));

    assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      assertThat(repository.record(record)).isTrue();
                      insertOutbox(tenant, record.subjectId(), record.detectedAt());
                      throw new IllegalStateException("rollback the tick");
                    }))
        .isInstanceOf(IllegalStateException.class);

    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM sla_breaches WHERE tenant_id = ?", Integer.class, tenant))
        .isZero();
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ?",
                Integer.class,
                record.subjectId()))
        .isZero();

    transactions.executeWithoutResult(
        status -> {
          assertThat(repository.record(record)).isTrue();
          insertOutbox(tenant, record.subjectId(), record.detectedAt());
        });
    // A replayed tick hits the unique key and adds no second row or outbox event.
    transactions.executeWithoutResult(
        status -> {
          assertThat(repository.record(record)).isFalse();
        });

    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM sla_breaches WHERE tenant_id = ?", Integer.class, tenant))
        .isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ?",
                Integer.class,
                record.subjectId()))
        .isEqualTo(1);
  }

  @Test
  void keepsTheBreachRowWhenTheAnalyticsSinkThrowsAndLeavesTheEventForRetry() {
    UUID tenant = UUID.randomUUID();
    SlaBreachRecord record =
        breach(tenant, "TASK:sink:" + UUID.randomUUID(), FROM.plusSeconds(120));
    assertThat(repository.record(record)).isTrue();
    insertOutbox(tenant, record.subjectId(), record.detectedAt());

    AnalyticsEventSink failingSink =
        document -> {
          throw new IllegalStateException("opensearch unavailable");
        };
    AnalyticsService service =
        new AnalyticsService(new SimpleMeterRegistry(), null, failingSink, null);

    assertThatThrownBy(
            () ->
                service.record(
                    tenant,
                    AnalyticsEventType.SLA_BREACHED,
                    record.workflowInstanceId(),
                    record.taskId(),
                    null,
                    record.overdueMs()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("opensearch unavailable");

    Integer breachRows =
        admin.queryForObject(
            "SELECT count(*) FROM sla_breaches WHERE id = ?", Integer.class, record.id());
    assertThat(breachRows).isEqualTo(1);
    List<Map<String, Object>> pending =
        admin.queryForList(
            "SELECT payload_json FROM outbox_events WHERE aggregate_id = ? AND published = FALSE",
            record.subjectId());
    assertThat(pending).hasSize(1);

    // The outbox row is still unpublished for the relay retry; once the sink recovers the retry
    // records the event and the breach row stays single.
    java.util.concurrent.atomic.AtomicInteger attempts =
        new java.util.concurrent.atomic.AtomicInteger();
    AnalyticsEventSink recoveringSink =
        document -> {
          if (attempts.getAndIncrement() == 0) {
            throw new IllegalStateException("transient provider error");
          }
        };
    AnalyticsService retrying =
        new AnalyticsService(new SimpleMeterRegistry(), null, recoveringSink, null);
    assertThatThrownBy(
            () ->
                retrying.record(
                    tenant,
                    AnalyticsEventType.SLA_BREACHED,
                    record.workflowInstanceId(),
                    record.taskId(),
                    null,
                    record.overdueMs()))
        .isInstanceOf(IllegalStateException.class);
    retrying.record(
        tenant,
        AnalyticsEventType.SLA_BREACHED,
        record.workflowInstanceId(),
        record.taskId(),
        null,
        record.overdueMs());
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM sla_breaches WHERE id = ?", Integer.class, record.id()))
        .isEqualTo(1);
  }
}
