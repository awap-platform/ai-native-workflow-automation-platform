package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.application.SlaNotificationEvent;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.domain.NotificationRetryPolicy;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import com.awap.notification.infrastructure.SlaContactPolicyRepository;
import com.awap.notification.infrastructure.SlaNotificationDedupeStore;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * SLA customer notifications against real PostgreSQL (issue 628): tenant-scoped contact policy,
 * durable per-deadline dedupe, suppression skip with reason, tenant owner fallback and the existing
 * retry/DLQ classification.
 */
@Testcontainers(disabledWithoutDocker = true)
class SlaNotificationIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final Instant DEADLINE = Instant.parse("2026-06-01T10:00:00Z");

  private static JdbcTemplate admin;
  private static SlaContactPolicyRepository policyRepository;
  private static SlaNotificationDedupeStore dedupeStore;

  private final UserRepository users = mock(UserRepository.class);
  private final TenantRepository tenants = mock(TenantRepository.class);
  private final TaskRepository tasks = mock(TaskRepository.class);
  private final WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
  private final NotificationSuppressionStore suppressions =
      mock(NotificationSuppressionStore.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final OrganizationAuditEventRepository audit =
      mock(OrganizationAuditEventRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final UUID tenantId = UUID.randomUUID();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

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
    policyRepository = new SlaContactPolicyRepository(admin);
    dedupeStore = new SlaNotificationDedupeStore(admin);
  }

  @BeforeEach
  void defaults() {
    when(suppressions.suppressionReason(any(), any(), any())).thenReturn(Optional.empty());
  }

  private SlaNotificationProducer producer() {
    return new SlaNotificationProducer(
        dedupeStore,
        policyRepository,
        users,
        tenants,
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
        clock);
  }

  private User user(UUID id, String email) {
    User user = mock(User.class);
    when(user.getId()).thenReturn(id);
    when(user.getEmail()).thenReturn(email);
    when(user.isDeleted()).thenReturn(false);
    return user;
  }

  private Task openTask() {
    Task task =
        new Task(
            tenantId,
            null,
            null,
            "Approve invoice",
            null,
            UUID.randomUUID(),
            TaskType.GENERIC,
            DEADLINE,
            TaskSlaSource.TASK,
            60);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    return task;
  }

  private SlaNotificationEvent breach(Task task) {
    return new SlaNotificationEvent(
        tenantId,
        "SLA_BREACH",
        "TASK",
        task.getId(),
        task.getId(),
        null,
        "TASK",
        "MEDIUM",
        task.getEscalateAt(),
        task.getTitle(),
        "TASK:" + task.getId() + ":" + task.getEscalateAt().toEpochMilli(),
        null);
  }

  @Test
  void deliversToEachConfiguredContactAndRecordsTheAuditEvent() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    User firstUser = user(first, "first@example.com");
    User secondUser = user(second, "second@example.com");
    when(users.findByIdAndTenantId(first, tenantId)).thenReturn(Optional.of(firstUser));
    when(users.findByIdAndTenantId(second, tenantId)).thenReturn(Optional.of(secondUser));
    new SlaContactPolicyService(policyRepository, users, audit, new ObjectMapper(), clock)
        .update(tenantId, UUID.randomUUID(), List.of(first, second), "EMAIL");
    Task task = openTask();

    producer().onSlaNotificationEvent(breach(task));

    verify(outbox, times(2))
        .publish(
            eq(tenantId),
            eq("NOTIFICATION"),
            eq(task.getId()),
            eq("NOTIFICATION_REQUESTED"),
            any());
    verify(audit, times(3)).save(any(OrganizationAuditEvent.class));
    Integer dedupeRows =
        admin.queryForObject(
            "SELECT count(*) FROM sla_notification_dedupes WHERE tenant_id = ?",
            Integer.class,
            tenantId);
    assertThat(dedupeRows).isEqualTo(1);

    // A replayed tick hits the durable dedupe key and emits nothing more.
    producer().onSlaNotificationEvent(breach(task));
    verify(outbox, times(2))
        .publish(eq(tenantId), eq("NOTIFICATION"), any(), eq("NOTIFICATION_REQUESTED"), any());
  }

  @Test
  void deliversWarningsAndBreachesToTenantAdminsWithAuditRows() {
    Task task = openTask();
    User adminRecipient = user(UUID.randomUUID(), "admin@example.com");
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenantId, Role.TENANT_ADMIN))
        .thenReturn(List.of(adminRecipient));
    SlaNotificationProducer producer = producer();

    SlaNotificationEvent warning =
        new SlaNotificationEvent(
            tenantId,
            "SLA_WARNING",
            "TASK",
            task.getId(),
            task.getId(),
            null,
            "TASK",
            null,
            task.getEscalateAt(),
            task.getTitle(),
            "TASK:" + task.getId() + ":" + task.getEscalateAt().toEpochMilli(),
            900L);
    producer.onSlaNotificationEvent(warning);
    producer.onSlaNotificationEvent(breach(task));

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(outbox, times(2))
        .publish(
            eq(tenantId),
            eq("NOTIFICATION"),
            eq(task.getId()),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit, times(2)).save(audited.capture());
    assertThat(audited.getAllValues())
        .extracting(OrganizationAuditEvent::getAction)
        .containsOnly("SLA_NOTIFICATION_SCHEDULED");
    Integer dedupeRows =
        admin.queryForObject(
            "SELECT count(*) FROM sla_notification_dedupes WHERE tenant_id = ?",
            Integer.class,
            tenantId);
    assertThat(dedupeRows).isEqualTo(2);
  }

  @Test
  void skipsASuppressedRecipientAndRecordsTheReason() {
    UUID contact = UUID.randomUUID();
    User blocked = user(contact, "blocked@example.com");
    when(users.findByIdAndTenantId(contact, tenantId)).thenReturn(Optional.of(blocked));
    policyRepository.upsert(
        new com.awap.notification.domain.SlaContactPolicy(
            tenantId, List.of(contact), NotificationChannel.EMAIL, UUID.randomUUID(), NOW));
    when(suppressions.suppressionReason(tenantId, NotificationChannel.EMAIL, "blocked@example.com"))
        .thenReturn(Optional.of("BOUNCED"));
    Task task = openTask();

    producer().onSlaNotificationEvent(breach(task));

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(
            registry
                .get("awap.sla.notification.skipped")
                .tag("eventType", "SLA_BREACH")
                .tag("reason", "suppressed")
                .counter()
                .count())
        .isEqualTo(1.0);
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(audited.capture());
    assertThat(audited.getValue().getAction()).isEqualTo("SLA_NOTIFICATION_SKIPPED");
    assertThat(audited.getValue().getNewValue()).contains("suppressed");
  }

  @Test
  void storesAndReadsAnEmptyContactPolicy() {
    UUID tenant = UUID.randomUUID();
    policyRepository.upsert(
        new com.awap.notification.domain.SlaContactPolicy(
            tenant, List.of(), null, UUID.randomUUID(), NOW));

    com.awap.notification.domain.SlaContactPolicy stored =
        policyRepository.findByTenantId(tenant).orElseThrow();
    assertThat(stored.recipientUserIds()).isEmpty();
    assertThat(stored.channel()).isNull();
    assertThat(stored.updatedAt()).isEqualTo(NOW);
    assertThat(policyRepository.findByTenantId(UUID.randomUUID()).isEmpty()).isTrue();
  }

  @Test
  void fallsBackToTheTenantOwnerAndIncrementsTheFallbackMetricWhenAdminListIsEmpty() {
    Task task = openTask();
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenantId, Role.TENANT_ADMIN))
        .thenReturn(List.of());
    UUID ownerId = UUID.randomUUID();
    Tenant tenant = mock(Tenant.class);
    when(tenant.getCreatedBy()).thenReturn(ownerId);
    when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant));
    User owner = user(ownerId, "owner@example.com");
    when(users.findByIdAndTenantId(ownerId, tenantId)).thenReturn(Optional.of(owner));

    producer().onSlaNotificationEvent(breach(task));

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(outbox)
        .publish(
            eq(tenantId),
            eq("NOTIFICATION"),
            eq(task.getId()),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    @SuppressWarnings("unchecked")
    Map<String, Object> map = (Map<String, Object>) payload.getValue();
    assertThat(map).containsEntry("recipient", "owner@example.com");
    assertThat(
            registry
                .get("awap.sla.notifications.fallback")
                .tag("reason", "owner")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void retriesATransientChannelFailureAndDeadLettersAPermanentOne() {
    UUID tenant = UUID.randomUUID();
    Task task =
        new Task(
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

    DeliveryFixture transientFixture =
        new DeliveryFixture(
            (message) -> {
              throw NotificationDeliveryException.retryable(
                  "PROVIDER_TIMEOUT", "provider timed out");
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
            "SLA_BREACH:TASK:" + task.getId() + ":" + DEADLINE.toEpochMilli(),
            "SLA_BREACH");
    NotificationDelivery retrying = transientFixture.onlyDelivery();
    assertThat(retrying.getStatus()).isEqualTo(NotificationDelivery.RETRYING);
    assertThat(retrying.getAttempts()).isEqualTo(1);
    assertThat(retrying.getNextAttemptAt()).isNotNull();
    verify(transientFixture.outbox, never())
        .publish(eq(tenant), eq("NOTIFICATION"), any(), eq("NOTIFICATION_DLQ"), any());

    DeliveryFixture permanentFixture =
        new DeliveryFixture(
            (message) -> {
              throw NotificationDeliveryException.permanent(
                  "PROVIDER_REJECTED", "mailbox disabled");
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
            "SLA_BREACH:TASK:" + task.getId() + ":" + DEADLINE.toEpochMilli(),
            "SLA_BREACH");
    NotificationDelivery failed = permanentFixture.onlyDelivery();
    assertThat(failed.getStatus()).isEqualTo(NotificationDelivery.FAILED);
    verify(permanentFixture.outbox)
        .publish(eq(tenant), eq("NOTIFICATION"), eq(failed.getId()), eq("NOTIFICATION_DLQ"), any());
  }

  /** Minimal in-memory delivery repository and adapter for the retry/DLQ classification. */
  private static final class DeliveryFixture {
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
      org.mockito.Mockito.when(
              renderer.render(any(UUID.class), anyString(), anyString(), anyString()))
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
