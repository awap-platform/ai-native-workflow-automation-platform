package com.awap.engine.infrastructure;

import com.awap.engine.domain.ExecutionLogRecord;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Tenant-scoped retention access for execution logs (issue 653).
 *
 * <p>Every query goes through a SECURITY DEFINER helper that filters by the explicit tenant id and
 * the half-open age predicate, so the cross-tenant scheduler neither needs a tenant context nor can
 * touch another tenant's rows.
 */
@Repository
public class ExecutionLogRetentionRepository {

  private final JdbcTemplate jdbcTemplate;

  public ExecutionLogRetentionRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /**
   * Active tenants whose execution logs are eligible for retention; deleting tenants are skipped.
   */
  public List<UUID> findActiveTenantIds() {
    return jdbcTemplate.query(
        "SELECT awap_active_tenant_ids()", (rs, rowNum) -> rs.getObject(1, UUID.class));
  }

  /** Claims up to {@code limit} expired, non-held rows for one tenant and returns them. */
  public List<ExecutionLogRecord> claimBatch(UUID tenantId, Instant cutoff, int limit, UUID token) {
    return jdbcTemplate.query(
        "SELECT id, tenant_id, workflow_instance_id, node_id, node_type, action, payload,"
            + " created_at FROM awap_claim_execution_log_batch(?, ?, ?, ?)",
        (rs, rowNum) ->
            new ExecutionLogRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("workflow_instance_id", UUID.class),
                rs.getString("node_id"),
                rs.getString("node_type"),
                rs.getString("action"),
                rs.getString("payload"),
                rs.getTimestamp("created_at").toInstant()),
        tenantId,
        Timestamp.from(cutoff),
        limit,
        token);
  }

  /** Deletes the rows claimed by one token; returns the number removed. */
  public int deleteClaim(UUID tenantId, UUID token) {
    Integer deleted =
        jdbcTemplate.queryForObject(
            "SELECT awap_delete_execution_log_claim(?, ?)", Integer.class, tenantId, token);
    return deleted == null ? 0 : deleted;
  }

  /** Releases a claim after a failed archive so the rows can be retried on the next run. */
  public void releaseClaim(UUID tenantId, UUID token) {
    jdbcTemplate.queryForObject(
        "SELECT awap_release_execution_log_claim(?, ?)", Integer.class, tenantId, token);
  }
}
