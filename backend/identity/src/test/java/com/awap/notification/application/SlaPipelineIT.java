package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.analytics.application.SlaBreachDetector;
import com.awap.analytics.infrastructure.SlaBreachRepository;
import com.awap.analytics.infrastructure.SlaMonthlyReportRepository;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.application.SlaNotificationEvent;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.domain.NotificationRetryPolicy;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import com.awap.notification.infrastructure.SlaContactPolicyRepository;
import com.awap.notification.infrastructure.SlaNotificationDedupeStore;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.task.application.TaskEscalationScheduler;
import com.awap.task.application.TaskReminderScheduler;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskReminderMarkerStore;
import com.awap.task.infrastructure.TaskRepository;
import com.awap.workflow.domain.ProcessSlaPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Consolidated SLA pipeline proof against real PostgreSQL (issue 631): reminders, warnings,
 * breaches, escalation, dedupe replay, paused workflows, terminal tasks, UTC boundaries and
 * retry/DLQ classification.
 */
@Testcontainers(disabledWithoutDocker = true)
class SlaPipelineIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant DEADLINE = Instant.parse("2026-06-01T10:00:00Z");
  private static JdbcTemplate admin;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    admin =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
  }

  private OutboxEventPublisher recordingOutbox(ObjectMapper mapper, AtomicReference<Integer> row) {
    OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              admin.update(
                  "INSERT INTO outbox_events (id, tenant_id, aggregate_type, aggregate_id,"
                      + " event_type, payload_json, created_at, published)"
                      + " VALUES (?, ?, ?, ?, ?, ?, ?, FALSE)",
                  UUID.randomUUID(),
                  invocation.getArgument(0),
                  invocation.getArgument(1),
                  invocation.getArgument(2),
                  invocation.getArgument(3),
                  mapper.writeValueAsString(invocation.getArgument(4)),
                  Timestamp.from(Instant.parse("2026-06-01T09:45:00Z")));
              if (row != null) {
                row.set(row.get() + 1);
              }
              return null;
            })
        .when(outbox)
        .publish(any(), any(), any(), anyString(), any());
    return outbox;
  }

  private static User adminUser(UUID tenant) {
    User user = mock(User.class);
    when(user.getId()).thenReturn(UUID.randomUUID());
    when(user.getEmail()).thenReturn("admin-" + tenant + "@example.com");
    when(user.isDeleted()).thenReturn(false);
    return user;
  }

  private static Task openTask(UUID tenant) {
    return new Task(
        tenant,
        null,
        null,
        "Approve invoice",
        null,
        UUID.randomUUID(),
        TaskType.GENERIC,
        DEADLINE,
        TaskSlaSource.TASK,
        60);
  }

  private SlaNotificationProducer producer(
      UUID tenant,
      Task task,
      TaskRepository tasks,
      WorkflowInstanceRepository instances,
      MeterRegistry registry,
      OutboxEventPublisher outbox,
      OrganizationAuditEventRepository audit) {
    SlaContactPolicyRepository policies = new SlaContactPolicyRepository(admin);
    SlaNotificationDedupeStore dedupe = new SlaNotificationDedupeStore(admin);
    UserRepository users = mock(UserRepository.class);
    User admin = adminUser(tenant);
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenant, Role.TENANT_ADMIN))
        .thenReturn(List.of(admin));
    NotificationSuppressionStore suppressions = mock(NotificationSuppressionStore.class);
    when(suppressions.suppressionReason(any(), any(), any())).thenReturn(Optional.empty());
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenant))
        .thenReturn(Optional.of(task));
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), any())).thenReturn(Optional.empty());
    return new SlaNotificationProducer(
        dedupe,
        policies,
        users,
        mock(com.awap.identity.infrastructure.TenantRepository.class),
        tasks,
        instances,
        suppressions,
        outbox,
        audit,
        new NotificationEventMatrix(),
        registry,
        new ObjectMapper(),
        "EMAIL",
        "en",
        Clock.fixed(Instant.parse("2026-06-01T09:45:00Z"), ZoneOffset.UTC));
  }

  private static SlaNotificationEvent trigger(Task task, String type, String key) {
    return new SlaNotificationEvent(
        task.getTenantId(),
        type,
        "TASK",
        task.getId(),
        task.getId(),
        null,
        "TASK",
        "MEDIUM",
        task.getEscalateAt(),
        task.getTitle(),
        key,
        null);
  }

  private static SlaBreachDetector detector(
      TaskRepository tasks,
      WorkflowInstanceRepository instances,
      SlaBreachRepository breaches,
      MeterRegistry registry,
      OutboxEventPublisher outbox,
      ApplicationEventPublisher events,
      Instant now) {
    return new SlaBreachDetector(
        tasks, instances, breaches, outbox, registry, events, Clock.fixed(now, ZoneOffset.UTC));
  }

  private static int outboxCount(UUID tenant, String eventType) {
    Integer rows =
        admin.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE tenant_id = ? AND event_type = ?",
            Integer.class,
            tenant,
            eventType);
    return rows == null ? 0 : rows;
  }

  @Test
  void runsTheSlaPipelineThroughWarningBreachAndEscalationWithoutDuplicates() {
    UUID tenant = UUID.randomUUID();
    Task task = openTask(tenant);
    task.scheduleReminders(List.of(5, 15));
    TaskRepository tasks = mock(TaskRepository.class);
    when(tasks.claimDueReminders(any(), any(), anyInt())).thenReturn(List.of(task));
    when(tasks.claimBreachedTasks(any(), any(), anyInt())).thenReturn(List.of(task));
    when(tasks.findDueForEscalation(any(), any())).thenReturn(List.of(task));
    WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
    when(instances.claimBreachedInstances(any(), any(), anyInt())).thenReturn(List.of());
    when(instances.claimWarningInstances(any(), any(), any(), anyInt())).thenReturn(List.of());
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ObjectMapper mapper = new ObjectMapper();
    mapper.findAndRegisterModules();
    OutboxEventPublisher outbox = recordingOutbox(mapper, null);
    OrganizationAuditEventRepository audit = mock(OrganizationAuditEventRepository.class);
    SlaBreachRepository breaches = new SlaBreachRepository(admin);
    SlaNotificationProducer producer =
        producer(tenant, task, tasks, instances, registry, outbox, audit);
    ApplicationEventPublisher events =
        event -> producer.onSlaNotificationEvent((SlaNotificationEvent) event);

    new TaskReminderScheduler(
            tasks,
            new TaskReminderMarkerStore(admin),
            outbox,
            instances,
            registry,
            events,
            Clock.fixed(Instant.parse("2026-06-01T09:45:00Z"), ZoneOffset.UTC))
        .sendDueReminders();
    new TaskEscalationScheduler(tasks, outbox, instances).escalateOverdueTasks();
    detector(
            tasks,
            instances,
            breaches,
            registry,
            outbox,
            events,
            Instant.parse("2026-06-01T10:01:00Z"))
        .detectBreaches();

    assertThat(outboxCount(tenant, "TASK_REMINDER")).isEqualTo(1);
    assertThat(outboxCount(tenant, "TASK_ESCALATION_DUE")).isEqualTo(1);
    assertThat(outboxCount(tenant, "ANALYTICS_EVENT")).isEqualTo(1);
    assertThat(outboxCount(tenant, "NOTIFICATION_REQUESTED")).isEqualTo(2);
    assertThat(count("sla_breaches", tenant)).isEqualTo(1);
    assertThat(count("sla_notification_dedupes", tenant)).isEqualTo(2);
    assertThat(count("task_reminder_sends", tenant)).isEqualTo(1);

    // Replay the warning trigger and re-run the detector: nothing new is emitted.
    producer.onSlaNotificationEvent(
        trigger(task, "SLA_WARNING", "TASK:" + task.getId() + ":" + DEADLINE.toEpochMilli()));
    detector(
            tasks,
            instances,
            breaches,
            registry,
            outbox,
            events,
            Instant.parse("2026-06-01T10:02:00Z"))
        .detectBreaches();
    assertThat(outboxCount(tenant, "NOTIFICATION_REQUESTED")).isEqualTo(2);
    assertThat(outboxCount(tenant, "ANALYTICS_EVENT")).isEqualTo(1);
    assertThat(count("sla_breaches", tenant)).isEqualTo(1);
  }

  @Test
  void pausedWorkflowProducesNoEventsAndResumesWithPreservedDeadline() {
    UUID tenant = UUID.randomUUID();
    UUID definition = UUID.randomUUID();
    WorkflowInstance instance =
        new WorkflowInstance(tenant, definition, 1, WorkflowState.RUNNING, null, "{}");
    instance.applyProcessSla(
        new ProcessSlaPolicy(3600L, List.of(300L)), Instant.parse("2026-06-01T09:00:00Z"));
    instance.pause(Instant.parse("2026-06-01T09:30:00Z"));
    WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
    when(instances.claimBreachedInstances(any(), any(), anyInt())).thenReturn(List.of(instance));
    when(instances.claimWarningInstances(any(), any(), any(), anyInt()))
        .thenReturn(List.of(instance));
    TaskRepository tasks = mock(TaskRepository.class);
    when(tasks.claimBreachedTasks(any(), any(), anyInt())).thenReturn(List.of());
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ObjectMapper mapper = new ObjectMapper();
    mapper.findAndRegisterModules();
    OutboxEventPublisher outbox = recordingOutbox(mapper, null);
    SlaBreachRepository breaches = new SlaBreachRepository(admin);

    detector(
            tasks,
            instances,
            breaches,
            registry,
            outbox,
            mock(ApplicationEventPublisher.class),
            Instant.parse("2026-06-01T10:01:00Z"))
        .detectBreaches();
    assertThat(count("sla_breaches", tenant)).isZero();
    assertThat(outboxCount(tenant, "ANALYTICS_EVENT")).isZero();

    instance.resume(Instant.parse("2026-06-01T09:50:00Z"));
    assertThat(instance.getState()).isEqualTo(WorkflowState.RUNNING);
    assertThat(instance.getSlaDeadlineAt()).isEqualTo(Instant.parse("2026-06-01T10:20:00Z"));
    detector(
            tasks,
            instances,
            breaches,
            registry,
            outbox,
            mock(ApplicationEventPublisher.class),
            Instant.parse("2026-06-01T10:21:00Z"))
        .detectBreaches();
    assertThat(count("sla_breaches", tenant)).isEqualTo(1);
    assertThat(outboxCount(tenant, "ANALYTICS_EVENT")).isEqualTo(1);
  }

  @Test
  void terminalTaskBeforeTheDeadlineEmitsNoBreach() {
    UUID tenant = UUID.randomUUID();
    Task task = openTask(tenant);
    task.complete();
    TaskRepository tasks = mock(TaskRepository.class);
    when(tasks.claimBreachedTasks(any(), any(), anyInt())).thenReturn(List.of(task));
    WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
    when(instances.claimBreachedInstances(any(), any(), anyInt())).thenReturn(List.of());
    when(instances.claimWarningInstances(any(), any(), any(), anyInt())).thenReturn(List.of());
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
    ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    detector(
            tasks,
            instances,
            new SlaBreachRepository(admin),
            registry,
            outbox,
            events,
            Instant.parse("2026-06-01T10:05:00Z"))
        .detectBreaches();

    assertThat(count("sla_breaches", tenant)).isZero();
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    verify(events, never()).publishEvent(any());
    assertThat(registry.find("awap.sla.breaches").counters()).isEmpty();
  }

  @Test
  void utcMonthBoundariesIncludeOnlyRowsInsideTheHalfOpenRange() {
    UUID tenant = UUID.randomUUID();
    insertTaskDeadline(tenant, Instant.parse("2026-06-01T00:00:00Z"));
    insertTaskDeadline(tenant, Instant.parse("2026-06-30T23:59:59Z"));
    insertTaskDeadline(tenant, Instant.parse("2026-07-01T00:00:00Z"));
    insertTaskDeadline(UUID.randomUUID(), Instant.parse("2026-06-15T12:00:00Z"));
    ObjectMapper mapper = new ObjectMapper();
    SlaMonthlyReportRepository reports = new SlaMonthlyReportRepository(admin, mapper);

    List<SlaMonthlyReportRepository.SourceCount> june =
        reports.countTaskDeadlinesBySource(
            tenant, Instant.parse("2026-06-01T00:00:00Z"), Instant.parse("2026-07-01T00:00:00Z"));
    List<SlaMonthlyReportRepository.SourceCount> july =
        reports.countTaskDeadlinesBySource(
            tenant, Instant.parse("2026-07-01T00:00:00Z"), Instant.parse("2026-08-01T00:00:00Z"));

    assertThat(june).singleElement().satisfies(row -> assertThat(row.total()).isEqualTo(2));
    assertThat(july).singleElement().satisfies(row -> assertThat(row.total()).isEqualTo(1));
  }

  @Test
  void notificationAdapterFailureRetriesAndDeadLettersPermanentlyWithVisibleMetrics() {
    UUID tenant = UUID.randomUUID();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    DeliveryFixture transientFixture =
        new DeliveryFixture(
            message -> {
              throw NotificationDeliveryException.retryable("PROVIDER_TIMEOUT", "timed out");
            });
    transientFixture
        .service(registry)
        .send(
            tenant,
            "admin@example.com",
            NotificationChannel.EMAIL,
            "sla-breach",
            "en",
            "{\"title\":\"Approve invoice\"}",
            null,
            "SLA_BREACH:pipe:1",
            "SLA_BREACH");
    NotificationDelivery retrying = transientFixture.onlyDelivery();
    assertThat(retrying.getStatus()).isEqualTo(NotificationDelivery.RETRYING);
    assertThat(retrying.getNextAttemptAt()).isNotNull();
    assertThat(registry.get("awap.notification.attempts").tag("result", "failed").counter().count())
        .isEqualTo(1.0);

    DeliveryFixture permanentFixture =
        new DeliveryFixture(
            message -> {
              throw NotificationDeliveryException.permanent("PROVIDER_REJECTED", "rejected");
            });
    permanentFixture
        .service(registry)
        .send(
            tenant,
            "blocked@example.com",
            NotificationChannel.EMAIL,
            "sla-breach",
            "en",
            "{\"title\":\"Approve invoice\"}",
            null,
            "SLA_BREACH:pipe:2",
            "SLA_BREACH");
    NotificationDelivery failed = permanentFixture.onlyDelivery();
    assertThat(failed.getStatus()).isEqualTo(NotificationDelivery.FAILED);
    verify(permanentFixture.outbox)
        .publish(eq(tenant), eq("NOTIFICATION"), eq(failed.getId()), eq("NOTIFICATION_DLQ"), any());
  }

  private static void insertTaskDeadline(UUID tenant, Instant deadline) {
    admin.update(
        "INSERT INTO tasks (id, tenant_id, title, status, version, created_at, updated_at,"
            + " deleted, escalate_at, sla_source, sla_target_minutes)"
            + " VALUES (?, ?, 'Boundary task', 'OPEN', 0, ?, ?, FALSE, ?, 'TASK', 60)",
        UUID.randomUUID(),
        tenant,
        Timestamp.from(deadline),
        Timestamp.from(deadline),
        Timestamp.from(deadline));
  }

  private static int count(String table, UUID tenant) {
    Integer rows =
        admin.queryForObject(
            "SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, tenant);
    return rows == null ? 0 : rows;
  }

  private static final class DeliveryFixture {
    private static final Instant NOW = Instant.parse("2026-06-01T09:45:00Z");
    private final Map<String, NotificationDelivery> rows = new HashMap<>();
    private final NotificationDeliveryRepository repository =
        mock(NotificationDeliveryRepository.class);
    private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
    private final NotificationTemplateRenderer renderer = mock(NotificationTemplateRenderer.class);
    private final NotificationChannelAdapter adapter;

    DeliveryFixture(java.util.function.Function<NotificationMessage, String> dispatch) {
      this.adapter =
          new NotificationChannelAdapter() {
            @Override
            public NotificationChannel channel() {
              return NotificationChannel.EMAIL;
            }

            @Override
            public String dispatch(NotificationMessage message) {
              return dispatch.apply(message);
            }
          };
      when(repository.save(any(NotificationDelivery.class)))
          .thenAnswer(
              invocation -> {
                NotificationDelivery delivery = invocation.getArgument(0);
                rows.put(delivery.getDedupeKey(), delivery);
                return delivery;
              });
      when(repository.findByTenantIdAndDedupeKey(any(), anyString()))
          .thenAnswer(invocation -> Optional.ofNullable(rows.get(invocation.getArgument(1))));
      when(renderer.render(any(UUID.class), anyString(), anyString(), anyString()))
          .thenReturn(
              new NotificationTemplateRenderer.RenderedNotificationTemplate(
                  "SLA", "Rendered body"));
    }

    NotificationService service(MeterRegistry registry) {
      return new NotificationService(
          List.of(adapter),
          renderer,
          outbox,
          repository,
          NotificationRetryPolicy.defaults(),
          262_144,
          60_000L,
          Clock.fixed(NOW, ZoneOffset.UTC),
          registry,
          new NotificationDedupeKeyFactory(),
          new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
          null,
          null,
          null,
          null);
    }

    NotificationDelivery onlyDelivery() {
      assertThat(rows).hasSize(1);
      return rows.values().iterator().next();
    }
  }
}
