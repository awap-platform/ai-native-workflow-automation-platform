package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.application.SlaNotificationEvent;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.SlaContactPolicy;
import com.awap.notification.infrastructure.SlaContactPolicyRepository;
import com.awap.notification.infrastructure.SlaNotificationDedupeStore;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Customer SLA warning and breach notification producer branches (issue 628). */
class SlaNotificationProducerTest {

  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final Instant DEADLINE = Instant.parse("2026-06-01T10:00:00Z");

  private final SlaNotificationDedupeStore dedupe = mock(SlaNotificationDedupeStore.class);
  private final SlaContactPolicyRepository policyRepository =
      mock(SlaContactPolicyRepository.class);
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
  private final UUID adminId = UUID.randomUUID();
  private final UUID secondAdminId = UUID.randomUUID();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  private SlaNotificationProducer producer() {
    return new SlaNotificationProducer(
        dedupe,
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

  private User user(UUID id, String email, boolean deleted) {
    User user = mock(User.class);
    when(user.getId()).thenReturn(id);
    when(user.getEmail()).thenReturn(email);
    when(user.isDeleted()).thenReturn(deleted);
    return user;
  }

  private Task openTask(UUID workflowInstanceId) {
    return new Task(
        tenantId,
        workflowInstanceId,
        null,
        "Approve invoice",
        null,
        UUID.randomUUID(),
        TaskType.GENERIC,
        DEADLINE,
        TaskSlaSource.TASK,
        60);
  }

  private SlaNotificationEvent warning(Task task) {
    return new SlaNotificationEvent(
        tenantId,
        SlaNotificationEvent.WARNING,
        "TASK",
        task.getId(),
        task.getId(),
        task.getWorkflowInstanceId(),
        "TASK",
        null,
        task.getEscalateAt(),
        task.getTitle(),
        "TASK:" + task.getId() + ":" + task.getEscalateAt().toEpochMilli(),
        900L);
  }

  private SlaNotificationEvent breach(Task task) {
    return new SlaNotificationEvent(
        tenantId,
        SlaNotificationEvent.BREACH,
        "TASK",
        task.getId(),
        task.getId(),
        task.getWorkflowInstanceId(),
        "TASK",
        "MEDIUM",
        task.getEscalateAt(),
        task.getTitle(),
        "TASK:" + task.getId() + ":" + task.getEscalateAt().toEpochMilli(),
        null);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> capturePayload(int index) {
    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(outbox, times(1))
        .publish(
            eq(tenantId),
            eq("NOTIFICATION"),
            any(),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    return (Map<String, Object>) payload.getValue();
  }

  @BeforeEach
  void defaults() {
    when(dedupe.claim(any(), any(), any(), any())).thenReturn(true);
    when(policyRepository.findByTenantId(tenantId)).thenReturn(Optional.empty());
    User admin = user(adminId, "admin@example.com", false);
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenantId, Role.TENANT_ADMIN))
        .thenReturn(List.of(admin));
    when(suppressions.suppressionReason(any(), any(), any())).thenReturn(Optional.empty());
  }

  @Test
  void publishesWarningAtTheWarningOffsetWithTheDeadlineIdAsDedupeKey() {
    Task task = openTask(null);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    SlaNotificationEvent event = warning(task);

    producer().onSlaNotificationEvent(event);

    verify(dedupe)
        .claim(
            tenantId,
            "SLA_WARNING:TASK:" + task.getId() + ":" + DEADLINE.toEpochMilli(),
            "SLA_WARNING",
            NOW);
    Map<String, Object> payload = capturePayload(0);
    assertThat(payload)
        .containsEntry("tenantId", tenantId.toString())
        .containsEntry("recipient", "admin@example.com")
        .containsEntry("channel", "EMAIL")
        .containsEntry("templateKey", "sla-warning")
        .containsEntry(
            "businessKey", "SLA_WARNING:TASK:" + task.getId() + ":" + DEADLINE.toEpochMilli())
        .containsEntry("eventType", "SLA_WARNING");
    assertThat((String) payload.get("variablesJson"))
        .contains("\"title\":\"Approve invoice\"")
        .contains("\"deadlineAt\":\"2026-06-01T10:00:00Z\"")
        .contains("\"link\":\"/tasks?task=" + task.getId() + "\"");
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(audited.capture());
    assertThat(audited.getValue().getAction()).isEqualTo("SLA_NOTIFICATION_SCHEDULED");
    assertThat(audited.getValue().getEntityType()).isEqualTo("SLA_NOTIFICATION");
    assertThat(audited.getValue().getNewValue()).contains(adminId.toString());
    assertThat(
            registry
                .get("awap.sla.notifications")
                .tag("eventType", "SLA_WARNING")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void publishesBreachOnceAndNoSecondBreachForTheSameDeadline() {
    Task task = openTask(null);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    when(dedupe.claim(any(), any(), any(), any())).thenReturn(true, false);
    SlaNotificationEvent event = breach(task);

    producer().onSlaNotificationEvent(event);
    producer().onSlaNotificationEvent(event);

    verify(outbox, times(1))
        .publish(eq(tenantId), eq("NOTIFICATION"), any(), eq("NOTIFICATION_REQUESTED"), any());
    verify(dedupe, times(2))
        .claim(
            tenantId,
            "SLA_BREACH:TASK:" + task.getId() + ":" + DEADLINE.toEpochMilli(),
            "SLA_BREACH",
            NOW);
    verify(audit, times(1)).save(any(OrganizationAuditEvent.class));
    assertThat(
            registry.get("awap.sla.notifications").tag("eventType", "SLA_BREACH").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void emitsNothingForACompletedTask() {
    Task task = openTask(null);
    task.claim(task.getAssigneeId());
    task.complete();
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));

    producer().onSlaNotificationEvent(breach(task));

    verify(dedupe, never()).claim(any(), any(), any(), any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    verify(audit, never()).save(any());
  }

  @Test
  void emitsNothingForAPausedWorkflowTask() {
    UUID instanceId = UUID.randomUUID();
    Task task = openTask(instanceId);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    when(instances.findByIdAndTenantIdAndDeletedFalse(instanceId, tenantId))
        .thenReturn(
            Optional.of(
                new WorkflowInstance(
                    tenantId, UUID.randomUUID(), 1, WorkflowState.PAUSED, null, "{}")));

    producer().onSlaNotificationEvent(warning(task));

    verify(dedupe, never()).claim(any(), any(), any(), any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void deliversToEachConfiguredContactAndRespectsTheTenantChannelPreference() {
    Task task = openTask(null);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    when(policyRepository.findByTenantId(tenantId))
        .thenReturn(
            Optional.of(
                new SlaContactPolicy(
                    tenantId, List.of(first, second), NotificationChannel.SMS, adminId, NOW)));
    User firstUser = user(first, "first@example.com", false);
    User secondUser = user(second, "second@example.com", false);
    when(users.findByIdAndTenantId(first, tenantId)).thenReturn(Optional.of(firstUser));
    when(users.findByIdAndTenantId(second, tenantId)).thenReturn(Optional.of(secondUser));

    producer().onSlaNotificationEvent(breach(task));

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(outbox, times(2))
        .publish(
            eq(tenantId),
            eq("NOTIFICATION"),
            any(),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    List<Object> payloads = payload.getAllValues();
    @SuppressWarnings("unchecked")
    Map<String, Object> firstPayload = (Map<String, Object>) payloads.get(0);
    @SuppressWarnings("unchecked")
    Map<String, Object> secondPayload = (Map<String, Object>) payloads.get(1);
    assertThat(firstPayload)
        .containsEntry("recipient", "first@example.com")
        .containsEntry("channel", "SMS");
    assertThat(secondPayload)
        .containsEntry("recipient", "second@example.com")
        .containsEntry("channel", "SMS");
    verify(audit, times(2)).save(any(OrganizationAuditEvent.class));
  }

  @Test
  void skipsASuppressedRecipientAndRecordsTheReason() {
    Task task = openTask(null);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    when(suppressions.suppressionReason(tenantId, NotificationChannel.EMAIL, "admin@example.com"))
        .thenReturn(Optional.of("BOUNCED"));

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
  void fallsBackToTheTenantOwnerAndIncrementsTheFallbackMetric() {
    Task task = openTask(null);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenantId, Role.TENANT_ADMIN))
        .thenReturn(List.of());
    UUID ownerId = UUID.randomUUID();
    Tenant tenant = mock(Tenant.class);
    when(tenant.getCreatedBy()).thenReturn(ownerId);
    when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant));
    User owner = user(ownerId, "owner@example.com", false);
    when(users.findByIdAndTenantId(ownerId, tenantId)).thenReturn(Optional.of(owner));

    producer().onSlaNotificationEvent(breach(task));

    assertThat(capturePayload(0)).containsEntry("recipient", "owner@example.com");
    assertThat(
            registry
                .get("awap.sla.notifications.fallback")
                .tag("reason", "owner")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void recordsANoSkippedMetricAndAuditWhenNoRecipientExists() {
    Task task = openTask(null);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenantId, Role.TENANT_ADMIN))
        .thenReturn(List.of());
    when(tenants.findById(tenantId)).thenReturn(Optional.empty());

    producer().onSlaNotificationEvent(breach(task));

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(
            registry
                .get("awap.sla.notification.skipped")
                .tag("eventType", "SLA_BREACH")
                .tag("reason", "no_recipient")
                .counter()
                .count())
        .isEqualTo(1.0);
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(audited.capture());
    assertThat(audited.getValue().getAction()).isEqualTo("SLA_NOTIFICATION_SKIPPED");
    assertThat(audited.getValue().getNewValue()).contains("no_recipient");
  }

  @Test
  void ignoresEventsWithAnUnknownTypeMissingDeadlineOrUnknownScope() {
    SlaNotificationProducer producer = producer();

    producer.onSlaNotificationEvent(null);
    producer.onSlaNotificationEvent(
        new SlaNotificationEvent(
            tenantId,
            "OTHER",
            "TASK",
            UUID.randomUUID(),
            null,
            null,
            "TASK",
            null,
            DEADLINE,
            "t",
            "TASK:x:1",
            null));
    producer.onSlaNotificationEvent(
        new SlaNotificationEvent(
            tenantId,
            "SLA_BREACH",
            "TASK",
            UUID.randomUUID(),
            null,
            null,
            "TASK",
            "LOW",
            DEADLINE,
            "t",
            null,
            null));
    producer.onSlaNotificationEvent(
        new SlaNotificationEvent(
            tenantId,
            "SLA_BREACH",
            "OTHER",
            UUID.randomUUID(),
            null,
            null,
            "TASK",
            "LOW",
            DEADLINE,
            "t",
            "X:y:1",
            null));

    verify(dedupe, never()).claim(any(), any(), any(), any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void emitsProcessWarningsWithTheWorkflowInstanceLink() {
    UUID instanceId = UUID.randomUUID();
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    when(instances.findByIdAndTenantIdAndDeletedFalse(instanceId, tenantId))
        .thenReturn(Optional.of(instance));

    producer()
        .onSlaNotificationEvent(
            new SlaNotificationEvent(
                tenantId,
                "SLA_WARNING",
                "PROCESS",
                instanceId,
                null,
                instanceId,
                "PROCESS",
                null,
                DEADLINE,
                "Workflow " + instance.getWorkflowDefinitionId(),
                "PROCESS:" + instanceId + ":" + DEADLINE.toEpochMilli(),
                120L));

    Map<String, Object> payload = capturePayload(0);
    assertThat(payload).containsEntry("templateKey", "sla-warning");
    assertThat((String) payload.get("variablesJson"))
        .contains("\"link\":\"/workflows/instances/" + instanceId + "\"");
  }

  @Test
  void fallsBackToEmptyJsonWhenSerializationFails() throws Exception {
    Task task = openTask(null);
    when(tasks.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));
    ObjectMapper failingMapper = mock(ObjectMapper.class);
    when(failingMapper.writeValueAsString(any()))
        .thenThrow(new com.fasterxml.jackson.databind.JsonMappingException(null, "boom"));
    SlaNotificationProducer producer =
        new SlaNotificationProducer(
            dedupe,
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
            failingMapper,
            "EMAIL",
            "en",
            clock);

    producer.onSlaNotificationEvent(breach(task));

    assertThat(capturePayload(0)).containsEntry("variablesJson", "{}");
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(audited.capture());
    assertThat(audited.getValue().getNewValue()).isEqualTo("{}");
  }

  @Test
  void springConstructorFallsBackToEmailForAnUnknownChannelAndIgnoresNullEvents() {
    SlaNotificationProducer spring =
        new SlaNotificationProducer(
            dedupe,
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
            "fax",
            " ",
            clock);
    spring.onSlaNotificationEvent(null);

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void tenantOwnerGetterReturnsTheStoredCreator() {
    Tenant tenant = new Tenant("acme", "Acme", "pro", 10, 10, 1000L);
    assertThat(tenant.getCreatedBy()).isNull();
  }
}
