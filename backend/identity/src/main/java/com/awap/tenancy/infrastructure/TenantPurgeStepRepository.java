package com.awap.tenancy.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Per-step progress of a tenant purge (issue 652). A completed step is skipped on resume, and the
 * detail column keeps small counters such as the object store result.
 */
@Repository
public class TenantPurgeStepRepository {

  private final JdbcTemplate jdbcTemplate;
  private final ObjectMapper objectMapper;

  public TenantPurgeStepRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
  }

  public Map<String, Integer> completedSteps(UUID requestId) {
    Map<String, Integer> steps = new LinkedHashMap<>();
    jdbcTemplate.query(
        "SELECT step_name, rows_affected FROM tenant_purge_steps WHERE request_id = ?"
            + " ORDER BY completed_at, step_name",
        rs -> {
          steps.put(rs.getString("step_name"), rs.getInt("rows_affected"));
        },
        requestId);
    return steps;
  }

  public void record(
      UUID requestId,
      UUID tenantId,
      String step,
      int rows,
      Map<String, Integer> detail,
      Instant at) {
    jdbcTemplate.update(
        "INSERT INTO tenant_purge_steps (request_id, tenant_id, step_name, rows_affected, detail,"
            + " completed_at) VALUES (?, ?, ?, ?, ?::jsonb, ?)",
        requestId,
        tenantId,
        step,
        rows,
        objectMapper.valueToTree(detail == null ? Map.of() : detail).toString(),
        Timestamp.from(at));
  }

  public Optional<Map<String, Integer>> detail(UUID requestId, String step) {
    Map<String, Integer> detail = new LinkedHashMap<>();
    jdbcTemplate.query(
        "SELECT entry.key, entry.value FROM tenant_purge_steps s,"
            + " jsonb_each_text(s.detail) AS entry(key, value)"
            + " WHERE s.request_id = ? AND s.step_name = ?",
        rs -> {
          detail.put(rs.getString("key"), Integer.parseInt(rs.getString("value")));
        },
        requestId,
        step);
    return detail.isEmpty() ? Optional.empty() : Optional.of(detail);
  }
}
