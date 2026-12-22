package com.awap.analytics.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.analytics.domain.AnalyticsEventType;
import com.awap.analytics.domain.SlaBreachRecord;
import com.awap.analytics.infrastructure.SlaBreachRepository;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the breach detector writes one durable breach row and one outbox event atomically against
 * real PostgreSQL, ignores re-detected deadlines, and keeps the row when the analytics sink fails
 * (issue 631).
 */
@Testcontainers(disabledWithoutDocker = true)
class SlaBreachDetectorIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static JdbcTemplate admin;
  private static SlaBreachRepository breachRepository;
  private static TransactionTemplate transactions;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    admin = new JdbcTemplate(dataSource);
    breachRepository = new SlaBreachRepository(admin);
    transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  private static Task openTask(UUID tenantId, Instant deadline, Instant now) {
    Task task =
        new Task(
            tenantId,
            null,
            null,
            "Approve invoice",
            null,
            UUID.randomUUID(),
            TaskType.GENERIC,
            deadline,
            TaskSlaSource.TASK,
            60);
    return task;
  }

  private static SlaBreachDetector detector(
      Task task,
      OutboxEventPublisher outbox,
      SimpleMeterRegistry registry,
      ApplicationEventPublisher events,
      Instant now) {
    TaskRepository tasks = mock(TaskRepository.class);
    when(tasks.claimBreachedTasks(any(), any(), anyInt())).thenReturn(List.of(task));
    WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
    when(instances.claimBreachedInstances(any(), any(), anyInt())).thenReturn(List.of());
    when(instances.claimWarningInstances(any(), any(), any(), anyInt())).thenReturn(List.of());
    return new SlaBreachDetector(
        tasks,
        instances,
        breachRepository,
        outbox,
        registry,
        events,
        Clock.fixed(now, ZoneOffset.UTC));
  }

  private static void insertOutbox(UUID tenantId, UUID aggregateId, String eventType) {
    admin.update(
        "INSERT INTO outbox_events (id, tenant_id, aggregate_type, aggregate_id, event_type,"
            + " payload_json, created_at, published) VALUES (?, ?, 'TASK', ?, ?, '{}', ?, FALSE)",
        UUID.randomUUID(),
        tenantId,
        aggregateId,
        eventType,
        Timestamp.from(Instant.parse("2026-06-01T10:01:00Z")));
  }

  @Test
  void insertsTheUniqueBreachRowAndOutboxEventInOneTransaction() {
    UUID tenantId = UUID.randomUUID();
    Task task =
        openTask(
            tenantId, Instant.parse("2026-06-01T10:00:00Z"), Instant.parse("2026-06-01T10:01:00Z"));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              insertOutbox(tenantId, invocation.getArgument(2), invocation.getArgument(3));
              return null;
            })
        .when(outbox)
        .publish(any(), any(), any(), anyString(), any());
    ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    Instant now = Instant.parse("2026-06-01T10:01:00Z");

    assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      detector(task, outbox, registry, events, now).detectBreaches();
                      throw new IllegalStateException("rollback the tick");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(count("sla_breaches", tenantId)).isZero();
    assertThat(count("outbox_events", tenantId)).isZero();

    registry.clear();
    transactions.executeWithoutResult(
        status -> detector(task, outbox, registry, events, now).detectBreaches());
    assertThat(count("sla_breaches", tenantId)).isEqualTo(1);
    assertThat(count("outbox_events", tenantId)).isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT event_type FROM outbox_events WHERE tenant_id = ?", String.class, tenantId))
        .isEqualTo("ANALYTICS_EVENT");

    // A replayed tick hits the unique breach key and records no second row or event.
    detector(task, outbox, registry, events, now).detectBreaches();
    assertThat(count("sla_breaches", tenantId)).isEqualTo(1);
    assertThat(count("outbox_events", tenantId)).isEqualTo(1);
    assertThat(registry.get("awap.sla.breaches").counter().count()).isEqualTo(1.0);
  }

  @Test
  void keepsTheBreachRowAndLeavesTheEventForRetryWhenTheAnalyticsSinkFails() {
    UUID tenantId = UUID.randomUUID();
    Instant now = Instant.parse("2026-06-01T10:02:00Z");
    Task task = openTask(tenantId, Instant.parse("2026-06-01T10:00:00Z"), now);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              insertOutbox(tenantId, invocation.getArgument(2), invocation.getArgument(3));
              return null;
            })
        .when(outbox)
        .publish(any(), any(), any(), anyString(), any());
    SlaBreachDetector detector =
        detector(task, outbox, registry, mock(ApplicationEventPublisher.class), now);
    detector.detectBreaches();

    SlaBreachRecord breach =
        breachRepository
            .findReport(
                tenantId,
                Instant.parse("2026-06-01T00:00:00Z"),
                Instant.parse("2026-06-02T00:00:00Z"),
                10)
            .getFirst();
    AnalyticsEventSink failingSink =
        document -> {
          throw new IllegalStateException("opensearch unavailable");
        };
    AnalyticsService analytics = new AnalyticsService(registry, null, failingSink, null);
    assertThatThrownBy(
            () ->
                analytics.record(
                    tenantId,
                    AnalyticsEventType.SLA_BREACHED,
                    breach.workflowInstanceId(),
                    breach.taskId(),
                    null,
                    breach.overdueMs()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("opensearch unavailable");

    assertThat(count("sla_breaches", tenantId)).isEqualTo(1);
    Integer pending =
        admin.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND published = FALSE",
            Integer.class,
            tenantId);
    assertThat(pending).isEqualTo(1);
  }

  private static int count(String table, UUID tenantId) {
    Integer rows =
        admin.queryForObject(
            "SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, tenantId);
    return rows == null ? 0 : rows;
  }
}
