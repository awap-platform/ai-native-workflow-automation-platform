package com.awap.retention.infrastructure;

import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionRecord;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Tenant-scoped retention access for workflow data classes (issue 654).
 *
 * <p>Every operation goes through a SECURITY DEFINER helper that filters by explicit tenant id,
 * class and cutoff; the claim and delete helpers use the same eligibility predicate as the dry-run
 * count helper.
 */
@Repository
public class RetentionPurgeRepository {

  private final JdbcTemplate jdbcTemplate;

  public RetentionPurgeRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** Active tenants only; deleting tenants are owned by the tenant purge worker. */
  public List<UUID> findActiveTenantIds() {
    return jdbcTemplate.query(
        "SELECT awap_active_tenant_ids()", (rs, rowNum) -> rs.getObject(1, UUID.class));
  }

  /** Number of rows the purge would select for this class, tenant and cutoff. */
  public int countEligible(RetentionDataClass dataClass, UUID tenantId, Instant cutoff) {
    Integer count =
        jdbcTemplate.queryForObject(
            "SELECT awap_count_retention_eligible(?, ?, ?)",
            Integer.class,
            dataClass.name(),
            tenantId,
            Timestamp.from(cutoff));
    return count == null ? 0 : count;
  }

  /** Claims up to {@code limit} eligible rows and returns the archived row payloads. */
  public List<RetentionRecord> claimBatch(
      RetentionDataClass dataClass, UUID tenantId, Instant cutoff, int limit, UUID token) {
    return jdbcTemplate.query(
        "SELECT id, row_json::text AS row_json, eligible_at"
            + " FROM awap_claim_retention_batch(?, ?, ?, ?, ?)",
        (rs, rowNum) ->
            new RetentionRecord(
                rs.getObject("id", UUID.class),
                rs.getString("row_json"),
                rs.getTimestamp("eligible_at").toInstant()),
        dataClass.name(),
        tenantId,
        Timestamp.from(cutoff),
        limit,
        token);
  }

  /** Deletes the rows claimed by one token after the boundary and hold guard are re-checked. */
  public int deleteClaim(RetentionDataClass dataClass, UUID tenantId, UUID token, Instant cutoff) {
    Integer deleted =
        jdbcTemplate.queryForObject(
            "SELECT awap_delete_retention_claim(?, ?, ?, ?)",
            Integer.class,
            dataClass.name(),
            tenantId,
            token,
            Timestamp.from(cutoff));
    return deleted == null ? 0 : deleted;
  }

  /** Releases a claim after a failed archive so the next run can retry the same rows. */
  public void releaseClaim(RetentionDataClass dataClass, UUID tenantId, UUID token) {
    jdbcTemplate.queryForObject(
        "SELECT awap_release_retention_claim(?, ?, ?)",
        Integer.class,
        dataClass.name(),
        tenantId,
        token);
  }
}
