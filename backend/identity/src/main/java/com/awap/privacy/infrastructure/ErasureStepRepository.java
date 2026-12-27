package com.awap.privacy.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Per-step progress of an erasure run (issue 651). A completed step is never executed again, so a
 * resumed run neither repeats a side effect nor double counts rows.
 */
@Repository
public class ErasureStepRepository {

  private final JdbcTemplate jdbcTemplate;

  public ErasureStepRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Map<String, Integer> completedSteps(UUID tenantId, UUID requestId) {
    Map<String, Integer> steps = new LinkedHashMap<>();
    jdbcTemplate.query(
        "SELECT step_name, rows_affected FROM data_subject_request_steps"
            + " WHERE tenant_id = ? AND request_id = ? ORDER BY completed_at, step_name",
        rs -> {
          steps.put(rs.getString("step_name"), rs.getInt("rows_affected"));
        },
        tenantId,
        requestId);
    return steps;
  }

  public void record(UUID tenantId, UUID requestId, String step, int rows, Instant at) {
    jdbcTemplate.update(
        "INSERT INTO data_subject_request_steps"
            + " (request_id, tenant_id, step_name, rows_affected, completed_at)"
            + " VALUES (?, ?, ?, ?, ?)",
        requestId,
        tenantId,
        step,
        rows,
        Timestamp.from(at));
  }
}
