package com.awap.privacy.infrastructure;

import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Tenant-scoped data subject request store (issue 651). RLS scopes every statement. */
@Repository
public class DataSubjectRequestRepository {

  private static final String COLUMNS =
      "id, tenant_id, subject_id, request_type, status, requested_by, requested_at,"
          + " verified_by, verified_at, completed_at, failure_reason";

  private final JdbcTemplate jdbcTemplate;

  public DataSubjectRequestRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public void insert(DataSubjectRequest request) {
    jdbcTemplate.update(
        "INSERT INTO data_subject_requests ("
            + COLUMNS
            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        request.id(),
        request.tenantId(),
        request.subjectId(),
        request.type().name(),
        request.status().name(),
        request.requestedBy(),
        Timestamp.from(request.requestedAt()),
        request.verifiedBy(),
        timestamp(request.verifiedAt()),
        timestamp(request.completedAt()),
        request.failureReason());
  }

  public Optional<DataSubjectRequest> findById(UUID tenantId, UUID id) {
    List<DataSubjectRequest> rows =
        jdbcTemplate.query(
            "SELECT " + COLUMNS + " FROM data_subject_requests WHERE tenant_id = ? AND id = ?",
            (rs, rowNum) -> map(rs),
            tenantId,
            id);
    return rows.stream().findFirst();
  }

  public boolean subjectExists(UUID tenantId, UUID subjectId) {
    Boolean exists =
        jdbcTemplate.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM users WHERE tenant_id = ? AND id = ?)",
            Boolean.class,
            tenantId,
            subjectId);
    return Boolean.TRUE.equals(exists);
  }

  public void markVerified(UUID tenantId, UUID id, UUID verifierId, Instant verifiedAt) {
    jdbcTemplate.update(
        "UPDATE data_subject_requests SET status = ?, verified_by = ?, verified_at = ?"
            + " WHERE tenant_id = ? AND id = ? AND status = ?",
        DataSubjectRequestStatus.VERIFIED.name(),
        verifierId,
        Timestamp.from(verifiedAt),
        tenantId,
        id,
        DataSubjectRequestStatus.REQUESTED.name());
  }

  public void markInProgress(UUID tenantId, UUID id) {
    jdbcTemplate.update(
        "UPDATE data_subject_requests SET status = ?, failure_reason = NULL"
            + " WHERE tenant_id = ? AND id = ?",
        DataSubjectRequestStatus.IN_PROGRESS.name(),
        tenantId,
        id);
  }

  public void markPartialFailure(UUID tenantId, UUID id, String reason) {
    jdbcTemplate.update(
        "UPDATE data_subject_requests SET status = ?, failure_reason = ?"
            + " WHERE tenant_id = ? AND id = ?",
        DataSubjectRequestStatus.PARTIAL_FAILURE.name(),
        reason,
        tenantId,
        id);
  }

  public void markCompleted(UUID tenantId, UUID id, Instant completedAt) {
    jdbcTemplate.update(
        "UPDATE data_subject_requests SET status = ?, completed_at = ?, failure_reason = NULL"
            + " WHERE tenant_id = ? AND id = ?",
        DataSubjectRequestStatus.COMPLETED.name(),
        Timestamp.from(completedAt),
        tenantId,
        id);
  }

  private static Timestamp timestamp(Instant instant) {
    return instant == null ? null : Timestamp.from(instant);
  }

  private static DataSubjectRequest map(ResultSet rs) throws SQLException {
    Timestamp verifiedAt = rs.getTimestamp("verified_at");
    Timestamp completedAt = rs.getTimestamp("completed_at");
    return new DataSubjectRequest(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getObject("subject_id", UUID.class),
        DataSubjectRequestType.valueOf(rs.getString("request_type")),
        DataSubjectRequestStatus.valueOf(rs.getString("status")),
        rs.getObject("requested_by", UUID.class),
        rs.getTimestamp("requested_at").toInstant(),
        rs.getObject("verified_by", UUID.class),
        verifiedAt == null ? null : verifiedAt.toInstant(),
        completedAt == null ? null : completedAt.toInstant(),
        rs.getString("failure_reason"));
  }
}
