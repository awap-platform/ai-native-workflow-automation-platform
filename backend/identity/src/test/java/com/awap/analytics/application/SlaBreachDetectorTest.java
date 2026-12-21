package com.awap.analytics.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.analytics.domain.SlaBreachRecord;
import com.awap.analytics.infrastructure.SlaBreachRepository;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskRepository;
import com.awap.workflow.domain.ProcessSlaPolicy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

/** Breach detection branches, event payload and bounded metric tags (issue 627). */
class SlaBreachDetectorTest {

  private static final Instant NOW = Instant.parse("2026-06-01T10:00:00Z");

  private final TaskRepository taskRepository = mock(TaskRepository.class);
  private final WorkflowInstanceRepository workflowInstances =
      mock(WorkflowInstanceRepository.class);
  private final SlaBreachRepository breachRepository = mock(SlaBreachRepository.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final UUID tenantId = UUID.randomUUID();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  private SlaBreachDetector detector() {
    return new SlaBreachDetector(
        taskRepository, workflowInstances, breachRepository, outbox, registry, events, clock);
  }

  @BeforeEach
  void defaults() {
    when(taskRepository.claimBreachedTasks(any(Instant.class), any(), anyInt()))
        .thenReturn(List.of());
    when(workflowInstances.claimBreachedInstances(any(Instant.class), any(), anyInt()))
        .thenReturn(List.of());
    when(workflowInstances.claimWarningInstances(any(Instant.class), any(), any(), anyInt()))
        .thenReturn(List.of());
    when(breachRepository.record(any())).thenReturn(true);
  }

  private Task task(Instant deadline, UUID workflowInstanceId) {
    return new Task(
        tenantId,
        workflowInstanceId,
        null,
        "Overdue approval",
        null,
        UUID.randomUUID(),
        TaskType.GENERIC,
        deadline,
        TaskSlaSource.TASK,
        5);
  }

  private void claimTasks(Task... tasks) {
    when(taskRepository.claimBreachedTasks(any(Instant.class), any(), anyInt()))
        .thenReturn(List.of(tasks));
  }

  private void claimInstances(WorkflowInstance... instances) {
    when(workflowInstances.claimBreachedInstances(any(Instant.class), any(), anyInt()))
        .thenReturn(List.of(instances));
  }

  private WorkflowInstance instance(Instant start, WorkflowState state) {
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    instance.applyProcessSla(new ProcessSlaPolicy(120L, List.of()), start);
    if (state != WorkflowState.RUNNING) {
      instance.transitionTo(state);
    }
    return instance;
  }

  @Test
  void recordsOneBreachWhenADeadlineIsPastAndTheTaskIsStillOpen() {
    Task task = task(NOW.minusSeconds(120), null);

    claimTasks(task);

    detector().detectBreaches();

    ArgumentCaptor<SlaBreachRecord> captor = ArgumentCaptor.forClass(SlaBreachRecord.class);
    verify(breachRepository).record(captor.capture());
    SlaBreachRecord breach = captor.getValue();
    assertThat(breach.tenantId()).isEqualTo(tenantId);
    assertThat(breach.breachKey())
        .isEqualTo("TASK:" + task.getId() + ":" + task.getEscalateAt().toEpochMilli());
    assertThat(breach.scope()).isEqualTo("TASK");
    assertThat(breach.subjectId()).isEqualTo(task.getId());
    assertThat(breach.taskId()).isEqualTo(task.getId());
    assertThat(breach.workflowInstanceId()).isNull();
    assertThat(breach.source()).isEqualTo("TASK");
    assertThat(breach.severity()).isEqualTo("MEDIUM");
    assertThat(breach.targetSeconds()).isEqualTo(300L);
    assertThat(breach.deadlineAt()).isEqualTo(task.getEscalateAt());
    assertThat(breach.detectedAt()).isEqualTo(NOW);
    assertThat(breach.overdueMs()).isEqualTo(120_000L);
  }

  @Test
  void publishesSlaBreachedWithTenantTaskSourceAndSeverity() {
    Task task = task(NOW.minusSeconds(120), null);
    claimTasks(task);

    detector().detectBreaches();

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(outbox)
        .publish(
            eq(tenantId), eq("TASK"), eq(task.getId()), eq("ANALYTICS_EVENT"), payload.capture());
    @SuppressWarnings("unchecked")
    java.util.Map<String, Object> map = (java.util.Map<String, Object>) payload.getValue();
    assertThat(map)
        .containsEntry("tenantId", tenantId.toString())
        .containsEntry("eventType", "SLA_BREACHED")
        .containsEntry("taskId", task.getId().toString())
        .containsEntry("source", "TASK")
        .containsEntry("severity", "MEDIUM")
        .containsEntry("scope", "TASK")
        .containsEntry("durationMs", 120_000L)
        .containsEntry("workflowInstanceId", null);
  }

  @Test
  void incrementsTheBreachCounterWithBoundedTags() {
    Task task = task(NOW.minusSeconds(120), null);
    claimTasks(task);

    detector().detectBreaches();

    double breaches =
        registry
            .get("awap.sla.breaches")
            .tag("tenant", tenantId.toString())
            .tag("source", "TASK")
            .tag("severity", "MEDIUM")
            .counter()
            .count();
    assertThat(breaches).isEqualTo(1.0);
  }

  @Test
  void doesNotRecordASecondBreachForTheSameDeadline() {
    Task task = task(NOW.minusSeconds(120), null);
    claimTasks(task);
    when(breachRepository.record(any())).thenReturn(false);

    detector().detectBreaches();

    verify(breachRepository).record(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(registry.find("awap.sla.breaches").counters()).isEmpty();
  }

  @Test
  void skipsAPausedWorkflowTask() {
    UUID instanceId = UUID.randomUUID();
    Task task = task(NOW.minusSeconds(120), instanceId);
    claimTasks(task);
    when(workflowInstances.findByIdAndTenantIdAndDeletedFalse(instanceId, tenantId))
        .thenReturn(
            Optional.of(
                new WorkflowInstance(
                    tenantId, UUID.randomUUID(), 1, WorkflowState.PAUSED, null, "{}")));

    detector().detectBreaches();

    verify(breachRepository, never()).record(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(registry.find("awap.sla.breaches").counters()).isEmpty();
  }

  @Test
  void skipsATaskThatCompletedBeforeTheTick() {
    Task completed = task(NOW.minusSeconds(120), null);
    completed.claim(completed.getAssigneeId());
    completed.complete();
    Task rejected = task(NOW.minusSeconds(120), null);
    rejected.claim(rejected.getAssigneeId());
    rejected.reject("no");
    Task cancelled = task(NOW.minusSeconds(120), null);
    cancelled.cancel();
    Task approved = task(NOW.minusSeconds(120), null);
    approved.claim(approved.getAssigneeId());
    approved.approve("ok");
    claimTasks(completed, rejected, cancelled, approved);

    detector().detectBreaches();

    verify(breachRepository, never()).record(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(registry.find("awap.sla.breaches").counters()).isEmpty();
  }

  @Test
  void doesNothingWhenTheDeadlineIsNotYetPast() {
    Task task = task(NOW.plusSeconds(60), null);
    claimTasks(task);

    detector().detectBreaches();

    verify(breachRepository, never()).record(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void recordsAProcessBreachForARunningInstance() {
    WorkflowInstance instance = instance(NOW.minusSeconds(300), WorkflowState.RUNNING);
    claimInstances(instance);

    detector().detectBreaches();

    ArgumentCaptor<SlaBreachRecord> captor = ArgumentCaptor.forClass(SlaBreachRecord.class);
    verify(breachRepository).record(captor.capture());
    SlaBreachRecord breach = captor.getValue();
    assertThat(breach.scope()).isEqualTo("PROCESS");
    assertThat(breach.subjectId()).isEqualTo(instance.getId());
    assertThat(breach.workflowInstanceId()).isEqualTo(instance.getId());
    assertThat(breach.taskId()).isNull();
    assertThat(breach.source()).isEqualTo("PROCESS");
    assertThat(breach.severity()).isEqualTo("MEDIUM");
    assertThat(breach.targetSeconds()).isEqualTo(120L);
    assertThat(breach.overdueMs()).isEqualTo(180_000L);
    verify(outbox)
        .publish(eq(tenantId), eq("WORKFLOW"), eq(instance.getId()), eq("ANALYTICS_EVENT"), any());
    assertThat(
            registry
                .get("awap.sla.breaches")
                .tag("source", "PROCESS")
                .tag("severity", "MEDIUM")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void skipsPausedAndTerminalProcessInstances() {
    WorkflowInstance paused = instance(NOW.minusSeconds(300), WorkflowState.PAUSED);
    WorkflowInstance completed = instance(NOW.minusSeconds(300), WorkflowState.COMPLETED);
    claimInstances(paused, completed);

    detector().detectBreaches();

    verify(breachRepository, never()).record(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void normalizesUnexpectedMetricTagsInsteadOfCreatingNewLabels() {
    SlaBreachDetector detector = detector();
    detector.incrementBreachMetric(tenantId, "WEIRD_SOURCE", "CATASTROPHIC");
    detector.incrementBreachMetric(tenantId, "APPROVAL", "critiCAl");

    assertThat(
            registry
                .get("awap.sla.breaches")
                .tag("source", "UNKNOWN")
                .tag("severity", "UNKNOWN")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(
            registry
                .get("awap.sla.breaches")
                .tag("source", "APPROVAL")
                .tag("severity", "CRITICAL")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(registry.find("awap.sla.breaches").counters()).hasSize(2);
    assertThat(SlaBreachDetector.normalizeSource(null)).isEqualTo("UNKNOWN");
    assertThat(SlaBreachDetector.normalizeSource("manual")).isEqualTo("MANUAL");
    assertThat(SlaBreachDetector.normalizeSeverity("high")).isEqualTo("HIGH");
    assertThat(SlaBreachDetector.normalizeSeverity(null)).isEqualTo("UNKNOWN");
  }

  @Test
  void mapsOverdueDurationsToSeverityBoundaries() {
    assertThat(SlaBreachSeverity.fromOverdueMs(0)).isEqualTo(SlaBreachSeverity.LOW);
    assertThat(SlaBreachSeverity.fromOverdueMs(60_000)).isEqualTo(SlaBreachSeverity.LOW);
    assertThat(SlaBreachSeverity.fromOverdueMs(60_001)).isEqualTo(SlaBreachSeverity.MEDIUM);
    assertThat(SlaBreachSeverity.fromOverdueMs(900_000)).isEqualTo(SlaBreachSeverity.MEDIUM);
    assertThat(SlaBreachSeverity.fromOverdueMs(900_001)).isEqualTo(SlaBreachSeverity.HIGH);
    assertThat(SlaBreachSeverity.fromOverdueMs(3_600_000)).isEqualTo(SlaBreachSeverity.HIGH);
    assertThat(SlaBreachSeverity.fromOverdueMs(3_600_001)).isEqualTo(SlaBreachSeverity.CRITICAL);
  }

  @Test
  void rethrowsAndSkipsTheMetricWhenTheOutboxPublishFails() {
    Task task = task(NOW.minusSeconds(120), null);
    claimTasks(task);
    doThrow(new IllegalStateException("outbox down"))
        .when(outbox)
        .publish(any(), any(), any(), any(), any());

    assertThatThrownBy(() -> detector().detectBreaches())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("outbox down");
    verify(breachRepository).record(any());
    assertThat(registry.find("awap.sla.breaches").counters()).isEmpty();
  }

  @Test
  void springConstructorUsesTheSystemClockAndEmptyClaimsAreANoOp() {
    SlaBreachDetector spring =
        new SlaBreachDetector(
            taskRepository, workflowInstances, breachRepository, outbox, registry, events);

    spring.detectBreaches();

    verify(taskRepository)
        .claimBreachedTasks(
            any(Instant.class), eq(List.of("OPEN", "ASSIGNED", "IN_PROGRESS")), eq(50));
    verify(workflowInstances)
        .claimBreachedInstances(
            any(Instant.class), eq(List.of("CREATED", "STARTED", "RUNNING", "WAITING")), eq(50));
    verify(breachRepository, never()).record(any());
  }

  @Test
  void skipsProcessInstancesWithoutADeadlineOrWithAFutureDeadline() {
    WorkflowInstance noSla =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    WorkflowInstance future = instance(NOW.plusSeconds(600), WorkflowState.RUNNING);
    claimInstances(noSla, future);

    detector().detectBreaches();

    verify(breachRepository, never()).record(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void rethrowsWhenPublishingAProcessBreachFails() {
    WorkflowInstance instance = instance(NOW.minusSeconds(300), WorkflowState.RUNNING);
    claimInstances(instance);
    doThrow(new IllegalStateException("broker down"))
        .when(outbox)
        .publish(any(), any(), any(), any(), any());

    assertThatThrownBy(() -> detector().detectBreaches())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("broker down");
    verify(breachRepository).record(any());
  }

  @Test
  void emitsAnSlaWarningTriggerForADueProcessWarningOffset() {
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    instance.applyProcessSla(new ProcessSlaPolicy(600L, List.of(120L)), NOW.minusSeconds(480));
    when(workflowInstances.claimWarningInstances(any(Instant.class), any(), any(), anyInt()))
        .thenReturn(List.of(instance));

    detector().detectBreaches();

    ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
    verify(events).publishEvent(published.capture());
    com.awap.engine.application.SlaNotificationEvent event =
        (com.awap.engine.application.SlaNotificationEvent) published.getValue();
    assertThat(event.eventType()).isEqualTo("SLA_WARNING");
    assertThat(event.scope()).isEqualTo("PROCESS");
    assertThat(event.subjectId()).isEqualTo(instance.getId());
    assertThat(event.deadlineId())
        .isEqualTo(
            "PROCESS:" + instance.getId() + ":" + instance.getSlaDeadlineAt().toEpochMilli());
    assertThat(event.offsetSeconds()).isEqualTo(120L);
    assertThat(event.source()).isEqualTo("PROCESS");
  }

  @Test
  void skipsProcessWarningsWhenNotDuePausedOrWithoutOffsets() {
    WorkflowInstance notDue =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    notDue.applyProcessSla(new ProcessSlaPolicy(600L, List.of(120L)), NOW);
    WorkflowInstance paused =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.PAUSED, null, "{}");
    paused.applyProcessSla(new ProcessSlaPolicy(600L, List.of(120L)), NOW.minusSeconds(480));
    WorkflowInstance noOffsets =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    noOffsets.applyProcessSla(new ProcessSlaPolicy(600L, List.of()), NOW.minusSeconds(480));
    WorkflowInstance noDeadline =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    WorkflowInstance pastDeadline =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    pastDeadline.applyProcessSla(new ProcessSlaPolicy(600L, List.of(120L)), NOW.minusSeconds(700));
    when(workflowInstances.claimWarningInstances(any(Instant.class), any(), any(), anyInt()))
        .thenReturn(List.of(notDue, paused, noOffsets, noDeadline, pastDeadline));

    detector().detectBreaches();

    verify(events, never()).publishEvent(any(Object.class));
  }

  @Test
  void emitsAnSlaBreachTriggerAlongsideTheBreachEvent() {
    Task task = task(NOW.minusSeconds(120), null);
    claimTasks(task);

    detector().detectBreaches();

    ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
    verify(events).publishEvent(published.capture());
    com.awap.engine.application.SlaNotificationEvent event =
        (com.awap.engine.application.SlaNotificationEvent) published.getValue();
    assertThat(event.eventType()).isEqualTo("SLA_BREACH");
    assertThat(event.scope()).isEqualTo("TASK");
    assertThat(event.taskId()).isEqualTo(task.getId());
    assertThat(event.source()).isEqualTo("TASK");
    assertThat(event.severity()).isEqualTo("MEDIUM");
    assertThat(event.deadlineId())
        .isEqualTo("TASK:" + task.getId() + ":" + task.getEscalateAt().toEpochMilli());
    assertThat(event.title()).isEqualTo("Overdue approval");
  }
}
