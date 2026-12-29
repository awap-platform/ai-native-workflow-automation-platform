package com.awap.dr.infrastructure;

import com.awap.dr.application.RestoreWindowCheck;
import com.awap.dr.domain.ReErasureFollowUp;
import com.awap.dr.domain.RestoreOverrideAudit;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Append-only restore override audit and re-erasure follow-up store (issue 655). */
@Repository
public class RestoreOverrideRepository implements RestoreWindowCheck.OverrideRecorder {

  private final JdbcTemplate jdbcTemplate;

  public RestoreOverrideRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  @Override
  @Transactional
  public UUID recordOverride(
      UUID tenantId,
      Instant restoreTimestamp,
      Instant latestErasureAt,
      UUID actorId,
      String reason) {
    Instant now = Instant.now();
    UUID auditId = UUID.randomUUID();
    UUID followUpId = UUID.randomUUID();
    jdbcTemplate.update(
        "INSERT INTO restore_override_audit (id, tenant_id, restore_timestamp, latest_erasure_at,"
            + " actor_id, reason, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
        auditId,
        tenantId,
        Timestamp.from(restoreTimestamp),
        Timestamp.from(latestErasureAt),
        actorId,
        reason,
        Timestamp.from(now));
    jdbcTemplate.update(
        "INSERT INTO re_erasure_followups (id, override_id, tenant_id, status, created_at)"
            + " VALUES (?, ?, ?, 'PENDING', ?)",
        followUpId,
        auditId,
        tenantId,
        Timestamp.from(now));
    return followUpId;
  }

  public List<RestoreOverrideAudit> findAudits(UUID tenantId) {
    return jdbcTemplate.query(
        "SELECT id, tenant_id, restore_timestamp, latest_erasure_at, actor_id, reason, created_at"
            + " FROM restore_override_audit WHERE tenant_id = ? ORDER BY created_at, id",
        (rs, rowNum) ->
            new RestoreOverrideAudit(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getTimestamp("restore_timestamp").toInstant(),
                rs.getTimestamp("latest_erasure_at").toInstant(),
                rs.getObject("actor_id", UUID.class),
                rs.getString("reason"),
                rs.getTimestamp("created_at").toInstant()),
        tenantId);
  }

  public Optional<ReErasureFollowUp> findFollowUp(UUID followUpId) {
    List<ReErasureFollowUp> rows =
        jdbcTemplate.query(
            "SELECT id, override_id, tenant_id, status, created_at, completed_at"
                + " FROM re_erasure_followups WHERE id = ?",
            (rs, rowNum) ->
                new ReErasureFollowUp(
                    rs.getObject("id", UUID.class),
                    rs.getObject("override_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("status"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("completed_at") == null
                        ? null
                        : rs.getTimestamp("completed_at").toInstant()),
            followUpId);
    return rows.stream().findFirst();
  }

  public void markFollowUpCompleted(UUID followUpId, Instant completedAt) {
    jdbcTemplate.update(
        "UPDATE re_erasure_followups SET status = 'COMPLETED', completed_at = ?"
            + " WHERE id = ? AND status = 'PENDING'",
        Timestamp.from(completedAt),
        followUpId);
  }
}
