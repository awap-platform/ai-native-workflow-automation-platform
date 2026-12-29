package com.awap.dr.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads the erasure watermark for restore window checks (issue 655).
 *
 * <p>The watermark is the maximum of the append-only {@code erasure_evidence} rows (completed
 * subject erasures) and {@code tenant_deletion_evidence} rows (completed tenant deletions) for the
 * tenant. Prior erasure requests without evidence make the metadata expected, so a missing record
 * fails closed instead of allowing a silent resurrection.
 */
@Repository
public class ErasureWindowRepository {

  private final JdbcTemplate jdbcTemplate;

  public ErasureWindowRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Optional<Instant> latestErasureAt(UUID tenantId) {
    List<Timestamp> rows =
        jdbcTemplate.query(
            "SELECT max(at) FROM ("
                + "SELECT max(erased_at) AS at FROM erasure_evidence WHERE tenant_id = ?"
                + " UNION ALL "
                + "SELECT max(deleted_at) AS at FROM tenant_deletion_evidence WHERE tenant_id = ?"
                + ") markers",
            (rs, rowNum) -> rs.getTimestamp("max"),
            tenantId,
            tenantId);
    if (rows.isEmpty() || rows.get(0) == null) {
      return Optional.empty();
    }
    return Optional.of(rows.get(0).toInstant());
  }

  public boolean hasPriorErasureRequests(UUID tenantId) {
    Integer total =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM data_subject_requests"
                + " WHERE tenant_id = ? AND request_type = 'ERASURE'",
            Integer.class,
            tenantId);
    return total != null && total > 0;
  }
}
