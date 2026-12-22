package com.awap.notification.application;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.application.SlaNotificationEvent;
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
import com.awap.task.domain.TaskStatus;
import com.awap.task.infrastructure.TaskRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Turns SLA warning and breach triggers into customer notifications (issue 628).
 *
 * <p>The producer resolves recipients from the tenant contact policy (configured contacts, then
 * tenant admins, then the tenant owner with a fallback metric), skips suppressed recipients with an
 * explicit audit reason, claims one durable per-deadline dedupe marker and writes one {@code
 * NOTIFICATION_REQUESTED} outbox row per recipient. Delivery then uses the existing notification
 * producer retry and DLQ pipeline. Every scheduled and skipped notification leaves an audit event;
 * template variables carry only the safe task/workflow reference, title, deadline and link.
 */
@Service
public class SlaNotificationProducer {

  static final String SCHEDULED_METRIC = "awap.sla.notifications";
  static final String SKIPPED_METRIC = "awap.sla.notification.skipped";
  static final String FALLBACK_METRIC = "awap.sla.notifications.fallback";
  static final String AUDIT_ENTITY_TYPE = "SLA_NOTIFICATION";
  static final String AUDIT_SCHEDULED = "SLA_NOTIFICATION_SCHEDULED";
  static final String AUDIT_SKIPPED = "SLA_NOTIFICATION_SKIPPED";

  private static final Logger log = LoggerFactory.getLogger(SlaNotificationProducer.class);

  private final SlaNotificationDedupeStore dedupeStore;
  private final SlaContactPolicyRepository policyRepository;
  private final UserRepository userRepository;
  private final TenantRepository tenantRepository;
  private final TaskRepository taskRepository;
  private final WorkflowInstanceRepository workflowInstanceRepository;
  private final NotificationSuppressionStore suppressionStore;
  private final OutboxEventPublisher outboxEventPublisher;
  private final OrganizationAuditEventRepository auditRepository;
  private final NotificationEventMatrix matrix;
  private final MeterRegistry meterRegistry;
  private final ObjectMapper objectMapper;
  private final NotificationChannel defaultChannel;
  private final String defaultLocale;
  private final Clock clock;

  @Autowired
  public SlaNotificationProducer(
      SlaNotificationDedupeStore dedupeStore,
      SlaContactPolicyRepository policyRepository,
      UserRepository userRepository,
      TenantRepository tenantRepository,
      TaskRepository taskRepository,
      WorkflowInstanceRepository workflowInstanceRepository,
      NotificationSuppressionStore suppressionStore,
      OutboxEventPublisher outboxEventPublisher,
      OrganizationAuditEventRepository auditRepository,
      NotificationEventMatrix matrix,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper,
      @Value("${awap.notification.default-channel:EMAIL}") String channel,
      @Value("${awap.notification.default-locale:en}") String locale) {
    this(
        dedupeStore,
        policyRepository,
        userRepository,
        tenantRepository,
        taskRepository,
        workflowInstanceRepository,
        suppressionStore,
        outboxEventPublisher,
        auditRepository,
        matrix,
        meterRegistry,
        objectMapper,
        channel,
        locale,
        Clock.systemUTC());
  }

  SlaNotificationProducer(
      SlaNotificationDedupeStore dedupeStore,
      SlaContactPolicyRepository policyRepository,
      UserRepository userRepository,
      TenantRepository tenantRepository,
      TaskRepository taskRepository,
      WorkflowInstanceRepository workflowInstanceRepository,
      NotificationSuppressionStore suppressionStore,
      OutboxEventPublisher outboxEventPublisher,
      OrganizationAuditEventRepository auditRepository,
      NotificationEventMatrix matrix,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper,
      String channel,
      String locale,
      Clock clock) {
    this.dedupeStore = dedupeStore;
    this.policyRepository = policyRepository;
    this.userRepository = userRepository;
    this.tenantRepository = tenantRepository;
    this.taskRepository = taskRepository;
    this.workflowInstanceRepository = workflowInstanceRepository;
    this.suppressionStore = suppressionStore;
    this.outboxEventPublisher = outboxEventPublisher;
    this.auditRepository = auditRepository;
    this.matrix = matrix;
    this.meterRegistry = meterRegistry;
    this.objectMapper = objectMapper;
    this.defaultChannel = parseChannel(channel);
    this.defaultLocale = locale == null || locale.isBlank() ? "en" : locale.trim();
    this.clock = clock;
  }

