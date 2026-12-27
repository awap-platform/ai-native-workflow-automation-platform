package com.awap.privacy.infrastructure;

import com.awap.privacy.domain.ErasureEvidence;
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

/** Append-only erasure evidence store (issue 651). */
@Repository
public class ErasureEvidenceRepository {

  private static final String COLUMNS =
      "id, request_id, tenant_id, subject_reference, erased_at, actor_id, total_rows";

  private final JdbcTemplate jdbcTemplate;
  private final ObjectMapper objectMapper;

  public ErasureEvidenceRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
  }

  public Optional<ErasureEvidence> findByRequestId(UUID tenantId, UUID requestId) {
    List<ErasureEvidence> rows =
        jdbcTemplate.query(
            "SELECT " + COLUMNS + " FROM erasure_evidence WHERE tenant_id = ? AND request_id = ?",
            (rs, rowNum) -> map(rs),
            tenantId,
            requestId);
    return rows.stream().findFirst();
  }

  private ErasureEvidence map(ResultSet rs) throws SQLException {
    UUID tenantId = rs.getObject("tenant_id", UUID.class);
    UUID requestId = rs.getObject("request_id", UUID.class);
    return new ErasureEvidence(
        rs.getObject("id", UUID.class),
        requestId,
        tenantId,
        rs.getString("subject_reference"),
        rs.getTimestamp("erased_at").toInstant(),
        rs.getObject("actor_id", UUID.class),
        counts(tenantId, requestId),
        rs.getInt("total_rows"));
  }

  private Map<String, Integer> counts(UUID tenantId, UUID requestId) {
    Map<String, Integer> counts = new LinkedHashMap<>();
    jdbcTemplate.query(
        "SELECT entry.key, entry.value"
            + " FROM erasure_evidence e, jsonb_each_text(e.table_counts) AS entry(key, value)"
            + " WHERE e.tenant_id = ? AND e.request_id = ?"
            + " ORDER BY entry.key",
        rs -> {
          counts.put(rs.getString("key"), Integer.parseInt(rs.getString("value")));
        },
        tenantId,
        requestId);
    return counts;
  }

  public void insert(ErasureEvidence evidence) {
    String counts = objectMapper.valueToTree(evidence.tableCounts()).toString();
    jdbcTemplate.update(
        "INSERT INTO erasure_evidence ("
            + COLUMNS
            + ", table_counts)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)",
        evidence.id(),
        evidence.requestId(),
        evidence.tenantId(),
        evidence.subjectReference(),
        Timestamp.from(evidence.erasedAt()),
        evidence.actorId(),
        evidence.totalRows(),
        counts);
  }
}
