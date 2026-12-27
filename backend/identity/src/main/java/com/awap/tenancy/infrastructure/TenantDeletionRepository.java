package com.awap.tenancy.infrastructure;

import com.awap.identity.domain.TenantDeletionState;
import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Tenant deletion request store (issue 652). Platform bookkeeping, no tenant data. */
@Repository
public class TenantDeletionRepository {

  private static final String COLUMNS =
      "id, tenant_id, requested_by, requested_at, execute_after, status, completed_at,"
          + " failure_reason";

  private final JdbcTemplate jdbcTemplate;

  public TenantDeletionRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Optional<TenantDeletionState> findState(UUID tenantId) {
    List<TenantDeletionState> rows =
        jdbcTemplate.query(
            "SELECT deletion_state FROM tenants WHERE id = ?",
            (rs, rowNum) -> TenantDeletionState.valueOf(rs.getString("deletion_state")),
            tenantId);
    return rows.stream().findFirst();
  }

  /** Moves an ACTIVE tenant to PENDING_DELETION and blocks its login from this moment. */
  public int markTenantPendingDeletion(UUID tenantId, Instant now, Instant executeAfter) {
    return jdbcTemplate.update(
        "UPDATE tenants SET deletion_state = ?, active = FALSE, deletion_requested_at = ?,"
            + " deletion_execute_after = ?, updated_at = ?"
            + " WHERE id = ? AND deletion_state = ?",
        TenantDeletionState.PENDING_DELETION.name(),
        Timestamp.from(now),
        Timestamp.from(executeAfter),
        Timestamp.from(now),
        tenantId,
        TenantDeletionState.ACTIVE.name());
  }

  public void insertRequest(
      TenantDeletionRequest request, String tokenDigest, Instant executeAfter) {
    jdbcTemplate.update(
        "INSERT INTO tenant_deletion_requests (id, tenant_id, requested_by, requested_at,"
            + " token_digest, execute_after, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
        request.id(),
        request.tenantId(),
        request.requestedBy(),
        Timestamp.from(request.requestedAt()),
        tokenDigest,
        Timestamp.from(executeAfter),
        request.status().name());
  }

  public Optional<TenantDeletionRequest> findRequest(UUID requestId) {
    List<TenantDeletionRequest> rows =
        jdbcTemplate.query(
            "SELECT " + COLUMNS + " FROM tenant_deletion_requests WHERE id = ?",
            (rs, rowNum) -> map(rs),
            requestId);
    return rows.stream().findFirst();
  }

  public Optional<TenantDeletionRequest> findLatestRequest(UUID tenantId) {
    List<TenantDeletionRequest> rows =
        jdbcTemplate.query(
            "SELECT "
                + COLUMNS
                + " FROM tenant_deletion_requests WHERE tenant_id = ?"
                + " ORDER BY requested_at DESC, id DESC LIMIT 1",
            (rs, rowNum) -> map(rs),
            tenantId);
    return rows.stream().findFirst();
  }

  public Optional<String> findTokenDigest(UUID requestId) {
    List<String> rows =
        jdbcTemplate.query(
            "SELECT token_digest FROM tenant_deletion_requests WHERE id = ?",
            (rs, rowNum) -> rs.getString("token_digest"),
            requestId);
    return rows.stream().findFirst();
  }

  public List<TenantDeletionRequest> findReady(Instant now) {
    return jdbcTemplate.query(
        "SELECT "
            + COLUMNS
            + " FROM tenant_deletion_requests WHERE status = ? AND execute_after <= ?"
            + " ORDER BY execute_after, id",
        (rs, rowNum) -> map(rs),
        TenantDeletionStatus.READY.name(),
        Timestamp.from(now));
  }

  public void markReady(UUID requestId) {
    jdbcTemplate.update(
        "UPDATE tenant_deletion_requests SET status = ? WHERE id = ? AND status = ?",
        TenantDeletionStatus.READY.name(),
        requestId,
        TenantDeletionStatus.PENDING.name());
  }

  public void markStatus(
      UUID requestId, TenantDeletionStatus status, String failureReason, Instant completedAt) {
    jdbcTemplate.update(
        "UPDATE tenant_deletion_requests SET status = ?, failure_reason = ?, completed_at = ?"
            + " WHERE id = ?",
        status.name(),
        failureReason,
        completedAt == null ? null : Timestamp.from(completedAt),
        requestId);
  }

  /** Open requests (pending, ready or in progress); backs the pending-deletion gauge. */
  public int countOpenRequests() {
    Integer count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM tenant_deletion_requests WHERE status IN ('PENDING', 'READY', 'IN_PROGRESS')",
            Integer.class);
    return count == null ? 0 : count;
  }

  private static TenantDeletionRequest map(ResultSet rs) throws SQLException {
    Timestamp completedAt = rs.getTimestamp("completed_at");
    return new TenantDeletionRequest(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("requested_by", UUID.class),
        rs.getTimestamp("requested_at").toInstant(),
        rs.getTimestamp("execute_after").toInstant(),
        TenantDeletionStatus.valueOf(rs.getString("status")),
        completedAt == null ? null : completedAt.toInstant(),
        rs.getString("failure_reason"));
  }
}
