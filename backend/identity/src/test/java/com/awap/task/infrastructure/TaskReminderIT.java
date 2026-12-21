package com.awap.task.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the V74 reminder schema and the durable marker claim against real PostgreSQL (issue 626):
 * columns, indexes, the unique (task_id, offset_minutes) constraint and the ON CONFLICT claim.
 */
@Testcontainers(disabledWithoutDocker = true)
class TaskReminderIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static JdbcTemplate admin;
  private static TaskReminderMarkerStore markerStore;
  private static DriverManagerDataSource dataSource;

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
    markerStore = new TaskReminderMarkerStore(admin);
  }

  @Test
  void addsReminderColumnsIndexesAndTheMarkerTable() {
    List<String> taskColumns =
        admin.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_name = 'tasks'",
            String.class);
    assertThat(taskColumns).contains("sla_reminder_offsets_minutes", "sla_reminder_due_at");

    List<String> indexes =
        admin.queryForList(
            "SELECT indexname FROM pg_indexes WHERE indexname IN (?, ?)",
            String.class,
            "idx_tasks_reminder_due",
            "idx_task_reminder_sends_task");
    assertThat(indexes).contains("idx_tasks_reminder_due", "idx_task_reminder_sends_task");

    Boolean rlsEnabled =
        admin.queryForObject(
            "SELECT relrowsecurity FROM pg_class WHERE relname = 'task_reminder_sends'",
            Boolean.class);
    assertThat(rlsEnabled).isTrue();
  }

  @Test
  void theMarkerClaimIsIdempotentAndListsSentOffsets() {
    UUID tenantId = UUID.randomUUID();
    UUID taskId = UUID.randomUUID();
    Instant now = Instant.parse("2026-06-01T09:45:00Z");

    assertThat(markerStore.markSent(tenantId, taskId, 15, now)).isTrue();
    assertThat(markerStore.markSent(tenantId, taskId, 15, now)).isFalse();
    assertThat(markerStore.markSent(tenantId, taskId, 5, now.plusSeconds(600))).isTrue();

    assertThat(markerStore.sentOffsets(taskId)).isEqualTo(Set.of(5, 15));
    Integer rows =
        admin.queryForObject(
            "SELECT count(*) FROM task_reminder_sends WHERE task_id = ?", Integer.class, taskId);
    assertThat(rows).isEqualTo(2);
  }

  @Test
  void theClaimQueryAcceptsTheSkipLockedShape() {
    List<UUID> found =
        admin.query(
            "SELECT id FROM tasks"
                + " WHERE sla_reminder_due_at IS NOT NULL AND sla_reminder_due_at <= now()"
                + "   AND status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS') AND deleted = FALSE"
                + " ORDER BY sla_reminder_due_at LIMIT 50 FOR UPDATE SKIP LOCKED",
            (rs, rowNum) -> rs.getObject(1, UUID.class));
    assertThat(found).isEmpty();
  }

  private UUID insertOpenTask(UUID tenantId, Instant dueAt, String status) {
    UUID taskId = UUID.randomUUID();
    Instant now = Instant.parse("2026-06-01T09:00:00Z");
    admin.update(
        "INSERT INTO tasks (id, tenant_id, title, status, version, created_at, updated_at,"
            + " deleted, escalate_at, sla_source, sla_target_minutes,"
            + " sla_reminder_offsets_minutes, sla_reminder_due_at)"
            + " VALUES (?, ?, 'Reminder task', ?, 0, ?, ?, FALSE, ?, 'TASK', 60, '5,15', ?)",
        taskId,
        tenantId,
        status,
        java.sql.Timestamp.from(now),
        java.sql.Timestamp.from(now),
        java.sql.Timestamp.from(dueAt.plusSeconds(3600)),
        java.sql.Timestamp.from(dueAt));
    return taskId;
  }

  @Test
  void dueRowsAreClaimedWithSkipLockedAndRespectDueAndStatusFilters() throws Exception {
    UUID tenantId = UUID.randomUUID();
    UUID dueOpen = insertOpenTask(tenantId, Instant.parse("2026-06-01T09:45:00Z"), "OPEN");
    UUID future = insertOpenTask(tenantId, Instant.parse("2026-06-02T09:45:00Z"), "OPEN");
    UUID terminal = insertOpenTask(tenantId, Instant.parse("2026-06-01T09:45:00Z"), "COMPLETED");
    try {
      String claim =
          "SELECT id FROM tasks WHERE tenant_id = ? AND sla_reminder_due_at IS NOT NULL"
              + " AND sla_reminder_due_at <= ? AND status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS')"
              + " AND deleted = FALSE ORDER BY sla_reminder_due_at LIMIT 50 FOR UPDATE SKIP LOCKED";
      try (Connection first = dataSource.getConnection();
          Connection second = dataSource.getConnection()) {
        first.setAutoCommit(false);
        second.setAutoCommit(false);

        assertThat(claim(first, claim, tenantId)).containsExactly(dueOpen);
        // The first transaction still holds the row lock: a concurrent claimer skips it and
        // sees nothing else due instead of blocking or duplicating.
        assertThat(claim(second, claim, tenantId)).isEmpty();
        first.commit();
        second.rollback();

        assertThat(claim(second, claim, tenantId)).containsExactly(dueOpen);
        second.rollback();
        assertThat(
                admin.queryForObject(
                    "SELECT sla_reminder_due_at <= ? FROM tasks WHERE id = ?",
                    Boolean.class,
                    java.sql.Timestamp.from(Instant.parse("2026-06-01T09:45:00Z")),
                    future))
            .isFalse();
        assertThat(
                admin.queryForObject(
                    "SELECT status FROM tasks WHERE id = ?", String.class, terminal))
            .isEqualTo("COMPLETED");
      }
    } finally {
      admin.update("DELETE FROM tasks WHERE tenant_id = ?", tenantId);
    }
  }

  private List<UUID> claim(Connection connection, String sql, UUID tenantId) throws Exception {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, tenantId);
      statement.setTimestamp(2, java.sql.Timestamp.from(Instant.parse("2026-06-01T09:46:00Z")));
      try (ResultSet rs = statement.executeQuery()) {
        List<UUID> ids = new java.util.ArrayList<>();
        while (rs.next()) {
          ids.add(rs.getObject(1, UUID.class));
        }
        return ids;
      }
    }
  }

  @Test
  void markerAndOutboxRowCommitOrRollbackTogetherWithoutDuplicateRows() throws Exception {
    UUID tenantId = UUID.randomUUID();
    UUID taskId = UUID.randomUUID();
    Instant now = Instant.parse("2026-06-01T09:45:00Z");
    String insertMarker =
        "INSERT INTO task_reminder_sends (id, tenant_id, task_id, offset_minutes, sent_at)"
            + " VALUES (?, ?, ?, ?, ?) ON CONFLICT (task_id, offset_minutes) DO NOTHING";
    String insertOutbox =
        "INSERT INTO outbox_events (id, tenant_id, aggregate_type, aggregate_id, event_type,"
            + " payload_json, created_at, published)"
            + " VALUES (?, ?, 'TASK', ?, 'TASK_REMINDER', '{}', ?, FALSE)";
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement marker = connection.prepareStatement(insertMarker);
          PreparedStatement outbox = connection.prepareStatement(insertOutbox)) {
        marker.setObject(1, UUID.randomUUID());
        marker.setObject(2, tenantId);
        marker.setObject(3, taskId);
        marker.setInt(4, 15);
        marker.setTimestamp(5, java.sql.Timestamp.from(now));
        assertThat(marker.executeUpdate()).isEqualTo(1);
        outbox.setObject(1, UUID.randomUUID());
        outbox.setObject(2, tenantId);
        outbox.setObject(3, taskId);
        outbox.setTimestamp(4, java.sql.Timestamp.from(now));
        assertThat(outbox.executeUpdate()).isEqualTo(1);
        connection.rollback();
      }

      assertThat(
              admin.queryForObject(
                  "SELECT count(*) FROM task_reminder_sends WHERE task_id = ?",
                  Integer.class,
                  taskId))
          .isZero();
      assertThat(
              admin.queryForObject(
                  "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                  Integer.class,
                  taskId,
                  "TASK_REMINDER"))
          .isZero();

      try (PreparedStatement marker = connection.prepareStatement(insertMarker);
          PreparedStatement outbox = connection.prepareStatement(insertOutbox)) {
        marker.setObject(1, UUID.randomUUID());
        marker.setObject(2, tenantId);
        marker.setObject(3, taskId);
        marker.setInt(4, 15);
        marker.setTimestamp(5, java.sql.Timestamp.from(now));
        assertThat(marker.executeUpdate()).isEqualTo(1);
        outbox.setObject(1, UUID.randomUUID());
        outbox.setObject(2, tenantId);
        outbox.setObject(3, taskId);
        outbox.setTimestamp(4, java.sql.Timestamp.from(now));
        assertThat(outbox.executeUpdate()).isEqualTo(1);
        connection.commit();

        // A replayed tick hits the unique marker constraint and adds no second outbox row.
        marker.setObject(1, UUID.randomUUID());
        marker.setObject(2, tenantId);
        marker.setObject(3, taskId);
        marker.setInt(4, 15);
        marker.setTimestamp(5, java.sql.Timestamp.from(now));
        assertThat(marker.executeUpdate()).isZero();
        connection.commit();
      }

      assertThat(
              admin.queryForObject(
                  "SELECT count(*) FROM task_reminder_sends WHERE task_id = ?",
                  Integer.class,
                  taskId))
          .isEqualTo(1);
      assertThat(
              admin.queryForObject(
                  "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                  Integer.class,
                  taskId,
                  "TASK_REMINDER"))
          .isEqualTo(1);
    } finally {
      admin.update("DELETE FROM outbox_events WHERE aggregate_id = ?", taskId);
      admin.update("DELETE FROM task_reminder_sends WHERE task_id = ?", taskId);
    }
  }
}