  /** Handles a warning or breach trigger published by the detectors. */
  @EventListener
  public void onSlaNotificationEvent(SlaNotificationEvent event) {
    if (event == null || event.deadlineId() == null || event.deadlineAt() == null) {
      return;
    }
    if (!SlaNotificationEvent.WARNING.equals(event.eventType())
        && !SlaNotificationEvent.BREACH.equals(event.eventType())) {
      return;
    }
    if (!contextIsOpen(event)) {
      return;
    }
    Instant now = clock.instant();
    if (!dedupeStore.claim(event.tenantId(), event.dedupeKey(), event.eventType(), now)) {
      return;
    }
    Recipients resolution = resolveRecipients(event.tenantId());
    if (resolution.users().isEmpty()) {
      recordSkipped(event, "no_recipient");
      audit(event, AUDIT_SKIPPED, null, "no_recipient");
      log.warn(
          "No SLA notification recipient for tenant {} event {} on {}; skipping.",
          event.tenantId(),
          event.eventType(),
          event.subjectId());
      return;
    }
    NotificationChannel channel = resolveChannel(resolution.policy());
    String templateKey = matrix.templateKeyFor(event.eventType());
    String variablesJson = variablesJson(event);
    for (Recipient recipient : resolution.users()) {
      String address =
          channel == NotificationChannel.PUSH ? recipient.userId().toString() : recipient.email();
      if (suppressionStore != null
          && suppressionStore.suppressionReason(event.tenantId(), channel, address).isPresent()) {
        recordSkipped(event, "suppressed");
        audit(event, AUDIT_SKIPPED, recipient.userId(), "suppressed");
        log.info(
            "Suppressed SLA recipient {} for tenant {} event {}; skipping.",
            recipient.userId(),
            event.tenantId(),
            event.eventType());
        continue;
      }
      publishRequest(event, address, channel, templateKey, variablesJson);
      audit(event, AUDIT_SCHEDULED, recipient.userId(), null);
      meterRegistry
          .counter(SCHEDULED_METRIC, "eventType", event.eventType(), "result", "scheduled")
          .increment();
    }
  }

