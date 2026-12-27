package com.awap.tenancy.infrastructure;

import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Append-only tenant deletion evidence store (issue 652). */
@Repository
public class TenantDeletionEvidenceRepository {

  private static final String COLUMNS =
      "id, request_id, tenant_id, deleted_at, actor_id, total_rows, total_objects";

  private final JdbcTemplate jdbcTemplate;
  private final ObjectMapper objectMapper;

  public TenantDeletionEvidenceRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
  }

  public Optional<TenantDeletionEvidence> findByRequestId(UUID requestId) {
    List<TenantDeletionEvidence> rows =
        jdbcTemplate.query(
            "SELECT "
                + COLUMNS
                + ", table_counts, object_counts FROM tenant_deletion_evidence"
                + " WHERE request_id = ?",
            (rs, rowNum) -> map(rs),
            requestId);
    return rows.stream().findFirst();
  }

  public void insert(TenantDeletionEvidence evidence) {
    jdbcTemplate.update(
        "INSERT INTO tenant_deletion_evidence ("
            + COLUMNS
            + ", table_counts, object_counts)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)",
        evidence.id(),
        evidence.requestId(),
        evidence.tenantId(),
        Timestamp.from(evidence.deletedAt()),
        evidence.actorId(),
        evidence.totalRows(),
        evidence.totalObjects(),
        objectMapper.valueToTree(evidence.tableCounts()).toString(),
        objectMapper.valueToTree(evidence.objectCounts()).toString());
  }

  private TenantDeletionEvidence map(ResultSet rs) throws SQLException {
    return new TenantDeletionEvidence(
        rs.getObject("id", UUID.class),
        rs.getObject("request_id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getTimestamp("deleted_at").toInstant(),
        rs.getObject("actor_id", UUID.class),
        counts(rs.getString("table_counts")),
        counts(rs.getString("object_counts")),
        rs.getInt("total_rows"),
        rs.getInt("total_objects"));
  }

  private Map<String, Integer> counts(String json) {
    try {
      return objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, Integer>>() {});
    } catch (Exception ex) {
      throw new IllegalStateException("could not read the deletion evidence counts", ex);
    }
  }
}
