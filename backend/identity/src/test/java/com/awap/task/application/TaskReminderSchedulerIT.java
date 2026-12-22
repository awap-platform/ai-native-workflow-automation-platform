package com.awap.task.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.application.SlaNotificationEvent;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskReminderMarkerStore;
import com.awap.task.infrastructure.TaskRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Proves the reminder marker claim against real PostgreSQL (issue 631): atomic marker persistence,
 * duplicate-tick safety and two concurrent scheduler instances emitting one marker and one event.
 */
@Testcontainers(disabledWithoutDocker = true)
class TaskReminderSchedulerIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-06-01T09:46:00Z");
  private static final Instant DEADLINE = Instant.parse("2026-06-01T10:00:00Z");

  private static JdbcTemplate admin;
  private static TaskReminderMarkerStore markerStore;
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
    markerStore = new TaskReminderMarkerStore(admin);
    transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  private static Task task(UUID tenantId) {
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
    task.scheduleReminders(List.of(5, 15));
    return task;
  }

  private static TaskReminderScheduler scheduler(
      TaskRepository repository,
      OutboxEventPublisher outbox,
      SimpleMeterRegistry registry,
      ApplicationEventPublisher events) {
    return new TaskReminderScheduler(
        repository,
        markerStore,
        outbox,
        mock(WorkflowInstanceRepository.class),
        registry,
        events,
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @Test
  void claimsDueRowsAndPersistsTheMarkerAtomically() {
    UUID tenantId = UUID.randomUUID();
    Task task = task(tenantId);
    TaskRepository repository = mock(TaskRepository.class);
    when(repository.claimDueReminders(any(), any(), anyInt())).thenReturn(List.of(task));
    OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
    ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      scheduler(repository, outbox, registry, events).sendDueReminders();
                      throw new IllegalStateException("rollback the tick");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(markerCount(task.getId())).isZero();
    org.mockito.Mockito.clearInvocations(outbox, events);
    registry.clear();

    transactions.executeWithoutResult(
        status -> scheduler(repository, outbox, registry, events).sendDueReminders());

    assertThat(markerCount(task.getId())).isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT offset_minutes FROM task_reminder_sends WHERE task_id = ?",
                Integer.class,
                task.getId()))
        .isEqualTo(15);
    verify(outbox).publish(eq(tenantId), eq("TASK"), eq(task.getId()), eq("TASK_REMINDER"), any());
    verify(events).publishEvent(any(SlaNotificationEvent.class));
    assertThat(registry.get("awap.task.reminder.sent").counter().count()).isEqualTo(1.0);

    scheduler(repository, outbox, registry, events).sendDueReminders();
    assertThat(markerCount(task.getId())).isEqualTo(1);
    verify(outbox).publish(eq(tenantId), eq("TASK"), eq(task.getId()), eq("TASK_REMINDER"), any());
  }

  @Test
  void twoConcurrentSchedulerInstancesEmitOneMarkerAndOneEvent() throws Exception {
    UUID tenantId = UUID.randomUUID();
    Task task = task(tenantId);
    TaskRepository firstRepository = mock(TaskRepository.class);
    TaskRepository secondRepository = mock(TaskRepository.class);
    when(firstRepository.claimDueReminders(any(), any(), anyInt())).thenReturn(List.of(task));
    when(secondRepository.claimDueReminders(any(), any(), anyInt())).thenReturn(List.of(task));
    AtomicInteger reminderEvents = new AtomicInteger();
    OutboxEventPublisher firstOutbox = mock(OutboxEventPublisher.class);
    OutboxEventPublisher secondOutbox = mock(OutboxEventPublisher.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              reminderEvents.incrementAndGet();
              return null;
            })
        .when(firstOutbox)
        .publish(any(), any(), any(), eq("TASK_REMINDER"), any());
    org.mockito.Mockito.doAnswer(
            invocation -> {
              reminderEvents.incrementAndGet();
              return null;
            })
        .when(secondOutbox)
        .publish(any(), any(), any(), eq("TASK_REMINDER"), any());
    SimpleMeterRegistry firstRegistry = new SimpleMeterRegistry();
    SimpleMeterRegistry secondRegistry = new SimpleMeterRegistry();
    TaskReminderScheduler first =
        scheduler(
            firstRepository, firstOutbox, firstRegistry, mock(ApplicationEventPublisher.class));
    TaskReminderScheduler second =
        scheduler(
            secondRepository, secondOutbox, secondRegistry, mock(ApplicationEventPublisher.class));

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    Thread firstThread = new Thread(() -> runAfterBarrier(ready, start, first));
    Thread secondThread = new Thread(() -> runAfterBarrier(ready, start, second));
    firstThread.start();
    secondThread.start();
    ready.await();
    start.countDown();
    firstThread.join();
    secondThread.join();

    assertThat(markerCount(task.getId())).isEqualTo(1);
    assertThat(reminderEvents.get()).isEqualTo(1);
    assertThat(sentCount(firstRegistry) + sentCount(secondRegistry)).isEqualTo(1.0);
  }

  private static void runAfterBarrier(
      CountDownLatch ready, CountDownLatch start, TaskReminderScheduler scheduler) {
    ready.countDown();
    try {
      start.await();
      scheduler.sendDueReminders();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(ex);
    }
  }

  private static double sentCount(SimpleMeterRegistry registry) {
    var counter = registry.find("awap.task.reminder.sent").counter();
    return counter == null ? 0.0 : counter.count();
  }

  private static int markerCount(UUID taskId) {
    Integer rows =
        admin.queryForObject(
            "SELECT count(*) FROM task_reminder_sends WHERE task_id = ?", Integer.class, taskId);
    return rows == null ? 0 : rows;
  }
}