  private void publishRequest(
      SlaNotificationEvent event,
      String recipientEmail,
      NotificationChannel channel,
      String templateKey,
      String variablesJson) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tenantId", event.tenantId().toString());
    payload.put("recipient", recipientEmail);
    payload.put("channel", channel.name());
    payload.put("templateKey", templateKey);
    payload.put("locale", defaultLocale);
    payload.put("variablesJson", variablesJson);
    payload.put("businessKey", event.dedupeKey());
    payload.put("eventType", event.eventType());
    outboxEventPublisher.publish(
        event.tenantId(), "NOTIFICATION", event.subjectId(), "NOTIFICATION_REQUESTED", payload);
  }

  private String variablesJson(SlaNotificationEvent event) {
    Map<String, String> variables = new LinkedHashMap<>();
    variables.put("title", event.title() == null ? "" : event.title());
    variables.put("deadlineAt", event.deadlineAt().toString());
    variables.put(
        "link",
        "PROCESS".equals(event.scope())
            ? "/workflows/instances/" + event.subjectId()
            : "/tasks?task=" + event.subjectId());
    try {
      return objectMapper.writeValueAsString(variables);
    } catch (JsonProcessingException ex) {
      return "{}";
    }
  }

  private boolean contextIsOpen(SlaNotificationEvent event) {
    if ("PROCESS".equals(event.scope())) {
      return workflowInstanceRepository
          .findByIdAndTenantIdAndDeletedFalse(event.subjectId(), event.tenantId())
          .filter(instance -> instance.getState() != WorkflowState.PAUSED)
          .filter(instance -> !isTerminal(instance.getState()))
          .isPresent();
    }
    if ("TASK".equals(event.scope())) {
      UUID taskId = event.taskId() == null ? event.subjectId() : event.taskId();
      Optional<Task> task =
          taskRepository.findByIdAndTenantIdAndDeletedFalse(taskId, event.tenantId());
      if (task.isEmpty() || isTerminal(task.get().getStatus())) {
        return false;
      }
      UUID workflowInstanceId = task.get().getWorkflowInstanceId();
      if (workflowInstanceId == null) {
        return true;
      }
      return workflowInstanceRepository
          .findByIdAndTenantIdAndDeletedFalse(workflowInstanceId, event.tenantId())
          .map(instance -> instance.getState() != WorkflowState.PAUSED)
          .orElse(true);
    }
    return false;
  }

  private Recipients resolveRecipients(UUID tenantId) {
    Optional<SlaContactPolicy> policy = policyRepository.findByTenantId(tenantId);
    List<Recipient> configured =
        policy.map(value -> resolveIds(tenantId, value.recipientUserIds())).orElse(List.of());
    if (!configured.isEmpty()) {
      return new Recipients(policy.orElse(null), configured);
    }
    List<Recipient> admins =
        userRepository
            .findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenantId, Role.TENANT_ADMIN)
            .stream()
            .filter(SlaNotificationProducer::deliverable)
            .map(user -> new Recipient(user.getId(), user.getEmail()))
            .toList();
    if (!admins.isEmpty()) {
      return new Recipients(policy.orElse(null), admins);
    }
    Optional<Recipient> owner =
        tenantRepository
            .findById(tenantId)
            .map(Tenant::getCreatedBy)
            .flatMap(ownerId -> userRepository.findByIdAndTenantId(ownerId, tenantId))
            .filter(SlaNotificationProducer::deliverable)
            .map(user -> new Recipient(user.getId(), user.getEmail()));
    if (owner.isPresent()) {
      meterRegistry.counter(FALLBACK_METRIC, "reason", "owner").increment();
      return new Recipients(policy.orElse(null), List.of(owner.get()));
    }
    return new Recipients(policy.orElse(null), List.of());
  }

  private List<Recipient> resolveIds(UUID tenantId, List<UUID> userIds) {
    List<Recipient> recipients = new ArrayList<>();
    for (UUID userId : userIds) {
      userRepository
          .findByIdAndTenantId(userId, tenantId)
          .filter(SlaNotificationProducer::deliverable)
          .ifPresent(user -> recipients.add(new Recipient(user.getId(), user.getEmail())));
    }
    return recipients;
  }

  private NotificationChannel resolveChannel(SlaContactPolicy policy) {
    return policy != null && policy.channel() != null ? policy.channel() : defaultChannel;
  }

  private void recordSkipped(SlaNotificationEvent event, String reason) {
    meterRegistry
        .counter(SKIPPED_METRIC, "eventType", event.eventType(), "reason", reason)
        .increment();
  }

  private void audit(
      SlaNotificationEvent event, String action, UUID recipientUserId, String reason) {
    Map<String, Object> detail = new LinkedHashMap<>();
    detail.put("eventType", event.eventType());
    detail.put("scope", event.scope());
    detail.put("source", event.source());
    detail.put("severity", event.severity());
    detail.put("deadlineAt", event.deadlineAt().toString());
    detail.put("deadlineId", event.deadlineId());
    if (recipientUserId != null) {
      detail.put("recipientUserId", recipientUserId.toString());
    }
    if (reason != null) {
      detail.put("reason", reason);
    }
    String serialized;
    try {
      serialized = objectMapper.writeValueAsString(detail);
    } catch (JsonProcessingException ex) {
      serialized = "{}";
    }
    auditRepository.save(
        new OrganizationAuditEvent(
            event.tenantId(),
            AUDIT_ENTITY_TYPE,
            event.subjectId(),
            action,
            null,
            serialized,
            null));
  }

  private static boolean deliverable(User user) {
    return !user.isDeleted() && user.getEmail() != null && !user.getEmail().isBlank();
  }

  private static boolean isTerminal(TaskStatus status) {
    return status == TaskStatus.COMPLETED
        || status == TaskStatus.APPROVED
        || status == TaskStatus.REJECTED
        || status == TaskStatus.CANCELLED;
  }

  private static boolean isTerminal(WorkflowState state) {
    return state == WorkflowState.COMPLETED
        || state == WorkflowState.FAILED
        || state == WorkflowState.CANCELLED;
  }

  private static NotificationChannel parseChannel(String configured) {
    try {
      return NotificationChannel.valueOf(
          configured == null ? "EMAIL" : configured.trim().toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      log.warn("Unknown notification channel '{}'; falling back to EMAIL.", configured);
      return NotificationChannel.EMAIL;
    }
  }

  private record Recipient(UUID userId, String email) {}

  private record Recipients(SlaContactPolicy policy, List<Recipient> users) {}
}
