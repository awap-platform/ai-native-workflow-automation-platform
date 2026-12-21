package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.task.application.TaskLifecycleEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** TASK_REMINDER maps to its template, renders reminder variables and keeps offset dedupe keys. */
class TaskReminderProducerTest {

  private final UserRepository userRepository = mock(UserRepository.class);
  private final OutboxEventPublisher outboxEventPublisher = mock(OutboxEventPublisher.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID taskId = UUID.randomUUID();
  private final UUID assigneeId = UUID.randomUUID();
  private final UUID ownerId = UUID.randomUUID();
  private final User assignee = mock(User.class);

  {
    when(assignee.getEmail()).thenReturn("assignee@example.com");
  }

  private NotificationEventProducer producer() {
    return new NotificationEventProducer(
        userRepository,
        outboxEventPublisher,
        new NotificationEventMatrix(),
        registry,
        new ObjectMapper(),
        "EMAIL",
        "en");
  }

  private User assignee() {
    return assignee;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> capturePayload() {
    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(outboxEventPublisher)
        .publish(
            eq(tenantId),
            eq("NOTIFICATION"),
            eq(taskId),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    return (Map<String, Object>) payload.getValue();
  }

  @Test
  void rendersTheReminderTemplateWithTitleDeadlineAndLink() {
    when(userRepository.findByIdAndTenantId(assigneeId, tenantId))
        .thenReturn(Optional.of(assignee()));
    Instant deadline = Instant.parse("2026-06-01T10:00:00Z");

    producer()
        .onTaskLifecycle(
            new TaskLifecycleEvent(
                tenantId,
                taskId,
                "TASK_REMINDER",
                "Approve invoice",
                assigneeId,
                ownerId,
                null,
                null,
                "TASK",
                "offset:15",
                deadline));

    Map<String, Object> payload = capturePayload();
    assertThat(payload).containsEntry("templateKey", "task-reminder");
    assertThat(payload).containsEntry("businessKey", "TASK_REMINDER:" + taskId + ":offset:15");
    assertThat(payload).containsEntry("eventType", "TASK_REMINDER");
    String variables = (String) payload.get("variablesJson");
    assertThat(variables)
        .contains("\"title\":\"Approve invoice\"")
        .contains("\"deadlineAt\":\"2026-06-01T10:00:00Z\"")
        .contains("\"link\":\"/tasks?task=" + taskId + "\"");
    assertThat(registry.find(NotificationEventProducer.TEMPLATE_FALLBACK_METRIC).counter())
        .isNull();
  }

  @Test
  void withoutASuffixTheReminderUsesThePlainBusinessKey() {
    when(userRepository.findByIdAndTenantId(assigneeId, tenantId))
        .thenReturn(Optional.of(assignee()));

    producer()
        .onTaskLifecycle(
            new TaskLifecycleEvent(
                tenantId,
                taskId,
                "TASK_REMINDER",
                "Approve invoice",
                assigneeId,
                ownerId,
                null,
                null));

    assertThat(capturePayload()).containsEntry("businessKey", "TASK_REMINDER:" + taskId);
  }

  @Test
  void fallsBackVisiblyAndIncrementsTheFallbackMetricWhenNoTemplateIsMapped() {
    when(userRepository.findByIdAndTenantId(assigneeId, tenantId))
        .thenReturn(Optional.of(assignee()));

    producer()
        .onTaskLifecycle(
            new TaskLifecycleEvent(
                tenantId,
                taskId,
                "UNKNOWN_EVENT",
                "Approve invoice",
                assigneeId,
                ownerId,
                null,
                null));

    assertThat(capturePayload()).containsEntry("templateKey", "notification");
    assertThat(
            registry
                .find(NotificationEventProducer.TEMPLATE_FALLBACK_METRIC)
                .tag("eventType", "UNKNOWN_EVENT")
                .counter()
                .count())
        .isEqualTo(1.0);
  }
}
