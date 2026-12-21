package com.awap.task.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Durable per-(task, offset) reminder marker store (issue 626). The unique constraint on {@code
 * (task_id, offset_minutes)} is the claim: only the transaction whose insert won publishes the
 * reminder, so two scheduler instances or a retried tick cannot double-send.
 */
@Component
public class TaskReminderMarkerStore {

  private final JdbcTemplate jdbcTemplate;

  public TaskReminderMarkerStore(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** Claims the marker; {@code true} only for the caller that inserted the row. */
  public boolean markSent(UUID tenantId, UUID taskId, int offsetMinutes, Instant sentAt) {
    int rows =
        jdbcTemplate.update(
            "INSERT INTO task_reminder_sends (id, tenant_id, task_id, offset_minutes, sent_at)"
                + " VALUES (?, ?, ?, ?, ?) ON CONFLICT (task_id, offset_minutes) DO NOTHING",
            UUID.randomUUID(),
            tenantId,
            taskId,
            offsetMinutes,
            Timestamp.from(sentAt));
    return rows == 1;
  }

  /** Offsets whose reminder already fired for the task. */
  public Set<Integer> sentOffsets(UUID taskId) {
    List<Integer> rows =
        jdbcTemplate.queryForList(
            "SELECT offset_minutes FROM task_reminder_sends WHERE task_id = ?",
            Integer.class,
            taskId);
    return new LinkedHashSet<>(rows);
  }
}
